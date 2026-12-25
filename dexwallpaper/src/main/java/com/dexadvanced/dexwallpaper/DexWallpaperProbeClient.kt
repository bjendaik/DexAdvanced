package com.dexadvanced.dexwallpaper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.SystemClock
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/** Pure JVM-testable helper for Shizuku UserService bind retry and diagnostic formatting. */
internal object ProbeBindPolicy {
    const val MAX_BIND_ATTEMPTS = 2
    const val RETRY_SETTLE_MS = 300L

    fun shouldRetry(reason: String, attempt: Int): Boolean {
        if (attempt >= MAX_BIND_ATTEMPTS) return false
        return reason == "BIND_DEAD" || reason == "BIND_DISCONNECTED" || reason == "BIND_TIMEOUT"
    }

    fun formatBindError(
        reason: String,
        version: Int,
        attempt: Int,
        elapsedMs: Long,
        shizukuStatus: String,
        lastEvent: String,
        detail: String = "",
    ): String = buildString {
        append(reason)
        append("(v=").append(version)
        append(",attempt=").append(attempt)
        append(",ms=").append(elapsedMs)
        append(",shizuku=").append(shizukuStatus)
        append(",event=").append(lastEvent)
        if (detail.isNotBlank()) {
            append(",detail=").append(detail)
        }
        append(')')
    }
}

sealed interface ProbeSessionResult<out T> {
    data class Ok<T>(val value: T) : ProbeSessionResult<T>
    data class Error(val message: String) : ProbeSessionResult<Nothing>
}

/**
 * Serialized, reusable Shizuku UserService (UID 2000) client for DeX Live Wallpaper.
 *
 * Design guarantees:
 * - All bind, reuse, IPC, and teardown operations are serialized via [sessionMutex].
 * - Never calls `unbind(remove=true)` between steps of an apply/restore/disconnect sequence.
 * - Binds on [Dispatchers.Main] (matching Shizuku ServiceConnection delivery) and handles
 *   `onServiceConnected`, `onServiceDisconnected`, `onBindingDied`, and `onNullBinding`.
 * - Keeps `daemon=false` so the service never outlives the host process, and detaches cleanly
 *   with `unbind(remove=false)` then `unbind(remove=true)` only on explicit teardown.
 */
object DexWallpaperProbeClient {
    private const val PROCESS_SUFFIX = "dwp_probe"
    private const val SERVICE_VERSION = 4
    private const val BIND_TIMEOUT_MS = 8_000L

    private val sessionMutex = Mutex()
    private val refLock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile
    private var boundConnection: ServiceConnection? = null
    @Volatile
    private var boundService: IDexWallpaperProbe? = null
    @Volatile
    private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile
    private var boundBinder: IBinder? = null

    @Volatile
    private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    private sealed interface BindOutcome {
        data class Connected(val service: IDexWallpaperProbe, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String, val detail: String = "") : BindOutcome
    }

    suspend fun runReadOnlyProbe(context: Context, dexDisplayId: Int): String =
        withService(context) { it.runReadOnlyProbe(dexDisplayId) }

    suspend fun testWallpaperToken(context: Context, dexDisplayId: Int): String =
        withService(context) { it.testWallpaperToken(dexDisplayId) }

    suspend fun testDexWallpaperPermissionGate(context: Context, dexDisplayId: Int): String =
        withService(context) { it.testDexWallpaperPermissionGate(dexDisplayId) }

    suspend fun testLiveComponentOnDex(context: Context, dexDisplayId: Int, componentFlat: String): String =
        withService(context) { it.testLiveComponentOnDex(dexDisplayId, componentFlat) }

    suspend fun testNativeVideoOnDex(context: Context, dexDisplayId: Int, videoPath: String): String =
        withService(context) { it.testNativeVideoOnDex(dexDisplayId, videoPath) }

    suspend fun restoreDexWallpaper(context: Context, backupKey: Int): String =
        withService(context) { it.restoreDexWallpaper(backupKey) }

    suspend fun applyActiveVideo(
        context: Context,
        dexDisplayId: Int,
        stagingPath: String,
        forceReapply: Boolean,
    ): String = withService(context) { it.applyActiveVideo(dexDisplayId, stagingPath, forceReapply) }

    suspend fun clearActiveVideo(context: Context, onlyIfOwned: Boolean): String =
        withService(context) { it.clearActiveVideo(onlyIfOwned) }

    suspend fun readActiveVideoState(context: Context): String =
        withService(context) { it.readActiveVideoState() }

    suspend fun recoverActiveVideo(
        context: Context,
        dexDisplayId: Int,
        preferNoClear: Boolean = true,
    ): String = withService(context) { it.recoverActiveVideo(dexDisplayId, preferNoClear) }

    suspend fun readGlobalSetting(context: Context, key: String): String =
        withService(context) { it.readGlobalSetting(key) }

    suspend fun writeGlobalSetting(context: Context, key: String, value: String): String =
        withService(context) { it.writeGlobalSetting(key, value) }

    suspend fun deleteGlobalSetting(context: Context, key: String): String =
        withService(context) { it.deleteGlobalSetting(key) }

    suspend fun stopLegacyWatchdog(context: Context, hostPackage: String): String =
        withService(context) { it.stopLegacyWatchdog(hostPackage) }

    /**
     * Executes [block] against a single serialized, reused `IDexWallpaperProbe` connection.
     * Avoids tearing down the UserService between sequential operations (e.g., watchdog stop,
     * `stay_awake_demo_enabled` backup/write/verify, and `applyActiveVideo`).
     */
    suspend fun <T> withSession(
        context: Context,
        block: suspend (IDexWallpaperProbe) -> T,
    ): ProbeSessionResult<T> = sessionMutex.withLock {
        val status = ShizukuAccess.status()
        if (status != ShizukuStatus.READY) {
            clearCachedReferences()
            val msg = "SHIZUKU_NOT_READY: $status"
            lastBindDiag = msg
            return@withLock ProbeSessionResult.Error(msg)
        }
        val app = context.applicationContext ?: context
        val service = when (val connected = ensureConnectedLocked(app)) {
            is BindOutcome.Connected -> connected.service
            is BindOutcome.Failed -> {
                val msg = connected.detail.ifBlank { connected.reason }
                return@withLock ProbeSessionResult.Error(msg)
            }
        }
        try {
            val value = withContext(Dispatchers.IO) { block(service) }
            ProbeSessionResult.Ok(value)
        } catch (dead: DeadObjectException) {
            clearCachedReferences()
            val msg = "IPC_ERROR: DeadObjectException: ${dead.message}"
            lastBindDiag = msg
            DiagnosticLog.detail(app, "dexwallpaper", "shizuku.ipc", "ProbeDeadObject", msg)
            ProbeSessionResult.Error(msg)
        } catch (t: Throwable) {
            val msg = "IPC_ERROR: ${t.javaClass.simpleName}: ${t.message}"
            lastBindDiag = msg
            ProbeSessionResult.Error(msg)
        }
    }

    /**
     * Clears only local cached references when Shizuku disconnects/dies.
     * Never sends `unbind(remove=true)` to a dead binder or interrupts an in-flight call.
     */
    fun invalidateLocalCache() {
        if (sessionMutex.tryLock()) {
            try {
                clearCachedReferences()
                lastBindDiag = "invalidated"
            } finally {
                sessionMutex.unlock()
            }
        }
    }

    /**
     * Waits for any active IPC operation to finish, then clears Shizuku's connection cache
     * (`remove=false`) and stops the probe process (`remove=true`).
     * Call only on explicit teardown (`prepareForPackageChange`, `prepareForRemoval`).
     */
    suspend fun releaseAndStop() = sessionMutex.withLock {
        stopLocked()
    }

    /** Non-blocking teardown for `onHostDestroy()`: waits for in-flight work before stopping. */
    fun releaseAsync() {
        cleanupScope.launch {
            sessionMutex.withLock {
                stopLocked()
            }
        }
    }

    private suspend fun withService(
        context: Context,
        block: (IDexWallpaperProbe) -> String,
    ): String = when (val res = withSession(context) { svc -> block(svc) }) {
        is ProbeSessionResult.Ok -> res.value
        is ProbeSessionResult.Error -> res.message
    }

    private suspend fun ensureConnectedLocked(app: Context): BindOutcome {
        val currentService = boundService
        val currentBinder = boundBinder
        if (currentService != null && currentBinder != null && currentBinder.isBinderAlive) {
            return BindOutcome.Connected(currentService, currentBinder)
        }
        // Previous cached binder is stale/dead; detach cache safely before rebinding.
        val (staleArgs, staleConn) = synchronized(refLock) {
            val pair = boundArgs to boundConnection
            clearCachedReferencesLocked()
            pair
        }
        if (staleArgs != null && staleConn != null) {
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(staleArgs, staleConn, false) }
            }
        }

        val component = ComponentName(app.packageName, DexWallpaperProbeService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..ProbeBindPolicy.MAX_BIND_ATTEMPTS) {
            val statusNow = ShizukuAccess.status()
            if (statusNow != ShizukuStatus.READY) {
                val msg = "SHIZUKU_NOT_READY: $statusNow"
                lastBindDiag = msg
                return BindOutcome.Failed("SHIZUKU_NOT_READY", msg)
            }

            val startMs = SystemClock.elapsedRealtime()
            val args = ShizukuAccess.service(
                component,
                PROCESS_SUFFIX,
                SERVICE_VERSION,
                daemon = false,
            )
            val deferred = CompletableDeferred<BindOutcome>()
            val attemptDone = java.util.concurrent.atomic.AtomicBoolean(false)
            var lastEvent = "binding"
            var deathRecipient: IBinder.DeathRecipient? = null
            var connRef: ServiceConnection? = null

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    lastEvent = "connected"
                    if (attemptDone.get()) {
                        lastEvent = "connected_late"
                        return
                    }
                    if (service == null || !service.isBinderAlive) {
                        lastEvent = "connected_dead"
                        if (!deferred.isCompleted) {
                            deferred.complete(BindOutcome.Failed("BIND_DEAD", "binder null or dead on connect"))
                        }
                        return
                    }
                    val iface = runCatching { IDexWallpaperProbe.Stub.asInterface(service) }.getOrNull()
                    if (iface == null) {
                        lastEvent = "as_interface_null"
                        if (!deferred.isCompleted) {
                            deferred.complete(BindOutcome.Failed("BIND_NULL", "IDexWallpaperProbe.asInterface returned null"))
                        }
                        return
                    }
                    val recipient = IBinder.DeathRecipient {
                        synchronized(refLock) {
                            if (boundBinder === service) {
                                clearCachedReferencesLocked()
                                lastBindDiag = "binder_died(v=$SERVICE_VERSION)"
                            }
                        }
                    }
                    runCatching { service.linkToDeath(recipient, 0) }
                    deathRecipient = recipient
                    if (!deferred.isCompleted) {
                        deferred.complete(BindOutcome.Connected(iface, service))
                    } else {
                        runCatching { service.unlinkToDeath(recipient, 0) }
                    }
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    lastEvent = "disconnected"
                    synchronized(refLock) {
                        if (connRef != null && boundConnection === connRef) {
                            clearCachedReferencesLocked()
                        }
                    }
                    if (!deferred.isCompleted) {
                        deferred.complete(BindOutcome.Failed("BIND_DISCONNECTED"))
                    }
                }

                override fun onBindingDied(name: ComponentName?) {
                    lastEvent = "binding_died"
                    synchronized(refLock) {
                        if (connRef != null && boundConnection === connRef) {
                            clearCachedReferencesLocked()
                        }
                    }
                    if (!deferred.isCompleted) {
                        deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                    }
                }

                override fun onNullBinding(name: ComponentName?) {
                    lastEvent = "null_binding"
                    synchronized(refLock) {
                        if (connRef != null && boundConnection === connRef) {
                            clearCachedReferencesLocked()
                        }
                    }
                    if (!deferred.isCompleted) {
                        deferred.complete(BindOutcome.Failed("BIND_NULL"))
                    }
                }
            }
            connRef = conn

            val bindThrow = withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.bind(args, conn) }.exceptionOrNull()
            }
            if (bindThrow != null) {
                attemptDone.set(true)
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val formatted = ProbeBindPolicy.formatBindError(
                    reason = "BIND_ERROR",
                    version = SERVICE_VERSION,
                    attempt = attempt,
                    elapsedMs = elapsed,
                    shizukuStatus = ShizukuAccess.status().name,
                    lastEvent = "bind_exception",
                    detail = "${bindThrow.javaClass.simpleName}:${bindThrow.message}",
                )
                lastBindDiag = formatted
                DiagnosticLog.detail(app, "dexwallpaper", "shizuku.bind-error", "ProbeBindError", formatted)
                return BindOutcome.Failed("BIND_ERROR", formatted)
            }

            val outcome = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
                ?: BindOutcome.Failed("BIND_TIMEOUT")
            attemptDone.set(true)
            val elapsed = SystemClock.elapsedRealtime() - startMs

            if (outcome is BindOutcome.Connected) {
                synchronized(refLock) {
                    boundArgs = args
                    boundConnection = conn
                    boundService = outcome.service
                    boundBinder = outcome.binder
                    boundDeathRecipient = deathRecipient
                }
                lastBindDiag = "connected(v=$SERVICE_VERSION,attempt=$attempt,ms=$elapsed)"
                return outcome
            }

            val failed = outcome as BindOutcome.Failed
            val formatted = ProbeBindPolicy.formatBindError(
                reason = failed.reason,
                version = SERVICE_VERSION,
                attempt = attempt,
                elapsedMs = elapsed,
                shizukuStatus = ShizukuAccess.status().name,
                lastEvent = lastEvent,
                detail = failed.detail,
            )
            lastBindDiag = formatted
            lastFailure = BindOutcome.Failed(failed.reason, formatted)

            // Clean up only this failed connection attempt before retrying or returning.
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, false) }
                if (failed.reason == "BIND_TIMEOUT" || failed.reason == "BIND_DEAD") {
                    runCatching { ShizukuAccess.unbind(args, conn) }
                }
            }

            DiagnosticLog.detail(app, "dexwallpaper", "shizuku.bind-error", "ProbeBind${failed.reason}", formatted)

            if (!ProbeBindPolicy.shouldRetry(failed.reason, attempt)) {
                return lastFailure
            }
            delay(ProbeBindPolicy.RETRY_SETTLE_MS)
        }
        return lastFailure
    }

    private suspend fun stopLocked() {
        val (args, conn) = synchronized(refLock) {
            val pair = boundArgs to boundConnection
            clearCachedReferencesLocked()
            pair
        }
        if (args != null && conn != null) {
            withContext(Dispatchers.Main) {
                // Separate Shizuku paths for clearing connection cache and stopping the service process.
                runCatching { Shizuku.unbindUserService(args, conn, false) }
                runCatching { ShizukuAccess.unbind(args, conn) }
            }
        }
        lastBindDiag = "stopped"
    }

    private fun clearCachedReferences() = synchronized(refLock) {
        clearCachedReferencesLocked()
    }

    private fun clearCachedReferencesLocked() {
        val binder = boundBinder
        val recipient = boundDeathRecipient
        if (binder != null && recipient != null) {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
        boundBinder = null
        boundDeathRecipient = null
        boundService = null
        boundConnection = null
        boundArgs = null
    }
}
