package com.dexadvanced.taskmanager

import java.nio.charset.StandardCharsets

/**
 * Pure connection state machine, error classifier, payload guard, and generation-scoped
 * single-flight coordinator for Task Manager's Shizuku UserService (protocol v5).
 *
 * Designed to be 100% JVM unit-testable without Android/Robolectric dependencies.
 */
enum class BinderConnectionState {
    DISCONNECTED,
    CONNECTING,
    VERIFYING,
    READY,
    RECOVERING,
    BACKOFF,
    ERROR,
}

enum class IpcErrorKind {
    NONE,
    DEAD_OBJECT,
    BINDER_TRANSACTION_FAILED,
    TRANSACTION_TOO_LARGE,
    TIMEOUT,
    IPC_BUSY,
    SHIZUKU_UNAVAILABLE,
    PERMISSION_DENIED,
    PROTOCOL_MISMATCH,
    PARSER_ERROR,
    FIRMWARE_UNSUPPORTED,
    CANCELLED,
    UNKNOWN,
}

data class HandshakeInfo(
    val ok: Boolean,
    val protocolVersion: Int = -1,
    val moduleId: String = "",
    val remotePid: Int = -1,
    val shellUid: Int = -1,
    val androidSdk: Int = 0,
    val oneUiPlatform: Int = 0,
    val bootId: String = "",
    val coreCount: Int = 0,
    val lastUserServiceError: String = "",
)

data class ConnectionDiagnosticsSnapshot(
    val state: BinderConnectionState = BinderConnectionState.DISCONNECTED,
    val generationId: Long = 0L,
    val protocolVersion: Int = TaskManagerProtocol.SERVICE_VERSION,
    val remotePid: Int = -1,
    val shellUid: Int = -1,
    val moduleVersionAtBind: String = TaskManagerProtocol.MODULE_VERSION,
    val bindMs: Long = -1L,
    val handshakeStatus: String = "idle",
    val lastDeadAtMs: Long = 0L,
    val invalidationReason: String = "",
    val reconnectAttempts: Int = 0,
    val reconnectSucceeded: Int = 0,
    val reconnectFailed: Int = 0,
    val activeOp: String = "none",
    val activeIpcCount: Int = 0,
    val waitingIpcCount: Int = 0,
    val lastPayloadBytes: Int = 0,
    val lastTimeoutMs: Long = 0L,
    val backoffUntilMs: Long = 0L,
    val lastUserServiceError: String = "",
    val deadCountSession: Int = 0,
)

object TaskManagerProtocol {
    const val MODULE_ID = "taskmanager"
    const val MODULE_VERSION = "0.1.0-dev.5"
    const val PROCESS_SUFFIX = "taskmanager"
    const val SERVICE_VERSION = 5
    const val MAX_CONCURRENT_IPC = 2
    const val MAX_AUTO_RECONNECT_ATTEMPTS = 5
    const val MAX_REPLY_BYTES = 384 * 1024 // Leaves safe headroom below Binder's ~1 MB shared buffer.
    private val BACKOFF_SCHEDULE_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

    fun backoffDelayMs(attemptNumber: Int): Long {
        if (attemptNumber <= 0) return BACKOFF_SCHEDULE_MS[0]
        val idx = (attemptNumber - 1).coerceIn(0, BACKOFF_SCHEDULE_MS.lastIndex)
        return BACKOFF_SCHEDULE_MS[idx]
    }
}

object BinderErrorClassifier {
    fun classifyThrowable(t: Throwable): IpcErrorKind {
        val name = t.javaClass.simpleName
        val msg = t.message.orEmpty().lowercase()
        return when {
            name == "CancellationException" || name == "JobCancellationException" || name == "TimeoutCancellationException" ->
                if (name == "TimeoutCancellationException") IpcErrorKind.TIMEOUT else IpcErrorKind.CANCELLED
            name == "DeadObjectException" -> IpcErrorKind.DEAD_OBJECT
            name == "TransactionTooLargeException" -> IpcErrorKind.TRANSACTION_TOO_LARGE
            name == "SecurityException" -> IpcErrorKind.PERMISSION_DENIED
            name == "JSONException" -> IpcErrorKind.PARSER_ERROR
            name == "RemoteException" -> {
                if (msg.contains("dead") || msg.contains("binder died") || msg.contains("failed on small parcel")) {
                    IpcErrorKind.DEAD_OBJECT
                } else {
                    IpcErrorKind.BINDER_TRANSACTION_FAILED
                }
            }
            msg.contains("deadobject") || msg.contains("binder died") -> IpcErrorKind.DEAD_OBJECT
            else -> IpcErrorKind.UNKNOWN
        }
    }

    fun classifyErrorCode(code: String): IpcErrorKind = when {
        code == "dead_object" || code == "binder_died" -> IpcErrorKind.DEAD_OBJECT
        code == "transaction_too_large" -> IpcErrorKind.TRANSACTION_TOO_LARGE
        code == "ipc_timeout" || code == "timeout" -> IpcErrorKind.TIMEOUT
        code == "ipc_busy" || code == "ipc_backoff" -> IpcErrorKind.IPC_BUSY
        code == "protocol_mismatch" || code == "handshake_failed" -> IpcErrorKind.PROTOCOL_MISMATCH
        code.startsWith("shizuku_") || code == "SHIZUKU_NOT_READY" -> IpcErrorKind.SHIZUKU_UNAVAILABLE
        code == "permission_denied" -> IpcErrorKind.PERMISSION_DENIED
        code == "unrecognized_format" || code == "app_netstats_unavailable" || code == "unsupported" ->
            IpcErrorKind.FIRMWARE_UNSUPPORTED
        code == "malformed_reply" || code == "empty_ipc_reply" -> IpcErrorKind.PARSER_ERROR
        code == "cancelled" -> IpcErrorKind.CANCELLED
        code.isEmpty() -> IpcErrorKind.NONE
        else -> IpcErrorKind.UNKNOWN
    }

    /** Only transport/lifecycle errors warrant tearing down the UserService connection. */
    fun shouldInvalidateConnection(kind: IpcErrorKind): Boolean = when (kind) {
        IpcErrorKind.DEAD_OBJECT,
        IpcErrorKind.BINDER_TRANSACTION_FAILED,
        IpcErrorKind.PROTOCOL_MISMATCH,
        IpcErrorKind.SHIZUKU_UNAVAILABLE,
        -> true
        IpcErrorKind.TRANSACTION_TOO_LARGE,
        IpcErrorKind.TIMEOUT,
        IpcErrorKind.IPC_BUSY,
        IpcErrorKind.PERMISSION_DENIED,
        IpcErrorKind.PARSER_ERROR,
        IpcErrorKind.FIRMWARE_UNSUPPORTED,
        IpcErrorKind.CANCELLED,
        IpcErrorKind.NONE,
        IpcErrorKind.UNKNOWN,
        -> false
    }

    /** Force-stop must never be auto-retried when transport fails after dispatch. */
    fun isAmbiguousAfterSend(kind: IpcErrorKind): Boolean = when (kind) {
        IpcErrorKind.DEAD_OBJECT,
        IpcErrorKind.BINDER_TRANSACTION_FAILED,
        IpcErrorKind.TIMEOUT,
        -> true
        else -> false
    }
}

object PayloadGuard {
    fun utf8ByteSize(text: String): Int = text.toByteArray(StandardCharsets.UTF_8).size

    fun exceedsLimit(text: String, limitBytes: Int = TaskManagerProtocol.MAX_REPLY_BYTES): Boolean =
        utf8ByteSize(text) > limitBytes

    /** Verifies whether adding another serialized JSON item stays safely within [limitBytes]. */
    fun canAppend(currentBytes: Int, itemBytes: Int, limitBytes: Int = TaskManagerProtocol.MAX_REPLY_BYTES): Boolean =
        currentBytes + itemBytes + 2 <= limitBytes
}

/**
 * Pure generation-scoped state coordinator ensuring:
 * 1) Stale callbacks / DeathRecipients from an older generation NEVER invalidate a newer connection.
 * 2) Multiple concurrent callers hitting DeadObjectException trigger ONE single-flight recovery.
 * 3) Bounded exponential backoff prevents bind loops.
 */
class SingleFlightConnectionCoordinator(
    private val maxAutoAttempts: Int = TaskManagerProtocol.MAX_AUTO_RECONNECT_ATTEMPTS,
) {
    private val lock = Any()
    private var nextGenId: Long = 1L
    private var activeGenId: Long = 0L
    private var state: BinderConnectionState = BinderConnectionState.DISCONNECTED
    private var consecutiveFailures: Int = 0
    private var backoffUntilMs: Long = 0L
    private var lastDeadAtMs: Long = 0L
    private var invalidationReason: String = ""
    private var reconnectAttempts: Int = 0
    private var reconnectSucceeded: Int = 0
    private var reconnectFailed: Int = 0
    private var deadCountSession: Int = 0
    private var handshakeStatus: String = "idle"
    private var lastUserServiceError: String = ""
    private var remotePid: Int = -1
    private var shellUid: Int = -1
    private var bindMs: Long = -1L
    private var wasPreviouslyReady: Boolean = false
    private var connectInFlight: Boolean = false

    fun currentState(): BinderConnectionState = synchronized(lock) { state }
    fun activeGenerationId(): Long = synchronized(lock) { activeGenId }
    fun isReady(): Boolean = synchronized(lock) { state == BinderConnectionState.READY && activeGenId > 0L }

    fun tryBeginConnect(nowMs: Long, isManualRetry: Boolean = false): Long? = synchronized(lock) {
        if (connectInFlight) return null
        if (!isManualRetry) {
            if (state == BinderConnectionState.ERROR && consecutiveFailures >= maxAutoAttempts) return null
            if (nowMs < backoffUntilMs) return null
        } else {
            consecutiveFailures = 0
            backoffUntilMs = 0L
        }
        connectInFlight = true
        val genId = nextGenId++
        activeGenId = genId
        if (wasPreviouslyReady) {
            state = BinderConnectionState.RECOVERING
            reconnectAttempts++
        } else {
            state = BinderConnectionState.CONNECTING
        }
        handshakeStatus = "pending"
        genId
    }

    fun markVerifying(genId: Long, elapsedBindMs: Long): Boolean = synchronized(lock) {
        if (genId != activeGenId) return false
        bindMs = elapsedBindMs
        state = BinderConnectionState.VERIFYING
        handshakeStatus = "verifying"
        true
    }

    fun markReady(genId: Long, info: HandshakeInfo): Boolean = synchronized(lock) {
        if (genId != activeGenId) return false
        if (!info.ok || info.protocolVersion != TaskManagerProtocol.SERVICE_VERSION ||
            info.moduleId != TaskManagerProtocol.MODULE_ID || info.shellUid != 2000
        ) {
            return false
        }
        connectInFlight = false
        val recovering = wasPreviouslyReady
        wasPreviouslyReady = true
        state = BinderConnectionState.READY
        consecutiveFailures = 0
        backoffUntilMs = 0L
        handshakeStatus = "ok"
        remotePid = info.remotePid
        shellUid = info.shellUid
        if (info.lastUserServiceError.isNotEmpty()) lastUserServiceError = info.lastUserServiceError
        if (recovering) reconnectSucceeded++
        true
    }

    fun markConnectFailed(genId: Long, reason: String, nowMs: Long): BinderConnectionState = synchronized(lock) {
        if (genId != activeGenId) return state
        connectInFlight = false
        activeGenId = 0L
        invalidationReason = reason
        handshakeStatus = "failed:$reason"
        remotePid = -1
        consecutiveFailures++
        if (wasPreviouslyReady) reconnectFailed++
        if (consecutiveFailures >= maxAutoAttempts) {
            state = BinderConnectionState.ERROR
            backoffUntilMs = 0L
        } else {
            state = BinderConnectionState.BACKOFF
            backoffUntilMs = nowMs + TaskManagerProtocol.backoffDelayMs(consecutiveFailures)
        }
        state
    }

    /**
     * Invalidates ONLY if [genId] matches the currently active generation.
     * Returns true if this call actually transitioned the connection out of active state.
     */
    fun invalidateIfCurrent(genId: Long, kind: IpcErrorKind, reason: String, nowMs: Long): Boolean = synchronized(lock) {
        if (genId <= 0L || genId != activeGenId) return false
        activeGenId = 0L
        connectInFlight = false
        invalidationReason = reason
        remotePid = -1
        if (kind == IpcErrorKind.DEAD_OBJECT || kind == IpcErrorKind.BINDER_TRANSACTION_FAILED) {
            lastDeadAtMs = nowMs
            deadCountSession++
        }
        state = if (kind == IpcErrorKind.SHIZUKU_UNAVAILABLE) {
            BinderConnectionState.DISCONNECTED
        } else {
            BinderConnectionState.RECOVERING
        }
        true
    }

    fun markDisconnected(reason: String = "disconnected") = synchronized(lock) {
        activeGenId = 0L
        connectInFlight = false
        remotePid = -1
        invalidationReason = reason
        handshakeStatus = "idle"
        state = BinderConnectionState.DISCONNECTED
    }

    fun resetBackoffForManualRetry() = synchronized(lock) {
        consecutiveFailures = 0
        backoffUntilMs = 0L
        if (state == BinderConnectionState.ERROR || state == BinderConnectionState.BACKOFF) {
            state = BinderConnectionState.DISCONNECTED
        }
    }

    fun snapshot(
        activeOp: String,
        activeIpcCount: Int,
        waitingIpcCount: Int,
        lastPayloadBytes: Int,
        lastTimeoutMs: Long,
    ): ConnectionDiagnosticsSnapshot = synchronized(lock) {
        ConnectionDiagnosticsSnapshot(
            state = state,
            generationId = activeGenId,
            protocolVersion = TaskManagerProtocol.SERVICE_VERSION,
            remotePid = remotePid,
            shellUid = shellUid,
            moduleVersionAtBind = TaskManagerProtocol.MODULE_VERSION,
            bindMs = bindMs,
            handshakeStatus = handshakeStatus,
            lastDeadAtMs = lastDeadAtMs,
            invalidationReason = invalidationReason,
            reconnectAttempts = reconnectAttempts,
            reconnectSucceeded = reconnectSucceeded,
            reconnectFailed = reconnectFailed,
            activeOp = activeOp,
            activeIpcCount = activeIpcCount,
            waitingIpcCount = waitingIpcCount,
            lastPayloadBytes = lastPayloadBytes,
            lastTimeoutMs = lastTimeoutMs,
            backoffUntilMs = backoffUntilMs,
            lastUserServiceError = lastUserServiceError,
            deadCountSession = deadCountSession,
        )
    }
}
