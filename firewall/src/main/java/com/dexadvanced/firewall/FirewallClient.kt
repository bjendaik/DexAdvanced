package com.dexadvanced.firewall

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
 * Serialized Shizuku UID 2000 UserService client for the Internet Firewall module.
 * Handles bind/rebind, binder death notifications, and clean teardown for package updates/removal.
 */
object FirewallClient {
    const val MODULE_ID = "firewall"
    private const val PROCESS_SUFFIX = "firewall"
    private const val SERVICE_VERSION = 2
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 250L

    private val sessionMutex = Mutex()
    private val refLock = Any()

    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: IFirewallService? = null
    @Volatile private var boundBinder: IBinder? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    data class RawProbeReply(val ok: Boolean, val json: JSONObject? = null, val error: String = "")

    data class RawMutationReply(
        val exitCode: Int,
        val output: String,
        val afterChain3: Boolean?,
        val afterPkgEnabled: Boolean?,
        val beforePkgEnabled: Boolean?,
        val beforeChain3: Boolean?,
        val afterTc: TrafficControllerSnapshot,
        val beforeTc: TrafficControllerSnapshot = TrafficControllerSnapshot(),
    )

    suspend fun probeFirewall(context: Context): RawProbeReply {
        val raw = callString(context) { it.probeFirewall() }
            ?: return RawProbeReply(ok = false, error = lastBindDiag)
        return runCatching {
            val json = JSONObject(raw)
            RawProbeReply(ok = json.optBoolean("ok", false), json = json, error = json.optString("error", ""))
        }.getOrElse {
            RawProbeReply(ok = false, error = "malformed_probe_reply")
        }
    }

    suspend fun listInstalledApps(context: Context): JSONObject? {
        val raw = callString(context) { it.listInstalledApps() } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            if (json.optBoolean("ok", false)) json else null
        }.getOrNull()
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

    suspend fun setChain3Enabled(context: Context, enabled: Boolean): RawMutationReply? {
        val raw = callString(context) { it.setChain3Enabled(enabled) } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val blockedUids = parseIntSet(json.optJSONArray("tcBlockedUids"))
            RawMutationReply(
                exitCode = json.optInt("exitCode", -1),
                output = json.optString("output", ""),
                beforeChain3 = json.optNullableBoolean("beforeEnabled"),
                afterChain3 = json.optNullableBoolean("afterEnabled"),
                beforePkgEnabled = null,
                afterPkgEnabled = null,
                afterTc = TrafficControllerSnapshot(
                    readable = json.optBoolean("tcReadable", false),
                    hasUidOwnerMap = json.optBoolean("tcReadable", false),
                    blockedUids = blockedUids,
                ),
            )
        }.getOrNull()
    }

    suspend fun setPackageNetworkingEnabled(
        context: Context,
        packageName: String,
        userId: Int,
        expectedUid: Int,
        enabled: Boolean,
        useUserFlag: Boolean,
    ): RawMutationReply? {
        val raw = callString(context) {
            it.setPackageNetworkingEnabled(packageName, userId, expectedUid, enabled, useUserFlag)
        } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val beforeBlockedUids = parseIntSet(json.optJSONArray("beforeTcBlockedUids"))
            val blockedUids = parseIntSet(json.optJSONArray("afterTcBlockedUids"))
            RawMutationReply(
                exitCode = json.optInt("exitCode", -1),
                output = json.optString("output", ""),
                beforeChain3 = json.optNullableBoolean("beforeChain3"),
                afterChain3 = json.optNullableBoolean("afterChain3"),
                beforePkgEnabled = json.optNullableBoolean("beforePkgEnabled"),
                afterPkgEnabled = json.optNullableBoolean("afterPkgEnabled"),
                afterTc = TrafficControllerSnapshot(
                    readable = json.optBoolean("afterTcReadable", false),
                    hasUidOwnerMap = json.optBoolean("afterTcReadable", false),
                    blockedUids = blockedUids,
                    formatLabel = json.optString("afterTcFormat", "unreadable"),
                    totalOwnerEntries = json.optInt("afterTcTotalEntries", 0),
                    summary = json.optString("afterTcSummary", ""),
                ),
                beforeTc = TrafficControllerSnapshot(
                    readable = json.optBoolean("beforeTcReadable", false),
                    hasUidOwnerMap = json.optBoolean("beforeTcReadable", false),
                    blockedUids = beforeBlockedUids,
                    formatLabel = json.optString("beforeTcFormat", "unreadable"),
                    totalOwnerEntries = json.optInt("beforeTcTotalEntries", 0),
                ),
            )
        }.getOrNull()
    }

    suspend fun readPackageFirewallState(
        context: Context,
        packageName: String,
        userId: Int,
        expectedUid: Int,
        useUserFlag: Boolean,
    ): RawMutationReply? {
        val raw = callString(context) {
            it.readPackageFirewallState(packageName, userId, expectedUid, useUserFlag)
        } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            val blockedUids = parseIntSet(json.optJSONArray("tcBlockedUids"))
            RawMutationReply(
                exitCode = 0,
                output = json.optString("pkgRaw", ""),
                beforeChain3 = json.optNullableBoolean("chain3Enabled"),
                afterChain3 = json.optNullableBoolean("chain3Enabled"),
                beforePkgEnabled = json.optNullableBoolean("pkgEnabled"),
                afterPkgEnabled = json.optNullableBoolean("pkgEnabled"),
                afterTc = TrafficControllerSnapshot(
                    readable = json.optBoolean("tcReadable", false),
                    hasUidOwnerMap = json.optBoolean("tcReadable", false),
                    blockedUids = blockedUids,
                ),
            )
        }.getOrNull()
    }

    suspend fun readPrivateDnsState(context: Context): PrivateDnsStateSnapshot {
        val raw = callString(context) { it.readPrivateDnsState() }
            ?: return PrivateDnsStateSnapshot(
                verificationState = PrivateDnsVerificationState.UNKNOWN,
                rawDetail = lastBindDiag,
                lastCheckedAtMs = System.currentTimeMillis(),
            )
        return parseDnsSnapshot(raw)
    }

    suspend fun applyPrivateDns(context: Context, spec: ResolvedDnsSpec): Pair<Boolean, PrivateDnsStateSnapshot> {
        val raw = callString(context) {
            it.applyPrivateDns(spec.mode, spec.specifier.orEmpty())
        } ?: return false to PrivateDnsStateSnapshot(
            verificationState = PrivateDnsVerificationState.UNKNOWN,
            rawDetail = lastBindDiag,
            lastCheckedAtMs = System.currentTimeMillis(),
        )
        return runCatching {
            val json = JSONObject(raw)
            if (json.has("error") && !json.has("verificationState")) {
                false to PrivateDnsStateSnapshot(
                    verificationState = PrivateDnsVerificationState.UNKNOWN,
                    rawDetail = json.optString("error", "dns_apply_error"),
                    lastCheckedAtMs = System.currentTimeMillis(),
                )
            } else {
                val ok = json.optBoolean("ok", false)
                ok to parseDnsSnapshotObject(json)
            }
        }.getOrElse {
            false to PrivateDnsStateSnapshot(
                verificationState = PrivateDnsVerificationState.UNKNOWN,
                rawDetail = "malformed_dns_reply",
                lastCheckedAtMs = System.currentTimeMillis(),
            )
        }
    }

    suspend fun probeDnsResolution(context: Context): Boolean? {
        val raw = callString(context) { it.probeDnsResolution() } ?: return null
        return runCatching {
            JSONObject(raw).optNullableBoolean("ok")
        }.getOrNull()
    }

    private fun parseDnsSnapshot(raw: String): PrivateDnsStateSnapshot = runCatching {
        parseDnsSnapshotObject(JSONObject(raw))
    }.getOrElse {
        PrivateDnsStateSnapshot(
            verificationState = PrivateDnsVerificationState.UNKNOWN,
            rawDetail = "malformed_dns_reply",
            lastCheckedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseDnsSnapshotObject(json: JSONObject): PrivateDnsStateSnapshot {
        val verName = json.optString("verificationState", PrivateDnsVerificationState.UNKNOWN.name)
        val verState = PrivateDnsVerificationState.entries.firstOrNull { it.name == verName }
            ?: PrivateDnsVerificationState.UNKNOWN
        return PrivateDnsStateSnapshot(
            mode = json.optNullableString("mode"),
            specifier = json.optNullableString("specifier"),
            activeNetworkPrivateDns = json.optNullableBoolean("activePrivateDns"),
            activeServerName = json.optNullableString("activeServerName"),
            dumpsysBroken = json.optNullableBoolean("dumpsysBroken"),
            probeOk = json.optNullableBoolean("probeOk"),
            verificationState = verState,
            rawDetail = json.optString("detail", ""),
            lastCheckedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun disconnect() = sessionMutex.withLock {
        stopLocked()
    }

    private sealed interface BindOutcome {
        data class Connected(val service: IFirewallService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String) : BindOutcome
    }

    private suspend fun callString(context: Context, block: (IFirewallService) -> String?): String? =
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
                DiagnosticLog.detail(app, MODULE_ID, "shizuku.ipc", "FirewallDeadObject", dead.message ?: "dead")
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

        val component = ComponentName(app.packageName, FirewallUserService::class.java.name)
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
                    val stub = IFirewallService.Stub.asInterface(service)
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

    private fun JSONObject.optNullableBoolean(key: String): Boolean? =
        if (!has(key) || isNull(key)) null else optBoolean(key)

    private fun JSONObject.optNullableString(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key).trim().takeIf { it.isNotEmpty() }

    private fun parseIntSet(arr: org.json.JSONArray?): Set<Int> {
        if (arr == null) return emptySet()
        val set = LinkedHashSet<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optInt(i, -1)
            if (v >= 0) set.add(v)
        }
        return set
    }
}
