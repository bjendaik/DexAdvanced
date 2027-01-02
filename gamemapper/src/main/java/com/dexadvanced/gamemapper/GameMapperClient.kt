package com.dexadvanced.gamemapper

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Binder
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
 * Serialized Shizuku UID 2000 UserService binder client for Game Mapper.
 * Handles bind/rebind, binder death, session callbacks, and clean teardown for package updates/removal.
 */
object GameMapperClient {
    private const val PROCESS_SUFFIX = "gamemapper"
    private const val SERVICE_VERSION = GameMapperConstants.USER_SERVICE_VERSION
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 250L

    private val sessionMutex = Mutex()
    private val refLock = Any()
    private val clientToken = Binder()

    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: IGameMapperService? = null
    @Volatile private var boundBinder: IBinder? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var lastBindDiag: String = "idle"
    @Volatile private var onSnapshotReceived: ((SessionRuntimeSnapshot) -> Unit)? = null
    @Volatile private var onServiceDied: (() -> Unit)? = null

    private val callbackStub = object : IGameMapperCallback.Stub() {
        override fun onSessionStateChanged(statusJson: String?) {
            if (statusJson.isNullOrBlank()) return
            val snapshot = SessionRuntimeSnapshot.fromJson(statusJson) ?: return
            onSnapshotReceived?.invoke(snapshot)
        }
    }

    fun setListeners(
        onSnapshot: (SessionRuntimeSnapshot) -> Unit,
        onDied: () -> Unit,
    ) {
        onSnapshotReceived = onSnapshot
        onServiceDied = onDied
    }

    fun lastBindDiagnostic(): String = lastBindDiag

    fun isConnected(): Boolean = boundService != null && boundBinder?.isBinderAlive == true

    private sealed interface BindOutcome {
        data class Connected(val service: IGameMapperService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String) : BindOutcome
    }

    suspend fun probeCapabilities(context: Context, targetDisplayId: Int, overlayGranted: Boolean): GameMapperCapabilities {
        val raw = callString(context) { it.probeCapabilities(targetDisplayId) }
        if (raw == null) {
            val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
            return GameMapperCapabilities(
                probed = false,
                cursorProbeTransientError = shizukuReady,
                cursorProbeError = if (shizukuReady) lastBindDiag else "",
                overlayPermissionGranted = overlayGranted,
                detail = lastBindDiag,
            )
        }
        return GameMapperCapabilities.fromJson(raw, overlayGranted)
    }

    suspend fun listLaunchableApps(context: Context): List<InstalledGameApp>? {
        val raw = callString(context) { it.listLaunchableApps() } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) return null
            val arr = json.optJSONArray("apps") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val pkg = item.optString("packageName", "").trim()
                    val cls = item.optString("className", "").trim()
                    if (pkg.isEmpty() || cls.isEmpty()) continue
                    add(
                        InstalledGameApp(
                            packageName = pkg,
                            className = cls,
                            label = item.optString("label", pkg).ifBlank { pkg },
                            isGameHint = item.optBoolean("isGameHint", false),
                        ),
                    )
                }
            }
        }.getOrNull()
    }

    suspend fun loadAppIconPng(context: Context, packageName: String, className: String, sizePx: Int = 72): ByteArray? =
        sessionMutex.withLock {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock null
            val app = context.applicationContext ?: context
            val connected = ensureConnectedLocked(app) as? BindOutcome.Connected ?: return@withLock null
            try {
                withContext(Dispatchers.IO) { connected.service.loadAppIconPng(packageName, className, sizePx) }
            } catch (_: DeadObjectException) {
                clearCachedReferences()
                null
            } catch (_: Throwable) {
                null
            }
        }

    suspend fun listDisplays(context: Context): List<LiveDisplayInfo>? {
        val raw = callString(context) { it.listDisplays() } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) return null
            val arr = json.optJSONArray("displays") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    val id = d.optInt("displayId", -1)
                    if (id < 0) continue
                    val w = d.optInt("widthPx", 1920).coerceAtLeast(1)
                    val h = d.optInt("heightPx", 1080).coerceAtLeast(1)
                    val work = PixelRect(
                        left = d.optInt("workLeft", 0),
                        top = d.optInt("workTop", 0),
                        right = d.optInt("workRight", w),
                        bottom = d.optInt("workBottom", h),
                    ).takeIf { it.isValid } ?: PixelRect.fromDisplaySize(w, h)
                    add(
                        LiveDisplayInfo(
                            displayId = id,
                            uniqueId = d.optString("uniqueId", ""),
                            name = d.optString("name", "Display #$id"),
                            kind = DisplayKind.fromKey(d.optString("kind", DisplayKind.UNKNOWN.key)),
                            widthPx = w,
                            heightPx = h,
                            dpi = d.optInt("dpi", 160),
                            rotation = d.optInt("rotation", 0),
                            workArea = work,
                            stateOn = d.optBoolean("stateOn", true),
                            dexPriority = d.optInt("dexPriority", 0),
                        ),
                    )
                }
            }
        }.getOrNull()
    }

    suspend fun resolveGameBounds(context: Context, packageName: String, targetDisplayId: Int): GameBounds? {
        val raw = callString(context) { it.resolveGameBounds(packageName, targetDisplayId) } ?: return null
        return runCatching {
            val j = JSONObject(raw)
            if (!j.optBoolean("ok", false)) return null
            GameBounds.fromJson(j.optJSONObject("bounds"))
        }.getOrNull()
    }

    suspend fun launchOrActivateGame(context: Context, packageName: String, className: String, targetDisplayId: Int): Boolean {
        val raw = callString(context) { it.launchOrActivateGame(packageName, className, targetDisplayId) } ?: return false
        return runCatching { JSONObject(raw).optBoolean("ok", false) }.getOrDefault(false)
    }

    suspend fun startSession(context: Context, profile: GameProfile, targetDisplayId: Int): Result<SessionRuntimeSnapshot> {
        val req = JSONObject()
            .put("profile", profile.toJson())
            .put("targetDisplayId", targetDisplayId)
            .toString()
        val raw = callString(context) { it.startSession(req, clientToken, callbackStub) }
            ?: return Result.failure(IllegalStateException(lastBindDiag))
        return runCatching {
            val j = JSONObject(raw)
            if (!j.optBoolean("ok", false)) {
                error(j.optString("reason", "start_failed"))
            }
            val snap = SessionRuntimeSnapshot.fromJson(j.optJSONObject("snapshot")?.toString().orEmpty())
                ?: SessionRuntimeSnapshot(phase = SessionPhase.ACTIVE, profileId = profile.id, packageName = profile.packageName, targetDisplayId = targetDisplayId)
            snap
        }
    }

    suspend fun updateSessionConfig(context: Context, profile: GameProfile): SessionRuntimeSnapshot? {
        val req = JSONObject().put("profile", profile.toJson()).toString()
        val raw = callString(context) { it.updateSessionConfig(req) } ?: return null
        return runCatching {
            val j = JSONObject(raw)
            if (!j.optBoolean("ok", false)) return null
            SessionRuntimeSnapshot.fromJson(j.optJSONObject("snapshot")?.toString().orEmpty())
        }.getOrNull()
    }

    suspend fun setEditingPaused(context: Context, paused: Boolean) {
        callUnit(context) { it.setEditingPaused(paused) }
    }

    suspend fun releaseCursorManual(context: Context) {
        callUnit(context) { it.releaseCursorManual() }
    }

    suspend fun stopSession(context: Context, reason: String) {
        if (!isConnected()) return
        callUnit(context) { it.stopSession(reason) }
    }

    suspend fun getSessionDiagnostics(context: Context): SessionRuntimeSnapshot? {
        if (!isConnected()) return null
        val raw = callString(context) { it.getSessionDiagnostics() } ?: return null
        return SessionRuntimeSnapshot.fromJson(raw)
    }

    suspend fun disconnect() = sessionMutex.withLock {
        val (args, conn, svc) = synchronized(refLock) {
            val triple = Triple(boundArgs, boundConnection, boundService)
            clearCachedReferencesLocked()
            triple
        }
        if (svc != null) {
            withContext(Dispatchers.IO) {
                runCatching { svc.stopSession("teardown") }
                runCatching { svc.destroy() }
            }
        }
        if (args != null && conn != null) {
            withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.unbind(args, conn) }
            }
        }
        lastBindDiag = "disconnected"
    }

    private suspend fun callString(context: Context, block: (IGameMapperService) -> String?): String? =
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
                DiagnosticLog.detail(app, GameMapperConstants.MODULE_ID, "shizuku.ipc", "GameMapperDeadObject", dead.message ?: "dead")
                null
            } catch (t: Throwable) {
                lastBindDiag = "ipc_error:${t.javaClass.simpleName}"
                DiagnosticLog.report(app, GameMapperConstants.MODULE_ID, "shizuku.ipc", t)
                null
            }
        }

    private suspend fun callUnit(context: Context, block: (IGameMapperService) -> Unit) =
        sessionMutex.withLock {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock
            val app = context.applicationContext ?: context
            val connected = ensureConnectedLocked(app) as? BindOutcome.Connected ?: return@withLock
            try {
                withContext(Dispatchers.IO) { block(connected.service) }
            } catch (_: DeadObjectException) {
                clearCachedReferences()
            } catch (t: Throwable) {
                DiagnosticLog.report(app, GameMapperConstants.MODULE_ID, "shizuku.ipc", t)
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

        val component = ComponentName(app.packageName, GameMapperUserService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..MAX_BIND_ATTEMPTS) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                lastBindDiag = "shizuku_not_ready"
                return BindOutcome.Failed("SHIZUKU_NOT_READY")
            }
            val args = ShizukuAccess.service(component, PROCESS_SUFFIX, SERVICE_VERSION, daemon = false)
            val deferred = CompletableDeferred<BindOutcome>()
            val attemptDone = AtomicBoolean(false)

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (attemptDone.get()) return
                    if (service == null || !service.isBinderAlive) {
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                        return
                    }
                    val stub = IGameMapperService.Stub.asInterface(service)
                    val death = IBinder.DeathRecipient {
                        clearCachedReferences()
                        onServiceDied?.invoke()
                    }
                    runCatching { service.linkToDeath(death, 0) }
                    synchronized(refLock) {
                        boundArgs = args
                        boundConnection = this
                        boundService = stub
                        boundBinder = service
                        boundDeathRecipient = death
                    }
                    lastBindDiag = "connected"
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Connected(stub, service))
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    clearCachedReferences()
                    onServiceDied?.invoke()
                }
            }

            withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.bind(args, conn) }.onFailure { err ->
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_ERR:${err.javaClass.simpleName}"))
                }
            }

            val outcome = withTimeoutOrNull(BIND_TIMEOUT_MS) { deferred.await() }
                ?: BindOutcome.Failed("BIND_TIMEOUT")
            attemptDone.set(true)

            if (outcome is BindOutcome.Connected) {
                return outcome
            }
            lastFailure = outcome as BindOutcome.Failed
            lastBindDiag = lastFailure.reason
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, false) }
            }
            if (attempt < MAX_BIND_ATTEMPTS) delay(RETRY_SETTLE_MS)
        }
        return lastFailure
    }

    private fun clearCachedReferences() = synchronized(refLock) {
        clearCachedReferencesLocked()
    }

    private fun clearCachedReferencesLocked() {
        val b = boundBinder
        val dr = boundDeathRecipient
        if (b != null && dr != null) {
            runCatching { b.unlinkToDeath(dr, 0) }
        }
        boundArgs = null
        boundConnection = null
        boundService = null
        boundBinder = null
        boundDeathRecipient = null
    }
}
