package com.dexadvanced.taskmanager

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
import android.os.TransactionTooLargeException
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Centralized generation-scoped Shizuku UserService v5 client for Task Manager.
 *
 * Key DEV5 guarantees:
 * - Single-flight connect/handshake/recovery serialized by [bindMutex] + [SingleFlightConnectionCoordinator].
 * - Every connection has a monotonic `generationId`; callbacks, DeathRecipients, and failing in-flight calls
 *   from an older generation can NEVER clear or invalidate a newer live connection.
 * - Lightweight `handshake()` verifies protocol v5, `moduleId == "taskmanager"`, shell UID 2000, and remote PID
 *   before any telemetry call is dispatched.
 * - Heavy `dumpsys` calls are serialized via [heavyDumpsysMutex] and total concurrent IPC is capped at 2.
 * - Coroutine `CancellationException` is always rethrown and never logged as a Binder failure.
 * - `forceStopPackage` is NEVER auto-retried if Binder is lost after dispatch.
 * - Only Task Manager's own UserService is ever unbound (`remove = true` on mismatch/retirement).
 */
object TaskManagerClient {
    const val MODULE_ID = TaskManagerProtocol.MODULE_ID
    private const val PROCESS_SUFFIX = TaskManagerProtocol.PROCESS_SUFFIX
    private const val SERVICE_VERSION = TaskManagerProtocol.SERVICE_VERSION
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val HANDSHAKE_TIMEOUT_MS = 3_000L
    private const val MAX_CONSECUTIVE_TIMEOUTS = 3
    private const val RETIRE_SETTLE_MS = 200L

    private val bindMutex = Mutex()
    private val heavyDumpsysMutex = Mutex()
    private val sessionLock = Any()
    private val coordinator = SingleFlightConnectionCoordinator()

    private val activeIpcCalls = AtomicInteger(0)
    private val waitingIpcCalls = AtomicInteger(0)
    private val consecutiveTimeouts = AtomicInteger(0)

    @Volatile private var currentSession: ServiceSession? = null
    @Volatile private var activeOp: String = "none"
    @Volatile private var lastPayloadBytes: Int = 0
    @Volatile private var lastTimeoutMs: Long = 0L
    @Volatile private var lastBindDiag: String = "idle"
    @Volatile private var lastBindMs: Long = -1L

    private val _connectionState = MutableStateFlow(BinderConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BinderConnectionState> = _connectionState.asStateFlow()

    private class ServiceSession(
        val generationId: Long,
        val args: Shizuku.UserServiceArgs,
        val connection: ServiceConnection,
        val service: ITaskManagerService,
        val binder: IBinder,
        val deathRecipient: IBinder.DeathRecipient?,
        @Volatile var verified: Boolean = false,
        @Volatile var handshakeInfo: HandshakeInfo? = null,
    )

    data class IpcCallResult(
        val ok: Boolean,
        val json: JSONObject? = null,
        val payloadBytes: Int = 0,
        val elapsedMs: Long = 0L,
        val error: String = "",
        val errorKind: IpcErrorKind = IpcErrorKind.NONE,
        val generationId: Long = 0L,
    )

    fun lastBindDiagnostic(): String = lastBindDiag
    fun lastBindElapsedMs(): Long = lastBindMs
    fun isReady(): Boolean = coordinator.isReady() && currentSession?.let { it.verified && it.binder.isBinderAlive } == true

    fun diagnosticsSnapshot(): ConnectionDiagnosticsSnapshot = coordinator.snapshot(
        activeOp = activeOp,
        activeIpcCount = activeIpcCalls.get(),
        waitingIpcCount = waitingIpcCalls.get(),
        lastPayloadBytes = lastPayloadBytes,
        lastTimeoutMs = lastTimeoutMs,
    )

    fun resetBackoffForManualRetry() {
        coordinator.resetBackoffForManualRetry()
        syncState()
    }

    suspend fun ensureReady(context: Context, isManualRetry: Boolean = false): Pair<HandshakeInfo?, String> {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val statusCode = "shizuku_${ShizukuAccess.status().name.lowercase()}"
            lastBindDiag = statusCode
            coordinator.markDisconnected(statusCode)
            syncState()
            return null to statusCode
        }
        val app = context.applicationContext ?: context
        val outcome = bindMutex.withLock {
            ensureConnectedLocked(app, isManualRetry = isManualRetry)
        }
        syncState()
        return when (outcome) {
            is BindOutcome.Connected -> outcome.session.handshakeInfo to "ok"
            is BindOutcome.Failed -> null to outcome.reason
        }
    }

    suspend fun probeCapabilities(context: Context): Pair<TelemetryCapabilities, IpcCallResult> {
        val res = callJson(context, op = "probeCapabilities", timeoutMs = 4_000L, heavy = false) {
            it.probeCapabilities()
        }
        val j = res.json
        if (!res.ok || j == null) {
            return TelemetryCapabilities(probed = false, error = res.error) to res
        }
        return TelemetryCapabilities(
            probed = j.optBoolean("ok", false),
            shellUid = j.optInt("shellUid", -1),
            androidSdk = j.optInt("androidSdk", 0),
            oneUiPlatform = j.optInt("oneUiPlatform", 0),
            bootId = j.optString("bootId", ""),
            procStatReadable = j.optBoolean("procStatReadable", false),
            procMeminfoReadable = j.optBoolean("procMeminfoReadable", false),
            procPidStatReadable = j.optBoolean("procPidStatReadable", false),
            zramReadable = j.optBoolean("zramReadable", false),
            gpuReadable = j.optBoolean("gpuReadable", false),
            diskstatsReadable = j.optBoolean("diskstatsReadable", false),
            netDevReadable = j.optBoolean("netDevReadable", false),
            appNetstatsReadable = j.optBoolean("appNetstatsReadable", false),
            cpuTempReadable = j.optBoolean("cpuTempReadable", false),
            storageTempReadable = j.optBoolean("storageTempReadable", false),
            userCount = j.optInt("userCount", 1),
        ) to res
    }

    suspend fun readInstalledAppsPage(context: Context, offset: Int, limit: Int): IpcCallResult =
        callJson(context, op = "readInstalledApps:$offset", timeoutMs = 8_000L, heavy = false) {
            it.readInstalledApps(offset, limit)
        }

    suspend fun readCpuAndProcesses(context: Context, includeProcesses: Boolean): IpcCallResult =
        callJson(
            context,
            op = if (includeProcesses) "readCpuAndProcesses" else "readCpuFast",
            timeoutMs = 6_000L,
            heavy = false,
        ) { it.readCpuAndProcesses(includeProcesses) }

    suspend fun readResourceStats(
        context: Context,
        includeZram: Boolean,
        includeGpu: Boolean,
        includeDisk: Boolean,
        includeNet: Boolean,
    ): IpcCallResult = callJson(context, op = "readResourceStats", timeoutMs = 5_000L, heavy = false) {
        it.readResourceStats(includeZram, includeGpu, includeDisk, includeNet)
    }

    suspend fun readAppNetworkStats(context: Context, maxEntries: Int = 180): IpcCallResult =
        callJson(context, op = "readAppNetworkStats", timeoutMs = 7_500L, heavy = true) {
            it.readAppNetworkStats(maxEntries)
        }

    suspend fun readMeminfoPss(context: Context, maxEntries: Int = 200): IpcCallResult =
        callJson(context, op = "readMeminfoPss", timeoutMs = 7_000L, heavy = true) {
            it.readMeminfoPss(maxEntries)
        }

    suspend fun readBatteryStatsSummary(context: Context, maxEntries: Int = 150): IpcCallResult =
        callJson(context, op = "readBatteryStatsSummary", timeoutMs = 9_000L, heavy = true) {
            it.readBatteryStatsSummary(maxEntries)
        }

    suspend fun resetDeltaBaselines(context: Context) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val session = synchronized(sessionLock) { currentSession } ?: return
        if (!session.verified || !session.binder.isBinderAlive) return
        try {
            withTimeoutOrNull(2_000L) {
                withContext(Dispatchers.IO) { session.service.resetDeltaBaselines() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (dead: DeadObjectException) {
            handleGenerationFailure(context.applicationContext ?: context, session, IpcErrorKind.DEAD_OBJECT, "reset_dead")
        } catch (_: Throwable) {
            // Non-fatal baseline reset failure; next sample will establish a fresh delta.
        }
    }

    /**
     * Never auto-retries force-stop when Binder dies or times out after dispatch.
     * Returns `UNVERIFIED` with `detail = "binder_lost_after_send"` so the controller checks
     * process state after reconnect without re-sending the stop command.
     */
    suspend fun forceStopPackage(
        context: Context,
        packageName: String,
        userId: Int,
        expectedUid: Int,
    ): ForceStopResult {
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return ForceStopResult(
                packageName = packageName,
                userId = userId,
                status = ForceStopStatus.SHIZUKU_DISCONNECTED,
                detail = "shizuku_not_ready",
            )
        }
        if (!isReady()) {
            return ForceStopResult(
                packageName = packageName,
                userId = userId,
                status = ForceStopStatus.FAILED,
                detail = "service_not_ready",
            )
        }
        val res = callJson(context, op = "forceStop", timeoutMs = 10_000L, heavy = false) {
            it.forceStopPackage(packageName, userId, expectedUid)
        }
        val j = res.json
        if (j == null) {
            val status = if (BinderErrorClassifier.isAmbiguousAfterSend(res.errorKind)) {
                ForceStopStatus.UNVERIFIED
            } else {
                ForceStopStatus.FAILED
            }
            val detail = if (status == ForceStopStatus.UNVERIFIED) "binder_lost_after_send" else res.error.ifEmpty { lastBindDiag }
            return ForceStopResult(
                packageName = packageName,
                userId = userId,
                status = status,
                detail = detail,
            )
        }
        return runCatching {
            val status = ForceStopStatus.entries.firstOrNull { it.name == j.optString("status") }
                ?: ForceStopStatus.UNVERIFIED
            val reason = ProtectionReason.entries.firstOrNull { it.name == j.optString("protectionReason") }
                ?: ProtectionReason.NONE
            ForceStopResult(
                packageName = j.optString("packageName", packageName),
                userId = j.optInt("userId", userId),
                status = status,
                protectionReason = reason,
                exitCode = j.optInt("exitCode", -1),
                remainingProcesses = j.optInt("remainingProcesses", -1),
                detail = j.optString("detail", ""),
            )
        }.getOrElse {
            ForceStopResult(
                packageName = packageName,
                userId = userId,
                status = ForceStopStatus.UNVERIFIED,
                detail = "malformed_reply",
            )
        }
    }

    suspend fun loadAppIconPng(context: Context, packageName: String, userId: Int, sizePx: Int = 72): ByteArray? {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return null
        val session = synchronized(sessionLock) { currentSession } ?: return null
        if (!session.verified || !session.binder.isBinderAlive) return null
        if (activeIpcCalls.incrementAndGet() > TaskManagerProtocol.MAX_CONCURRENT_IPC) {
            activeIpcCalls.decrementAndGet()
            return null
        }
        return try {
            withTimeoutOrNull(2_500L) {
                withContext(Dispatchers.IO) { session.service.loadAppIconPng(packageName, userId, sizePx) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (dead: DeadObjectException) {
            handleGenerationFailure(context.applicationContext ?: context, session, IpcErrorKind.DEAD_OBJECT, "icon_dead")
            null
        } catch (_: Throwable) {
            null
        } finally {
            activeIpcCalls.decrementAndGet()
        }
    }

    suspend fun disconnect() = bindMutex.withLock {
        val old = synchronized(sessionLock) {
            val s = currentSession
            currentSession = null
            s
        }
        coordinator.markDisconnected("client_disconnect")
        syncState()
        if (old != null) retireSession(old, removeService = true)
        lastBindDiag = "disconnected"
    }

    private sealed interface BindOutcome {
        data class Connected(val session: ServiceSession) : BindOutcome
        data class Failed(val reason: String, val kind: IpcErrorKind) : BindOutcome
    }

    private suspend fun callJson(
        context: Context,
        op: String,
        timeoutMs: Long,
        heavy: Boolean,
        block: (ITaskManagerService) -> String?,
    ): IpcCallResult {
        val startMs = System.currentTimeMillis()
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val code = "shizuku_${ShizukuAccess.status().name.lowercase()}"
            lastBindDiag = code
            coordinator.markDisconnected(code)
            syncState()
            return IpcCallResult(ok = false, error = code, errorKind = IpcErrorKind.SHIZUKU_UNAVAILABLE)
        }

        val app = context.applicationContext ?: context
        val session = when (val outcome = bindMutex.withLock { ensureConnectedLocked(app, isManualRetry = false) }) {
            is BindOutcome.Connected -> outcome.session
            is BindOutcome.Failed -> {
                syncState()
                return IpcCallResult(
                    ok = false,
                    error = outcome.reason,
                    errorKind = outcome.kind,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
            }
        }
        syncState()

        waitingIpcCalls.incrementAndGet()
        return if (heavy) {
            var decremented = false
            try {
                heavyDumpsysMutex.withLock {
                    if (!decremented) {
                        waitingIpcCalls.decrementAndGet()
                        decremented = true
                    }
                    executeOnSession(app, session, op, timeoutMs, startMs, block)
                }
            } finally {
                if (!decremented) waitingIpcCalls.decrementAndGet()
            }
        } else {
            waitingIpcCalls.decrementAndGet()
            executeOnSession(app, session, op, timeoutMs, startMs, block)
        }
    }

    private suspend fun executeOnSession(
        app: Context,
        session: ServiceSession,
        op: String,
        timeoutMs: Long,
        startMs: Long,
        block: (ITaskManagerService) -> String?,
    ): IpcCallResult {
        if (!session.binder.isBinderAlive || coordinator.activeGenerationId() != session.generationId) {
            return IpcCallResult(
                ok = false,
                error = "stale_generation",
                errorKind = IpcErrorKind.DEAD_OBJECT,
                generationId = session.generationId,
            )
        }
        if (activeIpcCalls.incrementAndGet() > TaskManagerProtocol.MAX_CONCURRENT_IPC) {
            activeIpcCalls.decrementAndGet()
            return IpcCallResult(
                ok = false,
                error = "ipc_busy",
                errorKind = IpcErrorKind.IPC_BUSY,
                generationId = session.generationId,
            )
        }
        activeOp = op
        lastTimeoutMs = timeoutMs
        return try {
            val raw = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) { block(session.service) }
            }
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            if (raw == null) {
                val n = consecutiveTimeouts.incrementAndGet()
                if (n >= MAX_CONSECUTIVE_TIMEOUTS) {
                    consecutiveTimeouts.set(0)
                    handleGenerationFailure(app, session, IpcErrorKind.DEAD_OBJECT, "repeated_timeout:$op")
                }
                return IpcCallResult(
                    ok = false,
                    error = "ipc_timeout",
                    errorKind = IpcErrorKind.TIMEOUT,
                    elapsedMs = elapsed,
                    generationId = session.generationId,
                )
            }
            consecutiveTimeouts.set(0)
            if (raw.isBlank()) {
                return IpcCallResult(
                    ok = false,
                    error = "empty_ipc_reply",
                    errorKind = IpcErrorKind.PARSER_ERROR,
                    elapsedMs = elapsed,
                    generationId = session.generationId,
                )
            }
            val bytes = PayloadGuard.utf8ByteSize(raw)
            lastPayloadBytes = bytes
            val parsed = JSONObject(raw)
            val ok = parsed.optBoolean("ok", true)
            val err = parsed.optString("error", "")
            IpcCallResult(
                ok = ok,
                json = parsed,
                payloadBytes = bytes,
                elapsedMs = elapsed,
                error = err,
                errorKind = if (ok) IpcErrorKind.NONE else BinderErrorClassifier.classifyErrorCode(err),
                generationId = session.generationId,
            )
        } catch (ce: CancellationException) {
            // Never classify coroutine cancellation as a Binder failure.
            throw ce
        } catch (_: TransactionTooLargeException) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            DiagnosticLog.detail(app, MODULE_ID, "shizuku.ipc", "TransactionTooLarge", "op=$op,gen=${session.generationId}")
            IpcCallResult(
                ok = false,
                error = "transaction_too_large",
                errorKind = IpcErrorKind.TRANSACTION_TOO_LARGE,
                elapsedMs = elapsed,
                generationId = session.generationId,
            )
        } catch (dead: DeadObjectException) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            handleGenerationFailure(app, session, IpcErrorKind.DEAD_OBJECT, "dead:$op")
            DiagnosticLog.detail(
                app,
                MODULE_ID,
                "shizuku.ipc",
                "TaskManagerDeadObject",
                "op=$op,gen=${session.generationId},${dead.message ?: "dead"}",
            )
            IpcCallResult(
                ok = false,
                error = "dead_object",
                errorKind = IpcErrorKind.DEAD_OBJECT,
                elapsedMs = elapsed,
                generationId = session.generationId,
            )
        } catch (t: Throwable) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            val kind = BinderErrorClassifier.classifyThrowable(t)
            if (BinderErrorClassifier.shouldInvalidateConnection(kind)) {
                handleGenerationFailure(app, session, kind, "${t.javaClass.simpleName}:$op")
            }
            val code = "ipc_error:${t.javaClass.simpleName}"
            lastBindDiag = code
            DiagnosticLog.report(app, MODULE_ID, "shizuku.ipc", t)
            IpcCallResult(
                ok = false,
                error = code,
                errorKind = kind,
                elapsedMs = elapsed,
                generationId = session.generationId,
            )
        } finally {
            activeIpcCalls.decrementAndGet()
            if (activeIpcCalls.get() == 0) activeOp = "none"
        }
    }

    private fun handleGenerationFailure(app: Context, session: ServiceSession, kind: IpcErrorKind, reason: String) {
        val invalidated = coordinator.invalidateIfCurrent(
            genId = session.generationId,
            kind = kind,
            reason = reason,
            nowMs = System.currentTimeMillis(),
        )
        if (!invalidated) return
        synchronized(sessionLock) {
            if (currentSession === session) currentSession = null
        }
        session.deathRecipient?.let { dr -> runCatching { session.binder.unlinkToDeath(dr, 0) } }
        lastBindDiag = reason
        syncState()
    }

    private suspend fun ensureConnectedLocked(app: Context, isManualRetry: Boolean): BindOutcome {
        val existing = synchronized(sessionLock) { currentSession }
        if (existing != null && existing.verified && existing.binder.isBinderAlive &&
            coordinator.activeGenerationId() == existing.generationId
        ) {
            return BindOutcome.Connected(existing)
        }

        // Retire any dead/stale Task Manager session cleanly before creating a new generation.
        if (existing != null) {
            synchronized(sessionLock) {
                if (currentSession === existing) currentSession = null
            }
            retireSession(existing, removeService = true)
            delay(RETIRE_SETTLE_MS)
        }

        val nowMs = System.currentTimeMillis()
        val genId = coordinator.tryBeginConnect(nowMs, isManualRetry = isManualRetry)
            ?: return BindOutcome.Failed(
                reason = if (coordinator.currentState() == BinderConnectionState.BACKOFF) "ipc_backoff" else lastBindDiag.ifEmpty { "bind_unavailable" },
                kind = if (coordinator.currentState() == BinderConnectionState.BACKOFF) IpcErrorKind.IPC_BUSY else IpcErrorKind.SHIZUKU_UNAVAILABLE,
            )
        syncState()

        val bindStartMs = System.currentTimeMillis()
        val component = ComponentName(app.packageName, TaskManagerUserService::class.java.name)
        val args = ShizukuAccess.service(component, PROCESS_SUFFIX, SERVICE_VERSION, daemon = false)
        val deferred = CompletableDeferred<RawBindReply>()
        val attemptDone = AtomicBoolean(false)
        var connRef: ServiceConnection? = null
        var deathRef: IBinder.DeathRecipient? = null
        var binderRef: IBinder? = null

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (attemptDone.get()) return
                if (service == null || !service.isBinderAlive) {
                    if (!deferred.isCompleted) deferred.complete(RawBindReply.Failed("BIND_DEAD", IpcErrorKind.DEAD_OBJECT))
                    return
                }
                val stub = runCatching { ITaskManagerService.Stub.asInterface(service) }.getOrNull()
                if (stub == null) {
                    if (!deferred.isCompleted) deferred.complete(RawBindReply.Failed("BIND_INVALID_STUB", IpcErrorKind.PROTOCOL_MISMATCH))
                    return
                }
                val dr = IBinder.DeathRecipient {
                    val active = synchronized(sessionLock) { currentSession }
                    if (active != null && active.generationId == genId && active.binder === service) {
                        handleGenerationFailure(app, active, IpcErrorKind.DEAD_OBJECT, "death_recipient")
                    } else if (coordinator.activeGenerationId() == genId) {
                        coordinator.invalidateIfCurrent(genId, IpcErrorKind.DEAD_OBJECT, "death_during_bind", System.currentTimeMillis())
                        syncState()
                    }
                }
                runCatching { service.linkToDeath(dr, 0) }
                deathRef = dr
                binderRef = service
                if (!deferred.isCompleted) {
                    deferred.complete(RawBindReply.Bound(stub, service, dr))
                } else {
                    runCatching { service.unlinkToDeath(dr, 0) }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                val active = synchronized(sessionLock) { currentSession }
                if (active != null && active.generationId == genId && active.connection === connRef) {
                    handleGenerationFailure(app, active, IpcErrorKind.DEAD_OBJECT, "onServiceDisconnected")
                }
                if (!deferred.isCompleted) deferred.complete(RawBindReply.Failed("BIND_DISCONNECTED", IpcErrorKind.DEAD_OBJECT))
            }

            override fun onBindingDied(name: ComponentName?) {
                val active = synchronized(sessionLock) { currentSession }
                if (active != null && active.generationId == genId && active.connection === connRef) {
                    handleGenerationFailure(app, active, IpcErrorKind.DEAD_OBJECT, "onBindingDied")
                }
                if (!deferred.isCompleted) deferred.complete(RawBindReply.Failed("BIND_DIED", IpcErrorKind.DEAD_OBJECT))
            }

            override fun onNullBinding(name: ComponentName?) {
                if (!deferred.isCompleted) deferred.complete(RawBindReply.Failed("BIND_NULL", IpcErrorKind.PROTOCOL_MISMATCH))
            }
        }
        connRef = conn

        val bindError = withContext(Dispatchers.Main) {
            runCatching { ShizukuAccess.bind(args, conn) }.exceptionOrNull()
        }
        if (bindError != null) {
            attemptDone.set(true)
            val reason = "BIND_EXCEPTION:${bindError.javaClass.simpleName}"
            lastBindDiag = reason
            lastBindMs = (System.currentTimeMillis() - bindStartMs).coerceAtLeast(0L)
            coordinator.markConnectFailed(genId, reason, System.currentTimeMillis())
            syncState()
            DiagnosticLog.report(app, MODULE_ID, "shizuku.bind", bindError)
            return BindOutcome.Failed(reason, BinderErrorClassifier.classifyThrowable(bindError))
        }

        val reply = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
            ?: RawBindReply.Failed("BIND_TIMEOUT", IpcErrorKind.TIMEOUT)
        attemptDone.set(true)
        val elapsedBindMs = (System.currentTimeMillis() - bindStartMs).coerceAtLeast(0L)
        lastBindMs = elapsedBindMs

        if (reply is RawBindReply.Failed) {
            lastBindDiag = reply.reason
            deathRef?.let { dr -> binderRef?.let { b -> runCatching { b.unlinkToDeath(dr, 0) } } }
            withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.unbind(args, conn) }
            }
            coordinator.markConnectFailed(genId, reply.reason, System.currentTimeMillis())
            syncState()
            return BindOutcome.Failed(reply.reason, reply.kind)
        }

        val bound = reply as RawBindReply.Bound
        val session = ServiceSession(
            generationId = genId,
            args = args,
            connection = conn,
            service = bound.service,
            binder = bound.binder,
            deathRecipient = bound.deathRecipient,
        )

        // Lightweight protocol/UID/PID handshake before accepting this generation.
        coordinator.markVerifying(genId, elapsedBindMs)
        syncState()
        val (hs, hsErr, hsKind) = verifyHandshake(session)
        if (hs == null) {
            lastBindDiag = hsErr
            retireSession(session, removeService = true)
            coordinator.markConnectFailed(genId, hsErr, System.currentTimeMillis())
            syncState()
            DiagnosticLog.detail(app, MODULE_ID, "shizuku.handshake", "HandshakeFailed", "gen=$genId,reason=$hsErr")
            return BindOutcome.Failed(hsErr, hsKind)
        }

        session.verified = true
        session.handshakeInfo = hs
        if (!coordinator.markReady(genId, hs)) {
            retireSession(session, removeService = true)
            return BindOutcome.Failed("stale_generation", IpcErrorKind.PROTOCOL_MISMATCH)
        }
        synchronized(sessionLock) { currentSession = session }
        consecutiveTimeouts.set(0)
        lastBindDiag = "connected(gen=$genId,pid=${hs.remotePid},ms=$elapsedBindMs)"
        syncState()
        return BindOutcome.Connected(session)
    }

    private suspend fun verifyHandshake(session: ServiceSession): Triple<HandshakeInfo?, String, IpcErrorKind> {
        return try {
            val raw = withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) {
                withContext(Dispatchers.IO) { session.service.handshake() }
            } ?: return Triple(null, "handshake_timeout", IpcErrorKind.TIMEOUT)
            val j = JSONObject(raw)
            val info = HandshakeInfo(
                ok = j.optBoolean("ok", false),
                protocolVersion = j.optInt("protocolVersion", -1),
                moduleId = j.optString("moduleId", ""),
                remotePid = j.optInt("pid", -1),
                shellUid = j.optInt("shellUid", -1),
                androidSdk = j.optInt("androidSdk", 0),
                oneUiPlatform = j.optInt("oneUiPlatform", 0),
                bootId = j.optString("bootId", ""),
                coreCount = j.optInt("coreCount", 0),
                lastUserServiceError = j.optString("lastError", ""),
            )
            when {
                !info.ok -> Triple(null, "handshake_not_ok", IpcErrorKind.PROTOCOL_MISMATCH)
                info.protocolVersion != SERVICE_VERSION ->
                    Triple(null, "protocol_mismatch:${info.protocolVersion}", IpcErrorKind.PROTOCOL_MISMATCH)
                info.moduleId != MODULE_ID ->
                    Triple(null, "module_mismatch:${info.moduleId}", IpcErrorKind.PROTOCOL_MISMATCH)
                info.shellUid != 2000 ->
                    Triple(null, "unexpected_uid:${info.shellUid}", IpcErrorKind.PERMISSION_DENIED)
                else -> Triple(info, "ok", IpcErrorKind.NONE)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: DeadObjectException) {
            Triple(null, "handshake_dead_object", IpcErrorKind.DEAD_OBJECT)
        } catch (t: Throwable) {
            Triple(null, "handshake_error:${t.javaClass.simpleName}", BinderErrorClassifier.classifyThrowable(t))
        }
    }

    private suspend fun retireSession(session: ServiceSession, removeService: Boolean) {
        session.deathRecipient?.let { dr -> runCatching { session.binder.unlinkToDeath(dr, 0) } }
        withContext(Dispatchers.Main) {
            if (removeService) {
                runCatching { ShizukuAccess.unbind(session.args, session.connection) }
            } else {
                runCatching { Shizuku.unbindUserService(session.args, session.connection, false) }
            }
        }
    }

    private fun syncState() {
        _connectionState.value = coordinator.currentState()
    }

    private sealed interface RawBindReply {
        data class Bound(
            val service: ITaskManagerService,
            val binder: IBinder,
            val deathRecipient: IBinder.DeathRecipient?,
        ) : RawBindReply

        data class Failed(val reason: String, val kind: IpcErrorKind) : RawBindReply
    }
}
