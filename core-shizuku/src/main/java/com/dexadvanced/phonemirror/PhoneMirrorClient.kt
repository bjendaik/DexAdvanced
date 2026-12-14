package com.dexadvanced.phonemirror

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
import android.os.Bundle
import android.os.DeadObjectException
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.PhoneScreenRecovery
import com.dexadvanced.shizuku.R
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class PhoneDisplaySnapshot(
    val width: Int,
    val height: Int,
    val dpi: Int,
    val rotation: Int,
    val state: Int,
    val refreshRate: Float,
    val hasWiredExternal: Boolean,
    val physicalScreenOff: Boolean = false,
    val dexAlwaysScreenOff: Boolean = false,
    val biometricScreenOn: Boolean = false,
    val dexDisplayId: Int = -1,
    val dexDisplayType: Int = 0,
    val dexDisplayName: String = "",
)

class PhoneMirrorClient(private val context: Context) {
    private val appContext = context.applicationContext
    private val serviceArgs: Shizuku.UserServiceArgs = ShizukuAccess.service(
        ComponentName(appContext, PhoneMirrorShellService::class.java),
        "phone_mirror",
        4,
    )
    private val inputExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "phonemirror-input").apply { isDaemon = true }
    }
    private val connectMutex = Mutex()
    private val mirrorMutex = Mutex()
    private val screenPowerMutex = Mutex()
    private val refs = AtomicInteger(0)

    @Volatile
    private var remote: IPhoneMirror? = null
    private var connection: ServiceConnection? = null
    private var lifetimeToken: Binder? = null

    fun acquire() {
        refs.incrementAndGet()
    }

    fun releaseRef() {
        if (refs.decrementAndGet() <= 0) {
            refs.set(0)
            lifetimeToken = null
            unbindQuietly()
        }
    }

    fun isConnected(): Boolean {
        val current = remote ?: return false
        return current.asBinder().isBinderAlive
    }

    suspend fun ensureConnected(): IPhoneMirror = connectMutex.withLock {
        val existing = remote
        if (existing != null && existing.asBinder().isBinderAlive) {
            return@withLock existing
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            throw IllegalStateException(ShizukuAccess.status().getLabel(appContext))
        }
        unbindQuietly()
        val binder = withTimeout(6_000L) {
            suspendCancellableCoroutine<IBinder> { continuation ->
                val callback = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        val stub = IPhoneMirror.Stub.asInterface(binder)
                        remote = stub
                        if (continuation.isActive) continuation.resume(binder)
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        remote = null
                        if (continuation.isActive) {
                            continuation.resumeWithException(
                                IllegalStateException(appContext.getString(R.string.shizuku_disconnected)),
                            )
                        }
                    }
                }
                connection = callback
                try {
                    ShizukuAccess.bind(serviceArgs, callback)
                } catch (error: Throwable) {
                    com.dexadvanced.shizuku.DiagnosticLog.report(appContext, "phonemirror", "binder.connect", error)
                    if (continuation.isActive) continuation.resumeWithException(error)
                }
            }
        }
        IPhoneMirror.Stub.asInterface(binder)
    }

    private suspend fun <T> withServiceRetry(block: (IPhoneMirror) -> T): T {
        val first = ensureConnected()
        return try {
            block(first)
        } catch (error: DeadObjectException) {
            com.dexadvanced.shizuku.DiagnosticLog.event("phonemirror", "binder.reconnect")
            remote = null
            try {
                val rebound = ensureConnected()
                block(rebound)
            } catch (retry: Exception) {
                if (retry !is kotlinx.coroutines.CancellationException) {
                    if (retry !== error) retry.addSuppressed(error)
                    com.dexadvanced.shizuku.DiagnosticLog.record(appContext, "phonemirror", "binder.retry", retry)
                }
                throw retry
            }
        }
    }

    suspend fun getPhoneDisplayInfo(): PhoneDisplaySnapshot = withContext(Dispatchers.IO) {
        val bundle = withServiceRetry { it.phoneDisplayInfo }
        PhoneDisplaySnapshot(
            width = bundle.getInt("width", 1080),
            height = bundle.getInt("height", 2340),
            dpi = bundle.getInt("dpi", 420),
            rotation = bundle.getInt("rotation", 0),
            state = bundle.getInt("state", android.view.Display.STATE_ON),
            refreshRate = bundle.getFloat("refreshRate", 60f),
            hasWiredExternal = bundle.getBoolean("hasWiredExternal", false),
            physicalScreenOff = bundle.getBoolean("physicalScreenOff", false),
            dexAlwaysScreenOff = bundle.getBoolean("dexAlwaysScreenOff", false),
            biometricScreenOn = bundle.getBoolean("biometricScreenOn", false),
            dexDisplayId = bundle.getInt("dexDisplayId", -1),
            dexDisplayType = bundle.getInt("dexDisplayType", 0),
            dexDisplayName = bundle.getString("dexDisplayName", ""),
        )
    }

    suspend fun launchOnDisplay(displayId: Int): String = withContext(Dispatchers.IO) {
        withServiceRetry { it.launchOnDisplay(displayId) }
    }

    suspend fun allowOverlayPermission(): Boolean = withContext(Dispatchers.IO) {
        withServiceRetry { it.allowOverlayPermission(appContext.packageName) }
    }

    suspend fun setPhysicalScreenOff(off: Boolean): Bundle = withContext(Dispatchers.IO) {
        screenPowerMutex.withLock {
            if (off) check(!CoreServices.packageChange().isPreparingFor("phonemirror"))
            val result = withServiceRetry { service ->
                if (off) claimScreenPower(mirror = true)
                service.setPhysicalScreenOff(off)
            }
            recordScreenPower(result)
            result
        }
    }

    suspend fun setDexAlwaysScreenOff(enabled: Boolean): Bundle = withContext(Dispatchers.IO) {
        screenPowerMutex.withLock {
            if (enabled) check(!CoreServices.packageChange().isPreparingFor(SCREEN_POWER_OWNER))
            val result = withServiceRetry { service ->
                if (enabled) {
                    check(DexScreenOffService.isEnabled(appContext)) { "Screen power preference changed" }
                    claimScreenPower(mirror = false)
                }
                service.setDexAlwaysScreenOff(enabled)
            }
            recordScreenPower(result)
            result
        }
    }

    private fun claimScreenPower(mirror: Boolean) {
        check(!CoreServices.packageChange().isPreparingFor(SCREEN_POWER_OWNER)) { "Lab is preparing an APK change" }
        val conflict = CoreServices.resources().acquire(SCREEN_POWER_OWNER, setOf(ResourceCatalog.DISPLAY_PHONE_POWER))
        check(conflict == null) { conflict.orEmpty() }
        PhoneScreenRecovery.claim(appContext, mirror)
    }

    private fun recordScreenPower(result: Bundle) {
        if (!result.getString("error").isNullOrEmpty()) return
        val mirror = result.getBoolean("mirrorOwnsScreenPower")
        val shared = result.getBoolean("sharedOwnsScreenPower")
        check(mirror || shared || !result.getBoolean("active")) { "Phone screen power is still overridden" }
        PhoneScreenRecovery.record(appContext, mirror, shared)
        if (!mirror && !shared) CoreServices.resources().release(SCREEN_POWER_OWNER)
    }

    suspend fun startMirror(
        surface: Surface,
        width: Int,
        height: Int,
        dpi: Int,
        preferScreenshot: Boolean,
    ): Bundle = withContext(Dispatchers.IO) {
        mirrorMutex.withLock {
            startMirrorLocked(surface, width, height, dpi, preferScreenshot)
        }
    }

    private suspend fun startMirrorLocked(surface: Surface, width: Int, height: Int, dpi: Int, preferScreenshot: Boolean): Bundle {
        check(!CoreServices.packageChange().isPreparingFor("phonemirror")) { "Lab is preparing an APK change" }
        val claimed = setOf(ResourceCatalog.DISPLAY_VIRTUAL_MIRROR, ResourceCatalog.INPUT_INJECTION_PHONE)
        val conflict = CoreServices.resources().acquire("phonemirror", claimed)
        if (conflict != null) throw IllegalStateException(conflict)
        val token = Binder()
        lifetimeToken = token
        return try {
            withServiceRetry { it.startMirror(surface, width, height, dpi, preferScreenshot, token) }
        } catch (t: Throwable) {
            lifetimeToken = null
            CoreServices.resources().releaseSpecific("phonemirror", claimed)
            throw t
        }
    }

    suspend fun resizeMirror(width: Int, height: Int, dpi: Int): Boolean = withContext(Dispatchers.IO) {
        val service = remote?.takeIf { it.asBinder().isBinderAlive } ?: return@withContext false
        runCatching { service.resizeMirror(width, height, dpi) }.getOrDefault(false)
    }

    suspend fun stopMirror() = withContext(Dispatchers.IO) {
        val service = remote?.takeIf { it.asBinder().isBinderAlive }
        if (service != null) {
            runCatching { service.stopMirror() }.onFailure {
                if (it !is DeadObjectException) {
                    com.dexadvanced.shizuku.DiagnosticLog.report(appContext, "phonemirror", "binder.stop", it, "stopMirror")
                }
            }
        }
        lifetimeToken = null
        CoreServices.resources().releaseSpecific(
            "phonemirror",
            setOf(ResourceCatalog.DISPLAY_VIRTUAL_MIRROR, ResourceCatalog.INPUT_INJECTION_PHONE),
        )
    }

    suspend fun stopMirrorForPackageChange() = withContext(Dispatchers.IO) {
        mirrorMutex.withLock {
            // Tasks already enqueued must finish before the Binder session is closed.
            withTimeout(6_000) {
                suspendCancellableCoroutine { completed ->
                    inputExecutor.execute { if (completed.isActive) completed.resume(Unit) }
                }
            }
            screenPowerMutex.withLock {
                val service = remote?.takeIf { it.asBinder().isBinderAlive }
                val mirrorPowerPending = PhoneScreenRecovery.isMirrorPending(appContext)
                if (service == null) {
                    check(!mirrorPowerPending || CoreServices.packageChange().isPreparingFor(SCREEN_POWER_OWNER)) {
                        "Mirror screen power could not be verified while the shared service is unavailable"
                    }
                } else {
                    service.stopMirror()
                    if (mirrorPowerPending) {
                        val power = service.setPhysicalScreenOff(false)
                        check(power.getString("error").isNullOrEmpty()) { power.getString("error").orEmpty() }
                        recordScreenPower(power)
                    }
                }
                lifetimeToken = null
            }
        }
    }

    internal suspend fun restoreSharedDisplayPower() = withContext(Dispatchers.IO) {
        screenPowerMutex.withLock {
            if (!PhoneScreenRecovery.isPending(appContext)) return@withLock
            val service = remote?.takeIf { it.asBinder().isBinderAlive }
            if (service != null) {
                recordScreenPower(service.setDexAlwaysScreenOff(false))
            }
            if (PhoneScreenRecovery.isPending(appContext)) PhoneScreenRecovery.recover(appContext)
            CoreServices.resources().release(SCREEN_POWER_OWNER)
        }
    }

    fun sendTouch(action: Int, x: Float, y: Float) {
        inputExecutor.execute {
            if (CoreServices.packageChange().isPreparingFor("phonemirror")) return@execute
            val service = remote?.takeIf { it.asBinder().isBinderAlive } ?: return@execute
            runCatching { service.injectTouch(action, x, y) }
                .onFailure { if (it is DeadObjectException) remote = null }
        }
    }

    fun sendScroll(x: Float, y: Float, hScroll: Float, vScroll: Float) {
        inputExecutor.execute {
            if (CoreServices.packageChange().isPreparingFor("phonemirror")) return@execute
            val service = remote?.takeIf { it.asBinder().isBinderAlive } ?: return@execute
            runCatching { service.injectScroll(x, y, hScroll, vScroll) }
                .onFailure { if (it is DeadObjectException) remote = null }
        }
    }

    fun sendKeyEvent(event: KeyEvent) {
        val snapshot = KeyEvent(event)
        inputExecutor.execute {
            if (CoreServices.packageChange().isPreparingFor("phonemirror")) return@execute
            val service = remote?.takeIf { it.asBinder().isBinderAlive } ?: return@execute
            runCatching { service.injectKeyEvent(snapshot) }
                .onFailure { if (it is DeadObjectException) remote = null }
        }
    }

    fun sendNavAction(action: Int) {
        inputExecutor.execute {
            if (CoreServices.packageChange().isPreparingFor("phonemirror")) return@execute
            val service = remote?.takeIf { it.asBinder().isBinderAlive } ?: return@execute
            runCatching { service.sendNavAction(action) }
                .onFailure { if (it is DeadObjectException) remote = null }
        }
    }

    fun release(stopSession: Boolean = true) {
        val service = remote?.takeIf { it.asBinder().isBinderAlive }
        if (stopSession && service != null) {
            inputExecutor.execute {
                runCatching { service.stopMirror() }
            }
        }
        lifetimeToken = null
        unbindQuietly()
        inputExecutor.shutdown()
    }

    private fun unbindQuietly() {
        val active = connection ?: return
        connection = null
        remote = null
        runCatching { ShizukuAccess.unbind(serviceArgs, active) }
    }

    companion object {
        internal const val SCREEN_POWER_OWNER = DexScreenOffService.RESOURCE_OWNER
        const val OPEN_PAGE = "com.dexadvanced.app.OPEN_PHONE_MIRROR"
        @Volatile
        private var instance: PhoneMirrorClient? = null

        fun shared(context: Context): PhoneMirrorClient =
            instance ?: synchronized(this) {
                instance ?: PhoneMirrorClient(context.applicationContext).also { instance = it }
            }
    }
}
