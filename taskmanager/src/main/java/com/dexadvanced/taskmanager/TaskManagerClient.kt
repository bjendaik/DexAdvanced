package com.dexadvanced.taskmanager

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.DeadObjectException
import android.os.IBinder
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Serialized non-daemon Shizuku UserService client for Task Manager.
 * Uses a single mutex so telemetry and force-stop IPC calls never overlap or duplicate.
 */
object TaskManagerClient {
    const val MODULE_ID = "taskmanager"
    private const val PROCESS_SUFFIX = "taskmanager"
    private const val SERVICE_VERSION = 1
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 250L

    private val sessionMutex = Mutex()
    private val refLock = Any()

    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: ITaskManagerService? = null
    @Volatile private var boundBinder: IBinder? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    suspend fun probeCapabilities(context: Context): TelemetryCapabilities {
        val raw = callString(context) { it.probeCapabilities() }
            ?: return TelemetryCapabilities(probed = false, error = lastBindDiag)
        return runCatching {
            val j = JSONObject(raw)
            TelemetryCapabilities(
                probed = j.optBoolean("ok", false),
                shellUid = j.optInt("shellUid", -1),
                androidSdk = j.optInt("androidSdk", 0),
                oneUiPlatform = j.optInt("oneUiPlatform", 0),
                bootId = j.optString("bootId", ""),
                procStatReadable = j.optBoolean("procStatReadable", false),
                procMeminfoReadable = j.optBoolean("procMeminfoReadable", false),
                procPidStatReadable = j.optBoolean("procPidStatReadable", false),
                dumpsysCpuinfoReadable = j.optBoolean("dumpsysCpuinfoReadable", false),
                dumpsysMeminfoReadable = j.optBoolean("dumpsysMeminfoReadable", false),
                dumpsysBatteryStatsReadable = j.optBoolean("dumpsysBatteryStatsReadable", false),
                psReadable = j.optBoolean("psReadable", false),
                userCount = j.optInt("userCount", 1),
            )
        }.getOrElse {
            TelemetryCapabilities(probed = false, error = "malformed_probe")
        }
    }

    suspend fun readTelemetry(
        context: Context,
        includeMeminfoDump: Boolean,
        includeBatteryStats: Boolean,
    ): JSONObject? {
        val raw = callString(context) { it.readTelemetry(includeMeminfoDump, includeBatteryStats) }
            ?: return null
        return runCatching {
            val j = JSONObject(raw)
            if (j.optBoolean("ok", false)) j else null
        }.getOrNull()
    }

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
        val raw = callString(context) { it.forceStopPackage(packageName, userId, expectedUid) }
            ?: return ForceStopResult(
                packageName = packageName,
                userId = userId,
                status = ForceStopStatus.FAILED,
                detail = lastBindDiag,
            )
        return runCatching {
            val j = JSONObject(raw)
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

    suspend fun loadAppIconPng(context: Context, packageName: String, userId: Int, sizePx: Int = 72): ByteArray? =
        sessionMutex.withLock {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock null
            val app = context.applicationContext ?: context
            val connected = ensureConnectedLocked(app) as? BindOutcome.Connected ?: return@withLock null
            try {
                withContext(Dispatchers.IO) { connected.service.loadAppIconPng(packageName, userId, sizePx) }
            } catch (_: DeadObjectException) {
                clearCachedReferences()
                null
            } catch (_: Throwable) {
                null
            }
        }

    suspend fun disconnect() = sessionMutex.withLock {
        stopLocked()
    }

    private sealed interface BindOutcome {
        data class Connected(val service: ITaskManagerService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String) : BindOutcome
    }

    private suspend fun callString(context: Context, block: (ITaskManagerService) -> String?): String? =
        sessionMutex.withLock {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                lastBindDiag = "shizuku_${ShizukuAccess.status().name.lowercase()}"
                return@withLock null
            }
            val app = context.applicationContext ?: context
            val connected = ensureConnectedLocked(app) as? BindOutcome.Connected ?: return@withLock null
            try {
                withContext(Dispatchers.IO) { block(connected.service) }
            } catch (dead: DeadObjectException) {
                clearCachedReferences()
                lastBindDiag = "dead_object"
                DiagnosticLog.detail(app, MODULE_ID, "shizuku.ipc", "TaskManagerDeadObject", dead.message ?: "dead")
                null
            } catch (t: Throwable) {
                lastBindDiag = "ipc_error:${t.javaClass.simpleName}"
                DiagnosticLog.report(app, MODULE_ID, "shizuku.ipc", t)
                null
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

        val component = ComponentName(app.packageName, TaskManagerUserService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..MAX_BIND_ATTEMPTS) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                lastBindDiag = "shizuku_not_ready"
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
