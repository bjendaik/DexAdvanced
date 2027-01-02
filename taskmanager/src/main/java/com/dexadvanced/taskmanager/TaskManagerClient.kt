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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Concurrent-lane Shizuku UserService v4 client for Task Manager.
 * Only service binding/unbinding is serialized by [bindMutex], while [activeIpcCalls] bounds
 * concurrent in-flight Binder calls so a hung remote call cannot accumulate unbounded IO workers.
 */
object TaskManagerClient {
    const val MODULE_ID = "taskmanager"
    private const val PROCESS_SUFFIX = "taskmanager"
    private const val SERVICE_VERSION = 4
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 250L
    private const val MAX_CONSECUTIVE_TIMEOUTS = 3
    private const val TIMEOUT_COOLDOWN_MS = 8_000L

    private val bindMutex = Mutex()
    private val refLock = Any()
    private val activeIpcCalls = java.util.concurrent.atomic.AtomicInteger(0)
    private val consecutiveTimeouts = java.util.concurrent.atomic.AtomicInteger(0)
    private const val MAX_ACTIVE_IPC_CALLS = 4

    @Volatile private var timeoutBackoffUntilMs: Long = 0L
    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: ITaskManagerService? = null
    @Volatile private var boundBinder: IBinder? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var lastBindDiag: String = "idle"
    @Volatile private var lastBindMs: Long = -1L

    data class IpcCallResult(
        val ok: Boolean,
        val json: JSONObject? = null,
        val payloadBytes: Int = 0,
        val elapsedMs: Long = 0L,
        val error: String = "",
    )

    fun lastBindDiagnostic(): String = lastBindDiag
    fun lastBindElapsedMs(): Long = lastBindMs

    suspend fun probeCapabilities(context: Context): Pair<TelemetryCapabilities, IpcCallResult> {
        val res = callJson(context, timeoutMs = 6_000L) { it.probeCapabilities() }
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
        callJson(context, timeoutMs = 8_000L) { it.readInstalledApps(offset, limit) }

    suspend fun readCpuAndProcesses(context: Context, includeProcesses: Boolean): IpcCallResult =
        callJson(context, timeoutMs = 6_000L) { it.readCpuAndProcesses(includeProcesses) }

    suspend fun readResourceStats(
        context: Context,
        includeZram: Boolean,
        includeGpu: Boolean,
        includeDisk: Boolean,
        includeNet: Boolean,
    ): IpcCallResult = callJson(context, timeoutMs = 5_000L) {
        it.readResourceStats(includeZram, includeGpu, includeDisk, includeNet)
    }

    suspend fun readAppNetworkStats(context: Context, maxEntries: Int = 180): IpcCallResult =
        callJson(context, timeoutMs = 7_500L) { it.readAppNetworkStats(maxEntries) }

    suspend fun resetDeltaBaselines(context: Context) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val app = context.applicationContext ?: context
        val connected = bindMutex.withLock { ensureConnectedLocked(app) } as? BindOutcome.Connected ?: return
        runCatching {
            withTimeoutOrNull(2_000L) {
                withContext(Dispatchers.IO) { connected.service.resetDeltaBaselines() }
            }
        }
    }

    suspend fun readMeminfoPss(context: Context, maxEntries: Int = 200): IpcCallResult =
        callJson(context, timeoutMs = 7_000L) { it.readMeminfoPss(maxEntries) }

    suspend fun readBatteryStatsSummary(context: Context, maxEntries: Int = 150): IpcCallResult =
        callJson(context, timeoutMs = 9_000L) { it.readBatteryStatsSummary(maxEntries) }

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
        val res = callJson(context, timeoutMs = 10_000L) { it.forceStopPackage(packageName, userId, expectedUid) }
        val j = res.json ?: return ForceStopResult(
            packageName = packageName,
            userId = userId,
            status = ForceStopStatus.FAILED,
            detail = res.error.ifEmpty { lastBindDiag },
        )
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
        val app = context.applicationContext ?: context
        val connected = bindMutex.withLock { ensureConnectedLocked(app) } as? BindOutcome.Connected ?: return null
        return try {
            withTimeoutOrNull(3_000L) {
                withContext(Dispatchers.IO) { connected.service.loadAppIconPng(packageName, userId, sizePx) }
            }
        } catch (_: DeadObjectException) {
            clearCachedReferences()
            null
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun disconnect() = bindMutex.withLock {
        stopLocked()
    }

    private sealed interface BindOutcome {
        data class Connected(val service: ITaskManagerService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String) : BindOutcome
    }

    private suspend fun callJson(
        context: Context,
        timeoutMs: Long,
        block: (ITaskManagerService) -> String?,
    ): IpcCallResult {
        val startMs = System.currentTimeMillis()
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            lastBindDiag = "shizuku_${ShizukuAccess.status().name.lowercase()}"
            return IpcCallResult(ok = false, error = lastBindDiag, elapsedMs = 0L)
        }
        if (startMs < timeoutBackoffUntilMs) {
            return IpcCallResult(ok = false, error = "ipc_backoff", elapsedMs = 0L)
        }
        if (activeIpcCalls.incrementAndGet() > MAX_ACTIVE_IPC_CALLS) {
            activeIpcCalls.decrementAndGet()
            return IpcCallResult(ok = false, error = "ipc_busy", elapsedMs = 0L)
        }
        try {
            val app = context.applicationContext ?: context
            val connected = bindMutex.withLock { ensureConnectedLocked(app) } as? BindOutcome.Connected
                ?: return IpcCallResult(
                    ok = false,
                    error = lastBindDiag,
                    elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L),
                )
            val raw = withTimeoutOrNull(timeoutMs) {
                withContext(Dispatchers.IO) { block(connected.service) }
            }
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            if (raw == null) {
                val n = consecutiveTimeouts.incrementAndGet()
                if (n >= MAX_CONSECUTIVE_TIMEOUTS) {
                    timeoutBackoffUntilMs = System.currentTimeMillis() + TIMEOUT_COOLDOWN_MS
                    consecutiveTimeouts.set(0)
                    clearCachedReferences()
                    lastBindDiag = "ipc_timeout_backoff"
                }
                return IpcCallResult(ok = false, error = "ipc_timeout", elapsedMs = elapsed)
            }
            consecutiveTimeouts.set(0)
            if (raw.isBlank()) {
                return IpcCallResult(ok = false, error = "empty_ipc_reply", elapsedMs = elapsed)
            }
            val bytes = raw.toByteArray(StandardCharsets.UTF_8).size
            val parsed = JSONObject(raw)
            return IpcCallResult(
                ok = parsed.optBoolean("ok", true),
                json = parsed,
                payloadBytes = bytes,
                elapsedMs = elapsed,
                error = parsed.optString("error", ""),
            )
        } catch (_: TransactionTooLargeException) {
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
            lastBindDiag = "transaction_too_large"
            DiagnosticLog.detail(context.applicationContext ?: context, MODULE_ID, "shizuku.ipc", "TransactionTooLarge", "binder_limit")
            return IpcCallResult(ok = false, error = "transaction_too_large", elapsedMs = elapsed)
        } catch (dead: DeadObjectException) {
            clearCachedReferences()
            lastBindDiag = "dead_object"
            DiagnosticLog.detail(context.applicationContext ?: context, MODULE_ID, "shizuku.ipc", "TaskManagerDeadObject", dead.message ?: "dead")
            return IpcCallResult(ok = false, error = "dead_object", elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
        } catch (t: Throwable) {
            lastBindDiag = "ipc_error:${t.javaClass.simpleName}"
            DiagnosticLog.report(context.applicationContext ?: context, MODULE_ID, "shizuku.ipc", t)
            return IpcCallResult(ok = false, error = lastBindDiag, elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(0L))
        } finally {
            activeIpcCalls.decrementAndGet()
        }
    }

    private suspend fun ensureConnectedLocked(app: Context): BindOutcome {
        val currentService = boundService
        val currentBinder = boundBinder
        if (currentService != null && currentBinder != null && currentBinder.isBinderAlive) {
            return BindOutcome.Connected(currentService, currentBinder)
        }
        val bindStartMs = System.currentTimeMillis()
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

        val component = ComponentName(app.packageName, TaskManagerUserService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..MAX_BIND_ATTEMPTS) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                lastBindDiag = "shizuku_not_ready"
                lastBindMs = (System.currentTimeMillis() - bindStartMs).coerceAtLeast(0L)
                return BindOutcome.Failed("SHIZUKU_NOT_READY")
            }
            val args = ShizukuAccess.service(component, PROCESS_SUFFIX, SERVICE_VERSION, daemon = false)
            val deferred = CompletableDeferred<BindOutcome>()
            val attemptDone = AtomicBoolean(false)
            var deathRecipient: IBinder.DeathRecipient? = null
            var connRef: ServiceConnection? = null

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (attemptDone.get()) return
                    if (service == null || !service.isBinderAlive) {
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                        return
                    }
                    val stub = ITaskManagerService.Stub.asInterface(service)
                    if (stub == null) {
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_INVALID_STUB"))
                        return
                    }
                    val dr = IBinder.DeathRecipient {
                        synchronized(refLock) {
                            if (boundBinder === service) clearCachedReferencesLocked()
                        }
                    }
                    runCatching { service.linkToDeath(dr, 0) }
                    deathRecipient = dr
                    synchronized(refLock) {
                        boundArgs = args
                        boundConnection = connRef
                        boundService = stub
                        boundBinder = service
                        boundDeathRecipient = dr
                    }
                    lastBindDiag = "connected"
                    lastBindMs = (System.currentTimeMillis() - bindStartMs).coerceAtLeast(0L)
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Connected(stub, service))
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    synchronized(refLock) {
                        if (boundConnection === connRef) clearCachedReferencesLocked()
                    }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DISCONNECTED"))
                }
            }
            connRef = conn

            val bindError = withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.bind(args, conn) }.exceptionOrNull()
            }
            if (bindError != null) {
                lastFailure = BindOutcome.Failed("BIND_EXCEPTION:${bindError.javaClass.simpleName}")
                lastBindDiag = lastFailure.reason
                if (attempt < MAX_BIND_ATTEMPTS) delay(RETRY_SETTLE_MS)
                continue
            }

            val outcome = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
                ?: BindOutcome.Failed("BIND_TIMEOUT")
            attemptDone.set(true)
            if (outcome is BindOutcome.Connected) return outcome

            lastFailure = outcome as BindOutcome.Failed
            lastBindDiag = lastFailure.reason
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, false) }
            }
            deathRecipient?.let { dr ->
                synchronized(refLock) {
                    runCatching { boundBinder?.unlinkToDeath(dr, 0) }
                }
            }
            if (attempt < MAX_BIND_ATTEMPTS) delay(RETRY_SETTLE_MS)
        }
        lastBindMs = (System.currentTimeMillis() - bindStartMs).coerceAtLeast(0L)
        return lastFailure
    }

    private suspend fun stopLocked() {
        val (args, conn, binder, dr) = synchronized(refLock) {
            val tuple = Quad(boundArgs, boundConnection, boundBinder, boundDeathRecipient)
            clearCachedReferencesLocked()
            tuple
        }
        if (binder != null && dr != null) {
            runCatching { binder.unlinkToDeath(dr, 0) }
        }
        if (args != null && conn != null) {
            withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.unbind(args, conn) }
            }
        }
        lastBindDiag = "disconnected"
    }

    private fun clearCachedReferences() {
        synchronized(refLock) { clearCachedReferencesLocked() }
    }

    private fun clearCachedReferencesLocked() {
        boundArgs = null
        boundConnection = null
        boundService = null
        boundBinder = null
        boundDeathRecipient = null
    }

    private data class Quad(
        val args: Shizuku.UserServiceArgs?,
        val conn: ServiceConnection?,
        val binder: IBinder?,
        val dr: IBinder.DeathRecipient?,
    )
}
