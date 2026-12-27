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
 * Serialized, reusable Shizuku UID 2000 UserService client for CursorFX 0.1.0-dev.3 (`SERVICE_VERSION = 3`).
 * Provides a lock-free blocking fast path ([readCursorFrameBlocking]) for the dedicated
 * high-priority input sampling thread so there is at most one in-flight Binder request and
 * zero UI-thread Binder traffic.
 */
object CursorFxClient {
    private const val PROCESS_SUFFIX = "cursorfx"
    private const val SERVICE_VERSION = 7
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 300L

    data class CursorFrameSample(
        val x: Float,
        val y: Float,
        val validPos: Boolean,
        val pointerType: Int,
        val pointerSource: String,
        val forceHideActive: Boolean,
        val leftClickCount: Int = 0,
        val rightClickCount: Int = 0,
        val clickMonitorActive: Boolean = false,
        val actualPointerDisplayId: Int = -1,
        val leftButtonState: MultiDisplayHandoff.PhysicalButtonState = MultiDisplayHandoff.PhysicalButtonState.UNKNOWN,
        val sampleTimeNs: Long,
        val binderRttNs: Long,
    )

    data class DualCoordSample(
        val logicalX: Float,
        val logicalY: Float,
        val logicalValid: Boolean,
        val physicalX: Float,
        val physicalY: Float,
        val physicalValid: Boolean,
    )

    private val sessionMutex = Mutex()
    private val refLock = Any()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clientToken: IBinder = Binder()

    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: ICursorFxService? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var boundBinder: IBinder? = null

    @Volatile private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    fun isConnected(): Boolean = boundService != null && boundBinder?.isBinderAlive == true

    private sealed interface BindOutcome {
        data class Connected(val service: ICursorFxService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String, val detail: String = "") : BindOutcome
    }

    suspend fun ensureConnected(context: Context): Boolean = sessionMutex.withLock {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock false
        val app = context.applicationContext ?: context
        ensureConnectedLocked(app) is BindOutcome.Connected
    }

    suspend fun probeStatus(context: Context, dexDisplayId: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.probeStatus(dexDisplayId) }

    suspend fun probeExtendedApis(context: Context, dexDisplayId: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.probeExtendedApis(dexDisplayId) }

    suspend fun probeCapabilities(context: Context, dexDisplayId: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.probeCapabilities(dexDisplayId) }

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

    suspend fun setHybridNativeFallbackIcon(
        context: Context,
        pngBytes: ByteArray?,
        hotspotX: Float,
        hotspotY: Float,
        toolType: Int,
        dexDisplayId: Int,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.setHybridNativeFallbackIcon(pngBytes, hotspotX, hotspotY, toolType, dexDisplayId, clientToken)
    }

    suspend fun setSamsungPointerSizeStep(context: Context, step: Int): Boolean = sessionMutex.withLock {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock false
        val app = context.applicationContext ?: context
        val connected = ensureConnectedLocked(app) as? BindOutcome.Connected ?: return@withLock false
        runCatching {
            withContext(Dispatchers.IO) { connected.service.setSamsungPointerSizeStep(step) }
        }.getOrDefault(false)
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

    suspend fun beginFullOverlayLease(
        context: Context,
        sessionId: String,
        leaseMs: Long,
        hardMaxDurationMs: Long,
        dexDisplayId: Int,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.beginFullOverlayLease(sessionId, leaseMs, hardMaxDurationMs, dexDisplayId, clientToken)
    }

    /** Fast non-blocking-UI renewal on the sampling/lease thread using the active Binder directly. */
    fun renewFullOverlayLeaseDirect(sessionId: String, leaseMs: Long): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.renewFullOverlayLease(sessionId, leaseMs)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Transition-only native cursor visibility toggle on the dedicated sampling thread
     * (never called per-frame, never called on UI thread).
     */
    fun setFullOverlayNativeHiddenDirect(sessionId: String, hide: Boolean): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.setFullOverlayNativeHidden(sessionId, hide)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Low-frequency off-hot-path Overlay Visibility & System Popup query on the isolated visibility monitor
     * thread (never called per-frame, never called on UI thread, zero shell process spawning).
     */
    fun readOverlayVisibilityAndPopupsBlocking(dexDisplayId: Int): OverlayVisibilityMonitor.OverlayVisibilitySnapshot {
        val svc = boundService ?: return OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
            reason = "service_not_bound",
            source = "client",
            capturedAtMs = SystemClock.elapsedRealtime(),
        )
        val binder = boundBinder ?: return OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
            visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
            reason = "binder_null",
            source = "client",
            capturedAtMs = SystemClock.elapsedRealtime(),
        )
        if (!binder.isBinderAlive) {
            return OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
                visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
                reason = "binder_dead",
                source = "client",
                capturedAtMs = SystemClock.elapsedRealtime(),
            )
        }
        return try {
            val raw = svc.readSystemPopupRegions(dexDisplayId)
            OverlayVisibilityMonitor.decodePayload(raw, SystemClock.elapsedRealtime())
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
                visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
                reason = "dead_object",
                source = "client",
                capturedAtMs = SystemClock.elapsedRealtime(),
            )
        } catch (_: Throwable) {
            OverlayVisibilityMonitor.OverlayVisibilitySnapshot(
                visibility = OverlayVisibilityMonitor.OverlayVisibility.UNKNOWN,
                reason = "ipc_exception",
                source = "client",
                capturedAtMs = SystemClock.elapsedRealtime(),
            )
        }
    }

    suspend fun endFullOverlayLease(
        context: Context,
        sessionId: String?,
        reason: String,
    ): CursorFxPolicy.ServiceReply = callService(context) {
        it.endFullOverlayLease(sessionId, reason)
    }

    suspend fun testNativeCursorHideTimed(context: Context, durationSec: Int): CursorFxPolicy.ServiceReply =
        callService(context) { it.testNativeCursorHideTimed(durationSec) }

    suspend fun emergencyRestoreAll(context: Context, reason: String): CursorFxPolicy.ServiceReply =
        callService(context) { it.emergencyRestoreAll(reason) }

    /** Enables or disables the passive Shizuku mouse click monitor (only active when Click Highlight is chosen). */
    fun setClickMonitorEnabledDirect(enabled: Boolean, dexDisplayId: Int): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.setClickMonitorEnabled(enabled, dexDisplayId)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Enables or disables passive physical BTN_LEFT tracking for multi-display window drag handoff. */
    fun setMultiDisplayDragMonitorEnabledDirect(enabled: Boolean): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.setMultiDisplayDragMonitorEnabled(enabled)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Reads live Samsung `DisplayTopology` tiles off the hot path (zero hardcoded display IDs). */
    fun readDisplayTopologyBlocking(): MultiDisplayHandoff.TopologySnapshot {
        val svc = boundService ?: return MultiDisplayHandoff.TopologySnapshot.EMPTY
        val binder = boundBinder ?: return MultiDisplayHandoff.TopologySnapshot.EMPTY
        if (!binder.isBinderAlive) return MultiDisplayHandoff.TopologySnapshot.EMPTY
        return try {
            val raw = svc.readDisplayTopology()
            MultiDisplayHandoff.TopologySnapshot.decode(raw, SystemClock.elapsedRealtime())
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            MultiDisplayHandoff.TopologySnapshot.EMPTY
        } catch (_: Throwable) {
            MultiDisplayHandoff.TopologySnapshot.EMPTY
        }
    }

    /** Updates active Shizuku lease target display ID when handoff migrates overlay across monitors. */
    fun updateFullOverlayLeaseDisplayDirect(sessionId: String, newDexDisplayId: Int): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.updateFullOverlayLeaseDisplay(sessionId, newDexDisplayId)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /** Ultra-fast transition-only `forceHideCursor(!nativeVisible)` during Multi-Display Cursor Handoff. */
    fun setHandoffNativeVisibleDirect(sessionId: String, nativeVisible: Boolean): Boolean {
        val svc = boundService ?: return false
        val binder = boundBinder ?: return false
        if (!binder.isBinderAlive) return false
        return try {
            svc.setHandoffNativeVisible(sessionId, nativeVisible)
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Dedicated-thread synchronous Binder read (never call on UI thread!).
     * At most one request in flight; attaches monotonic nanosecond timestamp, exact Binder RTT,
     * real `actualPointerDisplayId`, and physical `BTN_LEFT` state.
     */
    fun readCursorFrameBlocking(
        dexDisplayId: Int,
        usePhysical: Boolean,
        probeOtherDisplays: Boolean = false,
    ): CursorFrameSample? {
        val svc = boundService ?: return null
        val binder = boundBinder ?: return null
        if (!binder.isBinderAlive) return null
        val t0 = SystemClock.elapsedRealtimeNanos()
        return try {
            val arr = svc.readCursorFrameMultiDisplayFast(dexDisplayId, usePhysical, probeOtherDisplays)
            val t1 = SystemClock.elapsedRealtimeNanos()
            if (arr == null || arr.size < 6) return null
            val src = when {
                arr[4] > 1.5f -> "listener"
                arr[4] > 0.5f -> "poll"
                else -> "unknown"
            }
            val leftClicks = if (arr.size >= 7) arr[6].toInt() else 0
            val rightClicks = if (arr.size >= 8) arr[7].toInt() else 0
            val clickMonActive = arr.size >= 9 && arr[8] > 0.5f
            val actualDisplayId = if (arr.size >= 10) arr[9].toInt() else if (arr[2] > 0.5f) dexDisplayId else -1
            val leftBtn = when {
                arr.size < 11 -> MultiDisplayHandoff.PhysicalButtonState.UNKNOWN
                arr[10] > 0.5f -> MultiDisplayHandoff.PhysicalButtonState.DOWN
                arr[10] > -0.5f -> MultiDisplayHandoff.PhysicalButtonState.UP
                else -> MultiDisplayHandoff.PhysicalButtonState.UNKNOWN
            }
            CursorFrameSample(
                x = arr[0],
                y = arr[1],
                validPos = arr[2] > 0.5f,
                pointerType = arr[3].toInt(),
                pointerSource = src,
                forceHideActive = arr[5] > 0.5f,
                leftClickCount = leftClicks,
                rightClickCount = rightClicks,
                clickMonitorActive = clickMonActive,
                actualPointerDisplayId = actualDisplayId,
                leftButtonState = leftBtn,
                sampleTimeNs = t1,
                binderRttNs = (t1 - t0).coerceAtLeast(0L),
            )
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Dedicated-thread dual logical+physical coordinate reader used ONLY when
     * internal calibration debug is active.
     */
    fun readDualCursorCoordsBlocking(dexDisplayId: Int): DualCoordSample? {
        val svc = boundService ?: return null
        val binder = boundBinder ?: return null
        if (!binder.isBinderAlive) return null
        return try {
            val arr = svc.readDualCursorCoordsFast(dexDisplayId)
            if (arr == null || arr.size < 6) return null
            DualCoordSample(
                logicalX = arr[0],
                logicalY = arr[1],
                logicalValid = arr[2] > 0.5f,
                physicalX = arr[3],
                physicalY = arr[4],
                physicalValid = arr[5] > 0.5f,
            )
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
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD", "binder null or dead"))
                        return
                    }
                    val iface = runCatching { ICursorFxService.Stub.asInterface(service) }.getOrNull()
                    if (iface == null) {
                        lastEvent = "as_interface_null"
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_NULL", "asInterface null"))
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
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DISCONNECTED"))
                }

                override fun onBindingDied(name: ComponentName?) {
                    lastEvent = "binding_died"
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                }

                override fun onNullBinding(name: ComponentName?) {
                    lastEvent = "null_binding"
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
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

            val outcome = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() } ?: BindOutcome.Failed("BIND_TIMEOUT")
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

    private fun clearCachedReferences() = synchronized(refLock) { clearCachedReferencesLocked() }

    private fun clearCachedReferencesLocked() {
        val binder = boundBinder
        val recipient = boundDeathRecipient
        if (binder != null && recipient != null) runCatching { binder.unlinkToDeath(recipient, 0) }
        boundBinder = null
        boundDeathRecipient = null
        boundService = null
        boundConnection = null
        boundArgs = null
    }
}
