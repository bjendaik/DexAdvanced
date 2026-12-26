package com.dexadvanced.cursorfx

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serialized, reusable Shizuku UID 2000 UserService client for Cursor Effects 0.1.0-dev.2.
 * Uses `SERVICE_VERSION = 2` so OTA updates from DEV.1 cleanly rebind the expanded AIDL contract.
 */
object CursorFxClient {
    private const val PROCESS_SUFFIX = "cursorfx"
    private const val SERVICE_VERSION = 2
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 300L

    private val sessionMutex = Mutex()
    private val refLock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientToken: IBinder = Binder()

    @Volatile
    private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile
    private var boundConnection: ServiceConnection? = null
    @Volatile
    private var boundService: ICursorFxService? = null
    @Volatile
    private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile
    private var boundBinder: IBinder? = null

    @Volatile
    private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    private sealed interface BindOutcome {
        data class Connected(val service: ICursorFxService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String, val detail: String = "") : BindOutcome
    }

    suspend fun probeStatus(context: Context, dexDisplayId: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.probeStatus(dexDisplayId) }

    suspend fun probeExtendedApis(context: Context, dexDisplayId: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.probeExtendedApis(dexDisplayId) }

    suspend fun applyCustomCursor(
        context: Context,
        pngBytes: ByteArray,
        hotspotX: Float,
        hotspotY: Float,
        toolType: Int,
        dexDisplayId: Int,
        autoRestoreMs: Long,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.applyCustomCursor(pngBytes, hotspotX, hotspotY, toolType, dexDisplayId, autoRestoreMs, clientToken)
    }

    suspend fun applyAnimatedCursor(
        context: Context,
        aniBytes: ByteArray,
        appearanceJson: String,
        toolType: Int,
        dexDisplayId: Int,
        autoRestoreMs: Long,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.applyAnimatedCursor(aniBytes, appearanceJson, toolType, dexDisplayId, autoRestoreMs, clientToken)
    }

    suspend fun restoreOriginalCursor(
        context: Context,
        reason: String,
        forceRestore: Boolean,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.restoreOriginalCursor(reason, forceRestore)
    }

    suspend fun readActiveState(context: Context): CursorFxPolicy.ServiceReply =
        callService(context) { it.readActiveState() }

    /**
     * Lock-free fast path for 30-60Hz overlay position polling using the already-bound UserService.
     * If not yet bound, binds cleanly once on demand; returns null if Shizuku is unavailable.
     */
    suspend fun readCursorPositionFast(context: Context, dexDisplayId: Int): Pair<Float, Float>? {
        val current = boundService
        val binder = boundBinder
        val service = if (current != null && binder != null && binder.isBinderAlive) {
            current
        } else {
            val app = context.applicationContext ?: context
            val connected = sessionMutex.withLock {
                if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock null
                when (val outcome = ensureConnectedLocked(app)) {
                    is BindOutcome.Connected -> outcome.service
                    is BindOutcome.Failed -> null
                }
            }
            connected ?: return null
        }
        return try {
            val arr = service.readCursorPositionFast(dexDisplayId)
            if (arr != null && arr.size >= 3 && arr[2] > 0.5f) {
                arr[0] to arr[1]
            } else {
                null
            }
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            null
        } catch (_: Throwable) {
            null
        }
    }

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

    suspend fun releaseAndStop() = sessionMutex.withLock {
        stopLocked()
    }

    fun releaseAsync() {
        cleanupScope.launch {
            sessionMutex.withLock {
                stopLocked()
            }
        }
    }

    private suspend fun callService(
        context: Context,
        block: (ICursorFxService) -> String,
    ): CursorFxPolicy.ServiceReply = sessionMutex.withLock {
        val status = ShizukuAccess.status()
        if (status != ShizukuStatus.READY) {
            clearCachedReferences()
            val msg = "SHIZUKU_NOT_READY: $status"
            lastBindDiag = msg
            return@withLock CursorFxPolicy.ServiceReply(
                ok = false,
                code = "SHIZUKU_NOT_READY",
                binderStatus = status.name,
                detail = msg,
                diagnostics = msg,
            )
        }
        val app = context.applicationContext ?: context
        val service = when (val connected = ensureConnectedLocked(app)) {
            is BindOutcome.Connected -> connected.service
            is BindOutcome.Failed -> {
                val msg = connected.detail.ifBlank { connected.reason }
                return@withLock CursorFxPolicy.ServiceReply(
                    ok = false,
                    code = connected.reason,
                    binderStatus = "bind_failed",
                    detail = msg,
                    diagnostics = msg,
                )
            }
        }
        try {
            val raw = withContext(Dispatchers.IO) { block(service) }
            CursorFxPolicy.ServiceReply.decode(raw)
        } catch (dead: DeadObjectException) {
            clearCachedReferences()
            val msg = "IPC_ERROR: DeadObjectException: ${dead.message}"
            lastBindDiag = msg
            DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "shizuku.ipc", "CursorFxDeadObject", msg)
            CursorFxPolicy.ServiceReply(
                ok = false,
                code = "BINDER_DEAD",
                binderStatus = "dead",
                detail = msg,
                diagnostics = msg,
            )
        } catch (t: Throwable) {
            val msg = "IPC_ERROR: ${t.javaClass.simpleName}: ${t.message}"
            lastBindDiag = msg
            CursorFxPolicy.ServiceReply(
                ok = false,
                code = "IPC_ERROR",
                binderStatus = "error",
                detail = msg,
                diagnostics = msg,
            )
        }
    }

    private suspend fun ensureConnectedLocked(app: Context): BindOutcome {
        val currentService = boundService
        val currentBinder = boundBinder
        if (currentService != null && currentBinder != null && currentBinder.isBinderAlive) {
            return BindOutcome.Connected(currentService, currentBinder)
        }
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

        val component = ComponentName(app.packageName, CursorFxUserService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..MAX_BIND_ATTEMPTS) {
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
            val attemptDone = AtomicBoolean(false)
            var lastEvent = "binding"
            var deathRecipient: IBinder.DeathRecipient? = null
            var connRef: ServiceConnection? = null

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    lastEvent = "connected"
                    if (attemptDone.get()) return
                    if (service == null || !service.isBinderAlive) {
                        lastEvent = "connected_dead"
                        if (!deferred.isCompleted) {
                            deferred.complete(BindOutcome.Failed("BIND_DEAD", "binder null or dead on connect"))
                        }
                        return
                    }
                    val iface = runCatching { ICursorFxService.Stub.asInterface(service) }.getOrNull()
                    if (iface == null) {
                        lastEvent = "as_interface_null"
                        if (!deferred.isCompleted) {
                            deferred.complete(BindOutcome.Failed("BIND_NULL", "ICursorFxService.asInterface returned null"))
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
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DISCONNECTED"))
                }

                override fun onBindingDied(name: ComponentName?) {
                    lastEvent = "binding_died"
                    synchronized(refLock) {
                        if (connRef != null && boundConnection === connRef) {
                            clearCachedReferencesLocked()
                        }
                    }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                }

                override fun onNullBinding(name: ComponentName?) {
                    lastEvent = "null_binding"
                    synchronized(refLock) {
                        if (connRef != null && boundConnection === connRef) {
                            clearCachedReferencesLocked()
                        }
                    }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_NULL"))
                }
            }
            connRef = conn

            val bindThrow = withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.bind(args, conn) }.exceptionOrNull()
            }
            if (bindThrow != null) {
                attemptDone.set(true)
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val formatted = "BIND_ERROR(v=$SERVICE_VERSION,attempt=$attempt,ms=$elapsed,detail=${bindThrow.javaClass.simpleName}:${bindThrow.message})"
                lastBindDiag = formatted
                DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "shizuku.bind-error", "CursorFxBindError", formatted)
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
            val formatted = "${failed.reason}(v=$SERVICE_VERSION,attempt=$attempt,ms=$elapsed,event=$lastEvent,detail=${failed.detail})"
            lastBindDiag = formatted
            lastFailure = BindOutcome.Failed(failed.reason, formatted)

            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, false) }
                if (failed.reason == "BIND_TIMEOUT" || failed.reason == "BIND_DEAD") {
                    runCatching { ShizukuAccess.unbind(args, conn) }
                }
            }
            if (attempt >= MAX_BIND_ATTEMPTS ||
                (failed.reason != "BIND_DEAD" && failed.reason != "BIND_DISCONNECTED" && failed.reason != "BIND_TIMEOUT")
            ) {
                return lastFailure
            }
            delay(RETRY_SETTLE_MS)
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
