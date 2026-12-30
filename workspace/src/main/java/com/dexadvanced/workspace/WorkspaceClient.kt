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
import org.json.JSONArray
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
    private const val SERVICE_VERSION = 8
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
                beforeTaskId = json.optInt("beforeTaskId", -1),
                deskId = json.optInt("deskId", -1),
                reusedExistingTask = json.optBoolean("reusedExistingTask", false),
                actualComponent = json.optString("actualComponent", ""),
                actualDisplayId = json.optInt("actualDisplayId", -1),
                requestedWindowingMode = if (targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) "freeform" else "fullscreen",
                actualWindowingMode = json.optString("actualWindowingMode", ""),
                requestedBounds = requestedBounds,
                actualBounds = actualBounds,
                classificationReason = json.optString("classificationReason", ""),
                detail = json.optString("detail", ""),
            )
        }.getOrElse {
            AppLaunchResult(
                app = app,
                outcome = AppLaunchOutcome.LAUNCH_FAILED,
                requestedBounds = requestedBounds,
                classificationReason = "malformed_service_reply",
                detail = "malformed_service_reply",
            )
        }
    }

    data class LaunchAppStageResult(
        val serviceReachable: Boolean,
        val notInstalled: Boolean = false,
        val started: Boolean = false,
        val reusedExistingTask: Boolean = false,
        val launchViaOptsOnly: Boolean = false,
        val beforeTaskId: Int = -1,
        val beforeRootTaskId: Int = -1,
        val targetDeskId: Int = -1,
        val preLaunchTaskIds: List<Int> = emptyList(),
        val detail: String = "",
    )

    data class ReconcileItemSpec(
        val app: WorkspaceAppEntry,
        val targetWindowingMode: Int,
        val requestedBounds: PixelRect?,
        val stage2: LaunchAppStageResult,
    )

    data class ReconcileGroupResult(
        val ok: Boolean,
        val targetDeskId: Int = -1,
        val deskSource: String = "none",
        val deskCountOnDisplay: Int = 0,
        val deskAmbiguous: Boolean = false,
        val focusedComponent: String = "",
        val windowReadStatus: String = "not_checked",
        val displayTransitionActive: Boolean? = null,
        val reconcilePasses: Int = 0,
        val reconcileAdjustedCount: Int = 0,
        val reconcileStopReason: String = "",
        val finalVerificationStatus: String = "",
        val abortedReason: String = "",
        val results: List<AppLaunchResult> = emptyList(),
    )

    suspend fun launchAppOnly(
        context: Context,
        app: WorkspaceAppEntry,
        targetDisplayId: Int,
        targetWindowingMode: Int,
        requestedBounds: PixelRect?,
    ): LaunchAppStageResult {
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
        val raw = callString(context) { it.launchAppOnly(req.toString()) }
            ?: return LaunchAppStageResult(serviceReachable = false, detail = "shizuku_service_unavailable")

        return runCatching {
            val json = JSONObject(raw)
            val preIds = mutableListOf<Int>()
            val arr = json.optJSONArray("preLaunchTaskIds")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optInt(i, -1)
                    if (id > 0) preIds.add(id)
                }
            }
            LaunchAppStageResult(
                serviceReachable = true,
                notInstalled = json.optBoolean("notInstalled", false),
                started = json.optBoolean("started", false),
                reusedExistingTask = json.optBoolean("reusedExistingTask", false),
                launchViaOptsOnly = json.optBoolean("launchViaOptsOnly", false),
                beforeTaskId = json.optInt("beforeTaskId", -1),
                beforeRootTaskId = json.optInt("beforeRootTaskId", -1),
                targetDeskId = json.optInt("targetDeskId", -1),
                preLaunchTaskIds = preIds,
                detail = json.optString("detail", ""),
            )
        }.getOrElse {
            LaunchAppStageResult(serviceReachable = false, detail = "malformed_launch_stage_reply")
        }
    }

    suspend fun reconcileWorkspaceApps(
        context: Context,
        targetDisplayId: Int,
        targetDeskId: Int,
        workArea: PixelRect,
        items: List<ReconcileItemSpec>,
    ): ReconcileGroupResult {
        val itemsArray = JSONArray()
        items.forEach { spec ->
            val obj = JSONObject()
                .put("packageName", spec.app.packageName)
                .put("className", spec.app.className)
                .put("targetWindowingMode", spec.targetWindowingMode)
                .put("applyBounds", spec.requestedBounds != null)
                .put("started", spec.stage2.started)
                .put("reusedExistingTask", spec.stage2.reusedExistingTask)
                .put("launchViaOptsOnly", spec.stage2.launchViaOptsOnly)
                .put("beforeTaskId", spec.stage2.beforeTaskId)
                .put("beforeRootTaskId", spec.stage2.beforeRootTaskId)
                .put("launchDetail", spec.stage2.detail)
                .put("preLaunchTaskIds", JSONArray().apply { spec.stage2.preLaunchTaskIds.forEach { put(it) } })
            spec.requestedBounds?.let { b ->
                obj.put("left", b.left)
                    .put("top", b.top)
                    .put("right", b.right)
                    .put("bottom", b.bottom)
            }
            itemsArray.put(obj)
        }

        val req = JSONObject()
            .put("targetDisplayId", targetDisplayId)
            .put("targetDeskId", targetDeskId)
            .put("workLeft", workArea.left)
            .put("workTop", workArea.top)
            .put("workRight", workArea.right)
            .put("workBottom", workArea.bottom)
            .put("items", itemsArray)

        val raw = callString(context) { it.reconcileWorkspaceApps(req.toString()) }
            ?: return ReconcileGroupResult(ok = false)

        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) return@runCatching ReconcileGroupResult(ok = false)
            val arr = json.optJSONArray("results") ?: JSONArray()
            val parsed = ArrayList<AppLaunchResult>(items.size)
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val idx = r.optInt("index", i)
                val spec = items.getOrNull(idx) ?: continue
                val outcomeName = r.optString("outcome", AppLaunchOutcome.LAUNCHED_UNVERIFIED.name)
                val outcome = AppLaunchOutcome.entries.firstOrNull { it.name == outcomeName }
                    ?: AppLaunchOutcome.LAUNCHED_UNVERIFIED
                val actualBounds = if (r.has("actualLeft") && r.has("actualRight")) {
                    PixelRect(
                        r.optInt("actualLeft", 0),
                        r.optInt("actualTop", 0),
                        r.optInt("actualRight", 0),
                        r.optInt("actualBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val windowFrame = if (r.has("windowFrameLeft") && r.has("windowFrameRight")) {
                    PixelRect(
                        r.optInt("windowFrameLeft", 0),
                        r.optInt("windowFrameTop", 0),
                        r.optInt("windowFrameRight", 0),
                        r.optInt("windowFrameBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val pass1BeforeBounds = if (r.has("pass1BeforeLeft") && r.has("pass1BeforeRight")) {
                    PixelRect(
                        r.optInt("pass1BeforeLeft", 0),
                        r.optInt("pass1BeforeTop", 0),
                        r.optInt("pass1BeforeRight", 0),
                        r.optInt("pass1BeforeBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val reqModeName = if (spec.targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) {
                    "freeform"
                } else {
                    "fullscreen"
                }
                parsed.add(
                    AppLaunchResult(
                        app = spec.app,
                        outcome = outcome,
                        taskId = r.optInt("taskId", -1),
                        beforeTaskId = r.optInt("beforeTaskId", spec.stage2.beforeTaskId),
                        beforeRootTaskId = r.optInt("beforeRootTaskId", spec.stage2.beforeRootTaskId),
                        actualRootTaskId = r.optInt("actualRootTaskId", -1),
                        rootTaskChanges = r.optInt("rootTaskChanges", 0),
                        rootTaskHistory = r.optString("rootTaskHistory", ""),
                        deskId = r.optInt("deskId", -1),
                        reusedExistingTask = r.optBoolean("reusedExistingTask", spec.stage2.reusedExistingTask),
                        actualComponent = r.optString("actualComponent", ""),
                        actualDisplayId = r.optInt("actualDisplayId", -1),
                        requestedWindowingMode = reqModeName,
                        actualWindowingMode = r.optString("actualWindowingMode", "unknown"),
                        requestedBounds = spec.requestedBounds,
                        actualBounds = actualBounds,
                        windowFrame = windowFrame,
                        windowFrameStatus = r.optString("windowFrameStatus", "unreadable"),
                        windowFocused = if (r.has("windowFocused")) r.optBoolean("windowFocused") else null,
                        windowTransitionActive = if (r.has("windowTransitionActive")) r.optBoolean("windowTransitionActive") else null,
                        activationMethod = r.optString("activationMethod", ""),
                        activationCount = r.optInt("activationCount", 0),
                        resizeMethod = r.optString("resizeMethod", ""),
                        resizeMethods = r.optString("resizeMethods", ""),
                        fallbackResult = r.optString("fallbackResult", ""),
                        stabilizeWaitMs = r.optLong("stabilizeWaitMs", 0L),
                        taskIdChanges = r.optInt("taskIdChanges", 0),
                        componentChanges = r.optInt("componentChanges", 0),
                        stabilityResetReasons = r.optString("stabilityResetReasons", ""),
                        postPlacementStable = r.optBoolean("postPlacementStable", false),
                        postPlacementResetReasons = r.optString("postPlacementResetReasons", ""),
                        boundsHistory = r.optString("boundsHistory", ""),
                        reconcileResult = r.optString("reconcileResult", ""),
                        finalVerificationStatus = r.optString("finalVerificationStatus", ""),
                        classificationReason = r.optString("classificationReason", ""),
                        detail = r.optString("detail", ""),
                        pass1TaskId = r.optInt("taskId", -1),
                        pass1RootTaskId = r.optInt("actualRootTaskId", -1),
                        pass1DisplayId = r.optInt("actualDisplayId", -1),
                        pass1BeforeBounds = pass1BeforeBounds,
                        pass1AfterBounds = actualBounds,
                    ),
                )
            }
            ReconcileGroupResult(
                ok = true,
                targetDeskId = json.optInt("targetDeskId", targetDeskId),
                deskSource = json.optString("deskSource", "none"),
                deskCountOnDisplay = json.optInt("deskCountOnDisplay", 0),
                deskAmbiguous = json.optBoolean("deskAmbiguous", false),
                focusedComponent = json.optString("focusedComponent", ""),
                windowReadStatus = json.optString("windowReadStatus", "not_checked"),
                displayTransitionActive = if (json.has("displayTransitionActive")) json.optBoolean("displayTransitionActive") else null,
                reconcilePasses = json.optInt("reconcilePasses", 0),
                reconcileAdjustedCount = json.optInt("reconcileAdjustedCount", 0),
                reconcileStopReason = json.optString("reconcileStopReason", ""),
                finalVerificationStatus = json.optString("finalVerificationStatus", ""),
                abortedReason = json.optString("abortedReason", ""),
                results = parsed,
            )
        }.getOrElse {
            ReconcileGroupResult(ok = false)
        }
    }

    data class WarmPassItemSpec(
        val app: WorkspaceAppEntry,
        val targetWindowingMode: Int,
        val requestedBounds: PixelRect?,
        val stage2: LaunchAppStageResult,
        val pass1Result: AppLaunchResult,
    )

    data class WarmPassGroupResult(
        val ok: Boolean,
        val targetDeskId: Int = -1,
        val deskSource: String = "none",
        val deskCountOnDisplay: Int = 0,
        val deskAmbiguous: Boolean = false,
        val focusedComponent: String = "",
        val windowReadStatus: String = "not_checked",
        val displayTransitionActive: Boolean? = null,
        val warmPassExecuted: Boolean = false,
        val warmPassActivatedTasks: Int = 0,
        val warmPassPlacedTasks: Int = 0,
        val warmPassFailedTasks: Int = 0,
        val warmPassSettleExtraMs: Long = 0L,
        val finalVerificationStatus: String = "",
        val abortedReason: String = "",
        val results: List<AppLaunchResult> = emptyList(),
    )

    /** DEV8 Pass 2: executes mandatory warm activation & forced bounds re-application via Shizuku. */
    suspend fun warmPlaceWorkspaceApps(
        context: Context,
        targetDisplayId: Int,
        targetDeskId: Int,
        workArea: PixelRect,
        items: List<WarmPassItemSpec>,
    ): WarmPassGroupResult {
        val itemsArray = JSONArray()
        items.forEach { spec ->
            val obj = JSONObject()
                .put("packageName", spec.app.packageName)
                .put("className", spec.app.className)
                .put("targetWindowingMode", spec.targetWindowingMode)
                .put("applyBounds", spec.requestedBounds != null)
                .put("started", spec.stage2.started)
                .put("reusedExistingTask", spec.stage2.reusedExistingTask)
                .put("beforeTaskId", spec.stage2.beforeTaskId)
                .put("beforeRootTaskId", spec.stage2.beforeRootTaskId)
                .put("pass1TaskId", spec.pass1Result.taskId)
                .put("pass1RootTaskId", spec.pass1Result.actualRootTaskId)
                .put("preLaunchTaskIds", JSONArray().apply { spec.stage2.preLaunchTaskIds.forEach { put(it) } })
            spec.requestedBounds?.let { b ->
                obj.put("left", b.left)
                    .put("top", b.top)
                    .put("right", b.right)
                    .put("bottom", b.bottom)
            }
            itemsArray.put(obj)
        }

        val req = JSONObject()
            .put("passMode", "warm_placement")
            .put("targetDisplayId", targetDisplayId)
            .put("targetDeskId", targetDeskId)
            .put("workLeft", workArea.left)
            .put("workTop", workArea.top)
            .put("workRight", workArea.right)
            .put("workBottom", workArea.bottom)
            .put("items", itemsArray)

        val raw = callString(context) { it.reconcileWorkspaceApps(req.toString()) }
            ?: return WarmPassGroupResult(ok = false)

        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) return@runCatching WarmPassGroupResult(ok = false)
            val arr = json.optJSONArray("results") ?: JSONArray()
            val parsed = ArrayList<AppLaunchResult>(items.size)
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val idx = r.optInt("index", i)
                val spec = items.getOrNull(idx) ?: continue
                val p1 = spec.pass1Result
                val outcomeName = r.optString("outcome", AppLaunchOutcome.LAUNCHED_UNVERIFIED.name)
                val outcome = AppLaunchOutcome.entries.firstOrNull { it.name == outcomeName }
                    ?: AppLaunchOutcome.LAUNCHED_UNVERIFIED
                val actualBounds = if (r.has("actualLeft") && r.has("actualRight")) {
                    PixelRect(
                        r.optInt("actualLeft", 0),
                        r.optInt("actualTop", 0),
                        r.optInt("actualRight", 0),
                        r.optInt("actualBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val p2Before = if (r.has("pass2BeforeLeft") && r.has("pass2BeforeRight")) {
                    PixelRect(
                        r.optInt("pass2BeforeLeft", 0),
                        r.optInt("pass2BeforeTop", 0),
                        r.optInt("pass2BeforeRight", 0),
                        r.optInt("pass2BeforeBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val windowFrame = if (r.has("windowFrameLeft") && r.has("windowFrameRight")) {
                    PixelRect(
                        r.optInt("windowFrameLeft", 0),
                        r.optInt("windowFrameTop", 0),
                        r.optInt("windowFrameRight", 0),
                        r.optInt("windowFrameBottom", 0),
                    ).takeIf { it.isValid }
                } else null
                val reqModeName = if (spec.targetWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM) {
                    "freeform"
                } else {
                    "fullscreen"
                }
                val combinedActMethod = listOf(p1.activationMethod, r.optString("activationMethod", ""))
                    .filter { it.isNotBlank() }.distinct().joinToString(",")
                val combinedResizeMethods = listOf(p1.resizeMethods, r.optString("resizeMethods", ""))
                    .flatMap { it.split(",") }.filter { it.isNotBlank() }.distinct().joinToString(",")
                val combinedNotes = listOf(p1.detail, r.optString("detail", ""))
                    .filter { it.isNotBlank() }.joinToString(" | ").take(260)

                parsed.add(
                    AppLaunchResult(
                        app = spec.app,
                        outcome = outcome,
                        taskId = r.optInt("taskId", -1),
                        beforeTaskId = p1.beforeTaskId,
                        beforeRootTaskId = p1.beforeRootTaskId,
                        actualRootTaskId = r.optInt("actualRootTaskId", -1),
                        rootTaskChanges = p1.rootTaskChanges + r.optInt("rootTaskChanges", 0),
                        rootTaskHistory = p1.rootTaskHistory,
                        deskId = r.optInt("deskId", -1),
                        reusedExistingTask = p1.reusedExistingTask,
                        actualComponent = r.optString("actualComponent", p1.actualComponent),
                        actualDisplayId = r.optInt("actualDisplayId", -1),
                        requestedWindowingMode = reqModeName,
                        actualWindowingMode = r.optString("actualWindowingMode", "unknown"),
                        requestedBounds = spec.requestedBounds,
                        actualBounds = actualBounds,
                        windowFrame = windowFrame,
                        windowFrameStatus = r.optString("windowFrameStatus", "unreadable"),
                        windowFocused = if (r.has("windowFocused")) r.optBoolean("windowFocused") else null,
                        windowTransitionActive = if (r.has("windowTransitionActive")) r.optBoolean("windowTransitionActive") else null,
                        activationMethod = combinedActMethod,
                        activationCount = p1.activationCount + r.optInt("activationCount", 0),
                        resizeMethod = r.optString("resizeMethod", p1.resizeMethod),
                        resizeMethods = combinedResizeMethods,
                        fallbackResult = r.optString("fallbackResult", p1.fallbackResult),
                        stabilizeWaitMs = p1.stabilizeWaitMs,
                        taskIdChanges = p1.taskIdChanges,
                        componentChanges = p1.componentChanges,
                        stabilityResetReasons = p1.stabilityResetReasons,
                        postPlacementStable = r.optBoolean("postPlacementStable", false),
                        postPlacementResetReasons = p1.postPlacementResetReasons,
                        boundsHistory = p1.boundsHistory,
                        reconcileResult = r.optString("reconcileResult", ""),
                        finalVerificationStatus = r.optString("finalVerificationStatus", ""),
                        classificationReason = r.optString("classificationReason", ""),
                        detail = combinedNotes,
                        pass1TaskId = p1.taskId,
                        pass1RootTaskId = p1.actualRootTaskId,
                        pass1DisplayId = p1.actualDisplayId,
                        pass1BeforeBounds = p1.pass1BeforeBounds,
                        pass1AfterBounds = p1.actualBounds,
                        pass2BeforeBounds = p2Before,
                        pass2AfterBounds = actualBounds,
                        warmPassActivated = r.optBoolean("warmPassActivated", false),
                        warmPassPlaced = r.optBoolean("warmPassPlaced", false),
                        warmPassResult = r.optString("warmPassResult", "unknown"),
                    ),
                )
            }
            WarmPassGroupResult(
                ok = true,
                targetDeskId = json.optInt("targetDeskId", targetDeskId),
                deskSource = json.optString("deskSource", "none"),
                deskCountOnDisplay = json.optInt("deskCountOnDisplay", 0),
                deskAmbiguous = json.optBoolean("deskAmbiguous", false),
                focusedComponent = json.optString("focusedComponent", ""),
                windowReadStatus = json.optString("windowReadStatus", "not_checked"),
                displayTransitionActive = if (json.has("displayTransitionActive")) json.optBoolean("displayTransitionActive") else null,
                warmPassExecuted = json.optBoolean("warmPassExecuted", false),
                warmPassActivatedTasks = json.optInt("warmPassActivatedTasks", 0),
                warmPassPlacedTasks = json.optInt("warmPassPlacedTasks", 0),
                warmPassFailedTasks = json.optInt("warmPassFailedTasks", 0),
                warmPassSettleExtraMs = json.optLong("warmPassSettleExtraMs", 0L),
                finalVerificationStatus = json.optString("finalVerificationStatus", ""),
                abortedReason = json.optString("abortedReason", ""),
                results = parsed,
            )
        }.getOrElse {
            WarmPassGroupResult(ok = false)
        }
    }

    /** DEV10: Minimizes all visible standard user windows on [targetDisplayId] (auto-launch only). */
    suspend fun minimizeVisibleTasks(context: Context, targetDisplayId: Int): MinimizeAllReport {
        val req = JSONObject()
            .put("passMode", "minimize_visible")
            .put("targetDisplayId", targetDisplayId)
        val raw = callString(context) { it.reconcileWorkspaceApps(req.toString()) }
            ?: return MinimizeAllReport(
                displayId = targetDisplayId,
                status = "ipc_failed",
                method = "none",
                detail = "shizuku_service_unavailable",
            )
        return runCatching {
            val json = JSONObject(raw)
            if (!json.optBoolean("ok", false)) {
                return@runCatching MinimizeAllReport(
                    displayId = targetDisplayId,
                    status = "service_rejected",
                    method = "none",
                    detail = json.optString("detail", ""),
                )
            }
            MinimizeAllReport(
                displayId = json.optInt("displayId", targetDisplayId),
                status = json.optString("status", "unknown"),
                visibleCount = json.optInt("visibleCount", 0),
                remainingVisibleCount = json.optInt("remainingVisibleCount", 0),
                minimizedCount = json.optInt("minimizedCount", 0),
                minDeskCount = json.optInt("minDeskCount", 0),
                hiddenCount = json.optInt("hiddenCount", 0),
                failedCount = json.optInt("failedCount", 0),
                missingCount = json.optInt("missingCount", 0),
                method = json.optString("method", "none"),
                availableApis = json.optString("availableApis", ""),
                wmShellCommands = json.optString("wmShellCommands", ""),
                failureReason = json.optString("failureReason", ""),
                durationMs = json.optLong("durationMs", 0L),
                detail = json.optString("detail", ""),
            )
        }.getOrElse {
            MinimizeAllReport(
                displayId = targetDisplayId,
                status = "malformed_reply",
                method = "none",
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
