package com.dexadvanced.workspace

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
 * Serialized Shizuku UID 2000 UserService client for Workspace Manager.
 * Safely binds/rebinds on demand, tracks binder death, and cleanly tears down for package changes.
 */
object WorkspaceClient {
    const val MODULE_ID = "workspace"
    private const val PROCESS_SUFFIX = "workspace"
    private const val SERVICE_VERSION = 2
    private const val BIND_TIMEOUT_MS = 8_000L
    private const val MAX_BIND_ATTEMPTS = 2
    private const val RETRY_SETTLE_MS = 250L

    private val sessionMutex = Mutex()
    private val refLock = Any()

    @Volatile private var boundArgs: Shizuku.UserServiceArgs? = null
    @Volatile private var boundConnection: ServiceConnection? = null
    @Volatile private var boundService: IWorkspaceService? = null
    @Volatile private var boundBinder: IBinder? = null
    @Volatile private var boundDeathRecipient: IBinder.DeathRecipient? = null
    @Volatile private var lastBindDiag: String = "idle"

    fun lastBindDiagnostic(): String = lastBindDiag

    fun isConnected(): Boolean = boundService != null && boundBinder?.isBinderAlive == true

    private sealed interface BindOutcome {
        data class Connected(val service: IWorkspaceService, val binder: IBinder) : BindOutcome
        data class Failed(val reason: String, val detail: String = "") : BindOutcome
    }

    suspend fun probeCapabilities(context: Context, targetDisplayId: Int): WorkspaceCapabilities {
        val raw = callString(context) { it.probeCapabilities(targetDisplayId) } ?: return WorkspaceCapabilities()
        return WorkspaceCapabilities.fromJson(raw)
    }

    suspend fun listLaunchableApps(context: Context): List<InstalledAppInfo>? {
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
                        InstalledAppInfo(
                            packageName = pkg,
                            className = cls,
                            label = item.optString("label", pkg).ifBlank { pkg },
                            resizeable = item.optBoolean("resizeable", true),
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
                            workAreaSource = d.optString("workAreaSource", "unknown"),
                            stateOn = d.optBoolean("stateOn", true),
                            dexPriority = d.optInt("dexPriority", 0),
                        ),
                    )
                }
            }
        }.getOrNull()
    }

    data class LiveTaskSnapshot(
        val taskId: Int,
        val displayId: Int,
        val rootTaskId: Int,
        val packageName: String,
        val className: String,
        val label: String,
        val windowingMode: String,
        val visible: Boolean,
        val bounds: PixelRect?,
    )

    suspend fun listActiveTasks(context: Context, displayId: Int): List<LiveTaskSnapshot>? {
        val raw = callString(context) { it.listActiveTasks(displayId) } ?: return null
        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) return null
            val arr = json.optJSONArray("tasks") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    val pkg = t.optString("packageName", "").trim()
                    if (pkg.isEmpty()) continue
                    val bounds = if (t.has("left") && t.has("right")) {
                        PixelRect(
                            t.optInt("left", 0),
                            t.optInt("top", 0),
                            t.optInt("right", 0),
                            t.optInt("bottom", 0),
                        ).takeIf { it.isValid }
                    } else null
                    add(
                        LiveTaskSnapshot(
                            taskId = t.optInt("taskId", -1),
                            displayId = t.optInt("displayId", -1),
                            rootTaskId = t.optInt("rootTaskId", -1),
                            packageName = pkg,
                            className = t.optString("className", "").trim(),
                            label = t.optString("label", pkg).ifBlank { pkg },
                            windowingMode = t.optString("windowingMode", "unknown"),
                            visible = t.optBoolean("visible", false),
                            bounds = bounds,
                        ),
                    )
                }
            }
        }.getOrNull()
    }

    suspend fun launchAndPlaceApp(
        context: Context,
        app: WorkspaceAppEntry,
        targetDisplayId: Int,
        targetWindowingMode: Int,
        requestedBounds: PixelRect?,
    ): AppLaunchResult {
        val req = JSONObject()
            .put("packageName", app.packageName)
            .put("className", app.className)
            .put("targetDisplayId", targetDisplayId)
            .put("targetWindowingMode", targetWindowingMode)
            .put("applyBounds", requestedBounds != null)
            .apply {
                if (requestedBounds != null) {
                    put("left", requestedBounds.left)
                    put("top", requestedBounds.top)
                    put("right", requestedBounds.right)
                    put("bottom", requestedBounds.bottom)
                }
            }
        val raw = callString(context) { it.launchAndPlaceApp(req.toString()) }
            ?: return AppLaunchResult(
                app = app,
                outcome = AppLaunchOutcome.LAUNCH_FAILED,
                requestedBounds = requestedBounds,
                detail = "shizuku_service_unavailable",
            )

        return runCatching {
            val json = JSONObject(raw)
            val outcomeName = json.optString("outcome", AppLaunchOutcome.LAUNCH_FAILED.name)
            val outcome = AppLaunchOutcome.entries.firstOrNull { it.name == outcomeName }
                ?: AppLaunchOutcome.LAUNCH_FAILED
            val actualBounds = if (json.has("actualLeft") && json.has("actualRight")) {
                PixelRect(
                    json.optInt("actualLeft", 0),
                    json.optInt("actualTop", 0),
                    json.optInt("actualRight", 0),
                    json.optInt("actualBottom", 0),
                ).takeIf { it.isValid }
            } else null
            AppLaunchResult(
                app = app,
                outcome = outcome,
                taskId = json.optInt("taskId", -1),
                reusedExistingTask = json.optBoolean("reusedExistingTask", false),
                actualDisplayId = json.optInt("actualDisplayId", -1),
                actualWindowingMode = json.optString("actualWindowingMode", ""),
                requestedBounds = requestedBounds,
                actualBounds = actualBounds,
                detail = json.optString("detail", ""),
            )
        }.getOrElse {
            AppLaunchResult(
                app = app,
                outcome = AppLaunchOutcome.LAUNCH_FAILED,
                requestedBounds = requestedBounds,
                detail = "malformed_service_reply",
            )
        }
    }

    suspend fun disconnect() = sessionMutex.withLock {
        stopLocked()
    }

    private suspend fun callString(context: Context, block: (IWorkspaceService) -> String?): String? =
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
                DiagnosticLog.detail(app, MODULE_ID, "shizuku.ipc", "WorkspaceDeadObject", dead.message ?: "dead")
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

        val component = ComponentName(app.packageName, WorkspaceUserService::class.java.name)
        var lastFailure = BindOutcome.Failed("BIND_TIMEOUT")

        for (attempt in 1..MAX_BIND_ATTEMPTS) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                lastBindDiag = "shizuku_not_ready"
                return BindOutcome.Failed("SHIZUKU_NOT_READY")
            }
            val startMs = SystemClock.elapsedRealtime()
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
                    val iface = runCatching { IWorkspaceService.Stub.asInterface(service) }.getOrNull()
                    if (iface == null) {
                        if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_NULL"))
                        return
                    }
                    val recipient = IBinder.DeathRecipient {
                        synchronized(refLock) {
                            if (boundBinder === service) {
                                clearCachedReferencesLocked()
                                lastBindDiag = "binder_died"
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
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DISCONNECTED"))
                }

                override fun onBindingDied(name: ComponentName?) {
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_DEAD"))
                }

                override fun onNullBinding(name: ComponentName?) {
                    synchronized(refLock) { if (connRef != null && boundConnection === connRef) clearCachedReferencesLocked() }
                    if (!deferred.isCompleted) deferred.complete(BindOutcome.Failed("BIND_NULL"))
                }
            }
            connRef = conn

            val bindError = withContext(Dispatchers.Main) {
                runCatching { ShizukuAccess.bind(args, conn) }.exceptionOrNull()
            }
            if (bindError != null) {
                attemptDone.set(true)
                lastBindDiag = "bind_error:${bindError.javaClass.simpleName}"
                DiagnosticLog.report(app, MODULE_ID, "shizuku.bind", bindError)
                return BindOutcome.Failed("BIND_ERROR", bindError.message.orEmpty())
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
                lastBindDiag = "connected(attempt=$attempt,ms=$elapsed)"
                return outcome
            }

            val failed = outcome as BindOutcome.Failed
            lastBindDiag = "${failed.reason}(attempt=$attempt,ms=$elapsed)"
            lastFailure = failed
            withContext(Dispatchers.Main) {
                runCatching { Shizuku.unbindUserService(args, conn, false) }
                if (failed.reason == "BIND_TIMEOUT" || failed.reason == "BIND_DEAD") {
                    runCatching { ShizukuAccess.unbind(args, conn) }
                }
            }
            if (attempt >= MAX_BIND_ATTEMPTS) return lastFailure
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
