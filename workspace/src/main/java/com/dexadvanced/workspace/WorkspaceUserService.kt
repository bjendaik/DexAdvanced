package com.dexadvanced.workspace

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.view.Display
import com.dexadvanced.shizuku.SamsungDexSession
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Shizuku shell UID 2000 UserService for Workspace Manager.
 *
 * Security & safety invariants:
 * - Verifies Process.myUid() == 2000 and caller UID matches owner app UID on every IPC.
 * - Never uses root, AccessibilityService, force-stop, or simulated mouse drag.
 * - Never closes apps outside the requested workspace profile or modifies system settings.
 * - Verifies every launch/placement independently against `dumpsys activity activities`.
 */
class WorkspaceUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : IWorkspaceService.Stub() {

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1

    private fun enforceCaller() {
        val myUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("WorkspaceUserService requires Shizuku shell UID 2000 (actual=$myUid)")
        }
        if (ownerUid > 0 && callerUid != ownerUid && callerUid != 2000) {
            throw SecurityException("Unauthorized caller UID $callerUid")
        }
    }

    private inline fun <T> withShellIdentity(block: () -> T): T {
        enforceCaller()
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun shellContext(): Context? {
        val base = context ?: return null
        return runCatching { base.createPackageContext("com.android.shell", 0) }.getOrDefault(base)
    }

    override fun probeCapabilities(targetDisplayId: Int): String = withShellIdentity {
        val out = JSONObject()
        val oneUi = readSemPlatformInt()
        val dexState = runCatching { SamsungDexSession.state().name }.getOrDefault("UNKNOWN")

        val dumpResult = runShell(5, "/system/bin/dumpsys", "activity", "activities")
        val dumpReadable = dumpResult.exitCode == 0 && dumpResult.output.isNotBlank()
        val parsedTasks = if (dumpReadable) WorkspaceTaskParser.parseActiveTasks(dumpResult.output) else emptyList()
        val deskResult = if (dumpReadable) {
            WorkspaceTaskParser.parseDesksDetailed(dumpResult.output, targetDisplayId)
        } else {
            WorkspaceTaskParser.DeskParseResult(emptyList(), "none", 0, false)
        }
        val parsedDesks = deskResult.desks
        val canReadBounds = dumpReadable && (
            parsedTasks.any { it.bounds != null } ||
                dumpResult.output.contains("mBounds=Rect(")
            )

        val winDump = runShell(4, "/system/bin/dumpsys", "window", "displays")
        val workAreas = if (winDump.exitCode == 0) {
            WorkspaceTaskParser.parseDisplayWorkAreas(winDump.output)
        } else emptyMap()

        val winSnapshot = readWindowSnapshot(winDump.output)
        val canReadWindowFrames = winSnapshot.readable && winSnapshot.windows.any { it.frame != null }
        val canReadFocusedWindow = winSnapshot.readable && winSnapshot.focusedByDisplay.isNotEmpty()

        val atm = getActivityTaskManager()
        val canResizeBinder = atm != null && findMethod(atm.javaClass, "resizeTask", 3) != null
        val canSetModeBinder = atm != null && (
            findMethod(atm.javaClass, "setTaskWindowingMode", 3) != null ||
                findMethod(atm.javaClass, "setTaskWindowingMode", 2) != null
            )
        val canLaunchOpts = runCatching {
            Class.forName("android.app.ActivityOptions")
                .getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
            true
        }.getOrDefault(false)

        val targetDesks = if (targetDisplayId >= 0) {
            parsedDesks.count { it.displayId == targetDisplayId }
        } else {
            parsedDesks.size
        }
        val deskIdsSummary = parsedDesks.take(6).joinToString(",") { "d${it.displayId}:#${it.deskId}" }

        out.put("ok", true)
        out.put("shellUid", Process.myUid())
        out.put("androidSdk", Build.VERSION.SDK_INT)
        out.put("oneUiPlatform", oneUi)
        out.put("dexSessionState", dexState)
        out.put("dumpsysActivitiesReadable", dumpReadable)
        out.put("canReadTaskBounds", canReadBounds)
        out.put("canMoveTaskToDesk", parsedDesks.isNotEmpty())
        out.put("canResizeTaskBinder", canResizeBinder)
        out.put("canSetWindowingModeBinder", canSetModeBinder)
        out.put("canStartActivityWithOptions", canLaunchOpts)
        out.put("windowInsetsReadable", workAreas.isNotEmpty())
        out.put("activeDeskCount", targetDesks)
        out.put("allDeskCount", parsedDesks.size)
        out.put("deskIdsSummary", deskIdsSummary)
        out.put("canReadWindowFrames", canReadWindowFrames)
        out.put("canReadFocusedWindow", canReadFocusedWindow)
        out.put(
            "detail",
            "tasks=${parsedTasks.size},desks=${parsedDesks.size}(${deskResult.source}),workAreas=${workAreas.size}," +
                "wins=${winSnapshot.windows.size}",
        )
        out.toString()
    }

    override fun listLaunchableApps(): String = withShellIdentity {
        val array = JSONArray()
        val ctx = shellContext()
        val pm = ctx?.packageManager
        val seen = HashSet<String>()
        val entries = mutableListOf<JSONObject>()

        if (pm != null) {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()))
                } else {
                    @Suppress("DEPRECATION")
                    pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                }
            }.getOrDefault(emptyList())

            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                if (!ai.enabled || !ai.exported) continue
                val pkg = ai.packageName ?: continue
                val cls = ai.name ?: continue
                if (pkg == "com.dexadvanced.app") continue
                val key = "$pkg/$cls"
                if (!seen.add(key)) continue
                val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: runCatching { ai.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                    ?: pkg
                val resizeable = readResizeableHint(ai)
                entries.add(
                    JSONObject()
                        .put("packageName", pkg)
                        .put("className", cls)
                        .put("label", label)
                        .put("resizeable", resizeable),
                )
            }
        }

        // Fallback via `cmd package query-activities` if shell PackageManager returned nothing.
        if (entries.isEmpty()) {
            val cmd = runShell(
                5,
                "/system/bin/cmd",
                "package",
                "query-activities",
                "--brief",
                "-a",
                Intent.ACTION_MAIN,
                "-c",
                Intent.CATEGORY_LAUNCHER,
            )
            if (cmd.exitCode == 0) {
                for (rawLine in cmd.output.lineSequence()) {
                    val line = rawLine.trim()
                    if (!line.contains("/") || line.startsWith("priority=") || line.contains(" ")) continue
                    val (pkg, cls) = WorkspaceTaskParser.splitComponent(line)
                    if (pkg.isEmpty() || cls.isEmpty() || pkg == "com.dexadvanced.app") continue
                    val key = "$pkg/$cls"
                    if (!seen.add(key)) continue
                    val label = if (pm != null) {
                        runCatching {
                            val ai = pm.getActivityInfo(ComponentName(pkg, cls), 0)
                            ai.loadLabel(pm)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                        }.getOrNull() ?: pkg
                    } else pkg
                    entries.add(
                        JSONObject()
                            .put("packageName", pkg)
                            .put("className", cls)
                            .put("label", label)
                            .put("resizeable", true),
                    )
                }
            }
        }

        entries.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.optString("label", "") })
        entries.forEach { array.put(it) }
        JSONObject().put("ok", true).put("apps", array).toString()
    }

    override fun loadAppIconPng(packageName: String?, className: String?, sizePx: Int): ByteArray? = withShellIdentity {
        if (packageName.isNullOrBlank()) return@withShellIdentity null
        val pm = shellContext()?.packageManager ?: return@withShellIdentity null
        val clampedSize = sizePx.coerceIn(32, 96)
        val drawable: Drawable = runCatching {
            if (!className.isNullOrBlank()) {
                pm.getActivityIcon(ComponentName(packageName, className))
            } else {
                pm.getApplicationIcon(packageName)
            }
        }.getOrElse {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
        } ?: return@withShellIdentity null

        val bitmap = drawableToBitmap(drawable, clampedSize)
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
        bitmap.recycle()
        if (ok) out.toByteArray() else null
    }

    override fun listDisplays(): String = withShellIdentity {
        val workAreas = runCatching {
            val winDump = runShell(4, "/system/bin/dumpsys", "window", "displays")
            if (winDump.exitCode == 0) WorkspaceTaskParser.parseDisplayWorkAreas(winDump.output) else emptyMap()
        }.getOrDefault(emptyMap())

        val array = JSONArray()
        val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
        val dmg = dmgClass.getMethod("getInstance").invoke(null)
        val ids = (dmgClass.getMethod("getDisplayIds").invoke(dmg) as? IntArray) ?: intArrayOf(Display.DEFAULT_DISPLAY)
        val getDisplayInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)

        val defaultInfo = runCatching { getDisplayInfo.invoke(dmg, Display.DEFAULT_DISPLAY) }.getOrNull()
        val defaultLayerStack = readIntField(defaultInfo, "layerStack", Display.DEFAULT_DISPLAY)

        for (id in ids) {
            val info = runCatching { getDisplayInfo.invoke(dmg, id) }.getOrNull() ?: continue
            val state = readIntField(info, "state", Display.STATE_OFF)
            val stateOn = state == Display.STATE_ON
            val type = readIntField(info, "type", 0)
            val name = readStringField(info, "name", "Display #$id")
            val uniqueId = readStringField(info, "uniqueId", "")
            val ownerPkg = readStringField(info, "ownerPackageName", "")
            val layerStack = readIntField(info, "layerStack", id)
            val width = readIntField(info, "logicalWidth", 0)
            val height = readIntField(info, "logicalHeight", 0)
            val dpi = readIntField(info, "logicalDensityDpi", 160)
            val rotation = readIntField(info, "rotation", 0)

            val classified = WorkspaceDisplayResolver.classifyDisplay(
                displayId = id,
                type = type,
                stateOn = stateOn,
                name = name,
                ownerPackageName = ownerPkg,
                layerStack = layerStack,
                defaultLayerStack = defaultLayerStack,
            ) ?: continue

            val parsedWork = workAreas[id]
            val fullW = if (width > 0) width else (parsedWork?.fullWidth ?: 1920)
            val fullH = if (height > 0) height else (parsedWork?.fullHeight ?: 1080)
            val workRect = parsedWork?.workArea ?: PixelRect.fromDisplaySize(fullW, fullH)
            val workSource = parsedWork?.source ?: "display_info_full"

            array.put(
                JSONObject()
                    .put("displayId", id)
                    .put("uniqueId", uniqueId)
                    .put("name", name)
                    .put("kind", classified.first.key)
                    .put("dexPriority", classified.second)
                    .put("widthPx", fullW)
                    .put("heightPx", fullH)
                    .put("dpi", dpi)
                    .put("rotation", rotation)
                    .put("stateOn", stateOn)
                    .put("workLeft", workRect.left)
                    .put("workTop", workRect.top)
                    .put("workRight", workRect.right)
                    .put("workBottom", workRect.bottom)
                    .put("workAreaSource", workSource),
            )
        }
        JSONObject().put("ok", true).put("displays", array).toString()
    }

    override fun listActiveTasks(displayId: Int): String = withShellIdentity {
        val dump = runShell(5, "/system/bin/dumpsys", "activity", "activities")
        if (dump.exitCode != 0 || dump.output.isBlank()) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("error", "dumpsys_activities_unavailable")
                .toString()
        }
        val pm = shellContext()?.packageManager
        val tasks = WorkspaceTaskParser.parseActiveTasks(dump.output)
            .filter { it.isStandardUserTask }
            .filter { displayId < 0 || it.displayId == displayId }

        val array = JSONArray()
        for (task in tasks) {
            val label = if (pm != null) {
                runCatching {
                    val ai = pm.getApplicationInfo(task.packageName, 0)
                    pm.getApplicationLabel(ai)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                }.getOrNull() ?: task.packageName
            } else task.packageName

            val launchClass = resolveMainLauncherClass(pm, task.packageName).ifEmpty { task.className }

            val item = JSONObject()
                .put("taskId", task.taskId)
                .put("displayId", task.displayId)
                .put("rootTaskId", task.rootTaskId)
                .put("packageName", task.packageName)
                .put("className", launchClass)
                .put("label", label)
                .put("windowingMode", task.windowingMode)
                .put("visible", task.visible)
                .put("resizeMode", task.resizeMode)
            task.bounds?.let { b ->
                item.put("left", b.left)
                    .put("top", b.top)
                    .put("right", b.right)
                    .put("bottom", b.bottom)
            }
            array.put(item)
        }
        JSONObject().put("ok", true).put("tasks", array).toString()
    }

    override fun launchAndPlaceApp(requestJson: String?): String = withShellIdentity {
        val req = runCatching { JSONObject(requestJson.orEmpty()) }.getOrNull()
            ?: return@withShellIdentity errorReply("INVALID_REQUEST", "Malformed request JSON")
        val pkg = req.optString("packageName", "").trim()
        val cls = req.optString("className", "").trim()
        val targetDisplayId = req.optInt("targetDisplayId", -1)
        val requestedMode = req.optInt("targetWindowingMode", WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM)
        val applyBounds = req.optBoolean("applyBounds", false)
        val requestedBounds = if (applyBounds && req.has("left") && req.has("right")) {
            PixelRect(
                req.optInt("left", 0),
                req.optInt("top", 0),
                req.optInt("right", 0),
                req.optInt("bottom", 0),
            ).takeIf { it.isValid }
        } else null

        if (pkg.isEmpty() || cls.isEmpty() || targetDisplayId < 0) {
            return@withShellIdentity errorReply("INVALID_PARAMS", "Missing package, class, or display")
        }

        // 1. Verify package/activity is still installed.
        val pm = shellContext()?.packageManager
        if (pm != null && !isComponentInstalled(pm, pkg, cls)) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("outcome", AppLaunchOutcome.NOT_INSTALLED.name)
                .put("detail", "component_not_installed")
                .toString()
        }

        val currentUser = currentUserId()
        val wantsFreeform = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
        val notes = mutableListOf<String>()

        // 2. Snapshot current leaf tasks & One UI Desks before launching.
        val beforeDump = runShell(5, "/system/bin/dumpsys", "activity", "activities").output
        val beforeTasks = WorkspaceTaskParser.parseActiveTasks(beforeDump)
        val beforeDesks = WorkspaceTaskParser.parseDesks(beforeDump)
        var targetDeskId = WorkspaceTaskParser.resolveDeskIdForDisplay(beforeDesks, targetDisplayId)
        val existingTask = WorkspaceTaskParser.findReusableTask(beforeTasks, pkg, targetDisplayId)

        var started = false
        var reused = false
        var trackedTaskId = -1

        // 3. Reuse existing leaf task when available, or launch cleanly on target display.
        if (existingTask != null) {
            reused = true
            trackedTaskId = existingTask.taskId
            notes.add("reused=#${existingTask.taskId}@d${existingTask.displayId}(${existingTask.windowingMode},min=${existingTask.isMinimizedDesk})")
            if (existingTask.displayId != targetDisplayId || existingTask.isMinimizedDesk) {
                val moved = moveExistingTaskToDisplay(existingTask, targetDisplayId, targetDeskId, notes)
                if (moved) {
                    started = true
                } else {
                    started = startWithBestMethod(
                        userId = currentUser,
                        displayId = targetDisplayId,
                        windowingMode = requestedMode,
                        bounds = if (wantsFreeform) requestedBounds else null,
                        pkg = pkg,
                        cls = cls,
                        reorder = true,
                        notes = notes,
                    )
                }
            } else {
                val brought = bringTaskToFront(existingTask.taskId, notes)
                if (!brought || !existingTask.visible) {
                    started = startWithBestMethod(
                        userId = currentUser,
                        displayId = targetDisplayId,
                        windowingMode = requestedMode,
                        bounds = if (wantsFreeform) requestedBounds else null,
                        pkg = pkg,
                        cls = cls,
                        reorder = true,
                        notes = notes,
                    ) || brought
                } else {
                    started = true
                }
            }
        } else {
            started = startWithBestMethod(
                userId = currentUser,
                displayId = targetDisplayId,
                windowingMode = requestedMode,
                bounds = if (wantsFreeform) requestedBounds else null,
                pkg = pkg,
                cls = cls,
                reorder = false,
                notes = notes,
            )
        }

        // 4. Wait (bounded, state-driven) for the leaf task to become visible on targetDisplayId.
        var activeTask = awaitStableTask(
            pkg = pkg,
            preferredTaskId = trackedTaskId,
            targetDisplayId = targetDisplayId,
            maxWaitMs = 1_800L,
        )
        if (activeTask != null) {
            trackedTaskId = activeTask.taskId
            if (activeTask.displayId != targetDisplayId || activeTask.isMinimizedDesk) {
                val refreshDump = runShell(4, "/system/bin/dumpsys", "activity", "activities").output
                if (targetDeskId <= 0) {
                    targetDeskId = WorkspaceTaskParser.resolveDeskIdForDisplay(
                        WorkspaceTaskParser.parseDesks(refreshDump),
                        targetDisplayId,
                    )
                }
                if (moveExistingTaskToDisplay(activeTask, targetDisplayId, targetDeskId, notes)) {
                    activeTask = awaitStableTask(
                        pkg = pkg,
                        preferredTaskId = trackedTaskId,
                        targetDisplayId = targetDisplayId,
                        maxWaitMs = 800L,
                    ) ?: activeTask
                }
            }
        }

        // 5 & 6. Verify/transition windowing mode BEFORE resizing; never assume binder call succeeded.
        if (activeTask != null && activeTask.displayId == targetDisplayId && activeTask.isLeafStandardTask) {
            val expectedModeName = if (wantsFreeform) "freeform" else "fullscreen"
            if (!activeTask.windowingMode.equals(expectedModeName, ignoreCase = true)) {
                activeTask = ensureWindowingModeVerified(
                    task = activeTask,
                    targetDisplayId = targetDisplayId,
                    targetDeskId = targetDeskId,
                    requestedMode = requestedMode,
                    expectedModeName = expectedModeName,
                    notes = notes,
                )
            }

            // 7-11. Apply & independently verify bounds via bounded multi-strategy fallback engine.
            if (wantsFreeform && requestedBounds != null) {
                activeTask = applyAndVerifyTaskBounds(
                    initialTask = activeTask,
                    pkg = pkg,
                    targetDisplayId = targetDisplayId,
                    requestedBounds = requestedBounds,
                    notes = notes,
                )
            }
        }

        // Final authoritative read from `dumpsys activity activities`.
        val finalDump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
        val dumpsysReadable = finalDump.exitCode == 0 && finalDump.output.isNotBlank()
        val finalTasks = if (dumpsysReadable) WorkspaceTaskParser.parseActiveTasks(finalDump.output) else emptyList()
        val verifiedTask = WorkspaceTaskParser.selectBestTask(
            tasks = finalTasks,
            packageName = pkg,
            className = cls,
            preferredDisplayId = targetDisplayId,
            preferredTaskId = trackedTaskId,
        ) ?: activeTask

        val classification = WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
            started = started,
            targetDisplayId = targetDisplayId,
            requestedWindowingMode = requestedMode,
            requestedBounds = requestedBounds,
            verifiedTask = verifiedTask,
            dumpsysReadable = dumpsysReadable,
            resizeAttempted = wantsFreeform && requestedBounds != null,
        )
        val outcome = classification.outcome

        JSONObject().apply {
            put("ok", outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED || outcome.isPartialSuccess)
            put("outcome", outcome.name)
            put("classificationReason", classification.reason)
            put("taskId", verifiedTask?.taskId ?: -1)
            put("beforeTaskId", existingTask?.taskId ?: -1)
            put("deskId", verifiedTask?.rootTaskId ?: targetDeskId)
            put("reusedExistingTask", reused)
            put("actualComponent", verifiedTask?.component.orEmpty())
            put("actualDisplayId", verifiedTask?.displayId ?: -1)
            put("actualWindowingMode", verifiedTask?.windowingMode ?: "unknown")
            verifiedTask?.bounds?.let { b ->
                put("actualLeft", b.left)
                put("actualTop", b.top)
                put("actualRight", b.right)
                put("actualBottom", b.bottom)
            }
            put("detail", notes.joinToString(";").take(400))
        }.toString()
    }

    /**
     * Stage 2: Launch or reuse a single profile app without prematurely concluding placement.
     * Returns pre-launch task IDs so Stages 3-6 can detect newly created or replaced tasks accurately.
     */
    override fun launchAppOnly(requestJson: String?): String = withShellIdentity {
        val req = runCatching { JSONObject(requestJson.orEmpty()) }.getOrNull()
            ?: return@withShellIdentity errorReply("INVALID_REQUEST", "Malformed request JSON")
        val pkg = req.optString("packageName", "").trim()
        val cls = req.optString("className", "").trim()
        val targetDisplayId = req.optInt("targetDisplayId", -1)
        val requestedMode = req.optInt("targetWindowingMode", WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM)
        val applyBounds = req.optBoolean("applyBounds", false)
        val requestedBounds = if (applyBounds && req.has("left") && req.has("right")) {
            PixelRect(
                req.optInt("left", 0),
                req.optInt("top", 0),
                req.optInt("right", 0),
                req.optInt("bottom", 0),
            ).takeIf { it.isValid }
        } else null

        if (pkg.isEmpty() || cls.isEmpty() || targetDisplayId < 0) {
            return@withShellIdentity errorReply("INVALID_PARAMS", "Missing package, class, or display")
        }

        val pm = shellContext()?.packageManager
        if (pm != null && !isComponentInstalled(pm, pkg, cls)) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("notInstalled", true)
                .put("started", false)
                .put("detail", "component_not_installed")
                .toString()
        }

        val currentUser = currentUserId()
        val wantsFreeform = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
        val notes = mutableListOf<String>()

        val beforeDump = runShell(5, "/system/bin/dumpsys", "activity", "activities")
        val beforeTasks = if (beforeDump.exitCode == 0) WorkspaceTaskParser.parseActiveTasks(beforeDump.output) else emptyList()
        val beforeDesks = if (beforeDump.exitCode == 0) WorkspaceTaskParser.parseDesks(beforeDump.output) else emptyList()
        val targetDeskId = WorkspaceTaskParser.resolveDeskIdForDisplay(beforeDesks, targetDisplayId)
        val preLaunchTaskIds = beforeTasks
            .filter { it.isLeafStandardTask && it.matchesApp(pkg) }
            .map { it.taskId }
        val existingTask = WorkspaceTaskParser.selectBestTask(
            tasks = beforeTasks,
            packageName = pkg,
            className = cls,
            preferredDisplayId = targetDisplayId,
        )

        var started = false
        var reused = false
        var launchViaOptsOnly = false
        val beforeTaskId = existingTask?.taskId ?: -1
        val beforeRootTaskId = existingTask?.rootTaskId ?: -1

        if (existingTask != null) {
            reused = true
            notes.add("reused=#${existingTask.taskId}@d${existingTask.displayId}(${existingTask.windowingMode},r=${existingTask.rootTaskId},min=${existingTask.isMinimizedDesk})")
            if (existingTask.displayId != targetDisplayId || existingTask.isMinimizedDesk) {
                val moved = moveExistingTaskToDisplay(existingTask, targetDisplayId, targetDeskId, notes)
                if (moved) {
                    started = true
                } else {
                    val (ok, optsOnly) = startWithMethodInfo(
                        userId = currentUser,
                        displayId = targetDisplayId,
                        windowingMode = requestedMode,
                        bounds = if (wantsFreeform) requestedBounds else null,
                        pkg = pkg,
                        cls = cls,
                        reorder = true,
                        notes = notes,
                    )
                    started = ok
                    launchViaOptsOnly = optsOnly
                }
            } else {
                val brought = activateTask(existingTask.taskId, notes, allowWctReorder = false) != null
                if (!brought || !existingTask.visible) {
                    val (ok, optsOnly) = startWithMethodInfo(
                        userId = currentUser,
                        displayId = targetDisplayId,
                        windowingMode = requestedMode,
                        bounds = if (wantsFreeform) requestedBounds else null,
                        pkg = pkg,
                        cls = cls,
                        reorder = true,
                        notes = notes,
                    )
                    started = ok || brought
                    launchViaOptsOnly = optsOnly && !brought
                } else {
                    started = true
                }
            }
        } else {
            val (ok, optsOnly) = startWithMethodInfo(
                userId = currentUser,
                displayId = targetDisplayId,
                windowingMode = requestedMode,
                bounds = if (wantsFreeform) requestedBounds else null,
                pkg = pkg,
                cls = cls,
                reorder = false,
                notes = notes,
            )
            started = ok
            launchViaOptsOnly = optsOnly
        }

        JSONObject().apply {
            put("ok", true)
            put("notInstalled", false)
            put("started", started)
            put("reusedExistingTask", reused)
            put("launchViaOptsOnly", launchViaOptsOnly)
            put("beforeTaskId", beforeTaskId)
            put("beforeRootTaskId", beforeRootTaskId)
            put("targetDeskId", targetDeskId)
            put("preLaunchTaskIds", JSONArray().apply { preLaunchTaskIds.forEach { put(it) } })
            put("detail", notes.joinToString(";").take(260))
        }.toString()
    }

    private class ReconcileTrackState(
        val index: Int,
        val pkg: String,
        val cls: String,
        val requestedMode: Int,
        val requestedBounds: PixelRect?,
        var started: Boolean,
        val reused: Boolean,
        val launchViaOptsOnly: Boolean,
        val beforeTaskId: Int,
        val beforeRootTaskId: Int,
        val preLaunchTaskIds: Set<Int>,
        val notes: MutableList<String>,
        val stability: WorkspaceStabilityTracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2),
        val postPlacementStability: WorkspaceStabilityTracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2),
        var currentTask: WorkspaceTaskParser.ParsedTask? = null,
        var trackedTaskId: Int = beforeTaskId,
        var lastRootTaskId: Int = beforeRootTaskId,
        var rootTaskChanges: Int = 0,
        val rootTaskHistory: MutableList<Int> = mutableListOf(),
        var rootTaskChangedSincePlacement: Boolean = false,
        var modeJustChanged: Boolean = false,
        var amFallbackSent: Boolean = false,
        var activationCount: Int = 0,
        val activationMethodsUsed: LinkedHashSet<String> = LinkedHashSet(),
        var resizeAttempted: Boolean = false,
        var resizeMethod: String = "none",
        val resizeMethodsUsed: LinkedHashSet<String> = LinkedHashSet(),
        val boundsHistory: MutableList<String> = mutableListOf(),
        var fallbackResult: String = "not_needed",
        var reconcileStatus: String = "pending",
        var adjustmentCount: Int = 0,
        var everMatchedBounds: Boolean = false,
        var pass1BeforeBounds: PixelRect? = null,
        var lastBoundsAfterAdjust: PixelRect? = null,
        var repeatedUnchangedResizeBounds: Boolean = false,
        var lastWindowFrame: PixelRect? = null,
        var lastWindowFrameStatus: String = "unreadable",
        var lastWindowFocused: Boolean? = null,
        var lastWindowTransitionActive: Boolean? = null,
        var placementActionPerformed: Boolean = false,
    ) {
        fun recordRootTask(rootTaskId: Int, notesTag: String? = null) {
            if (rootTaskId <= 0) return
            if (rootTaskHistory.isEmpty() || rootTaskHistory.last() != rootTaskId) {
                if (rootTaskHistory.size < 6) rootTaskHistory.add(rootTaskId)
            }
            if (lastRootTaskId > 0 && lastRootTaskId != rootTaskId) {
                rootTaskChanges++
                rootTaskChangedSincePlacement = true
                if (notesTag != null) {
                    notes.add("root_chg_$notesTag($lastRootTaskId->$rootTaskId)")
                }
            }
            lastRootTaskId = rootTaskId
        }
    }

    /**
     * Stages 3-6 (DEV7/DEV8):
     * - Adaptive initial stabilization (fast exit for healthy apps; tracks rootTask/desk/mode/bounds).
     * - Selective system task activation (`moveTaskToFront` / optional `WCT.reorder`) only for tasks
     *   whose transition is incomplete (never simulated click/touch; never steals focus needlessly).
     * - Placement-only pass that resets post-placement stability after every edit or activation.
     * - Group reconciliation with fresh `dumpsys activity activities` + once-per-pass read-only
     *   `dumpsys window windows` correlation.
     * - When `passMode == "warm_placement"`, executes DEV8 Pass 2 (Mandatory Warm Placement) with its
     *   own independent budget: activates existing tasks and unconditionally re-applies bounds.
     */
    override fun reconcileWorkspaceApps(requestJson: String?): String = withShellIdentity {
        val req = runCatching { JSONObject(requestJson.orEmpty()) }.getOrNull()
            ?: return@withShellIdentity errorReply("INVALID_REQUEST", "Malformed reconcile request JSON")
        when (req.optString("passMode", "")) {
            "warm_placement" -> return@withShellIdentity runWarmPlacementPass(req)
            "minimize_visible" -> return@withShellIdentity runMinimizeVisibleTasks(req)
        }
        val targetDisplayId = req.optInt("targetDisplayId", -1)
        val itemsArr = req.optJSONArray("items")
        if (targetDisplayId < 0 || itemsArr == null) {
            return@withShellIdentity errorReply("INVALID_PARAMS", "Missing displayId or items")
        }

        val workArea = if (req.has("workLeft") && req.has("workRight")) {
            PixelRect(
                req.optInt("workLeft", 0),
                req.optInt("workTop", 0),
                req.optInt("workRight", 0),
                req.optInt("workBottom", 0),
            ).takeIf { it.isValid }
        } else null

        val currentUser = currentUserId()
        val states = buildList(itemsArr.length()) {
            for (i in 0 until itemsArr.length()) {
                val it = itemsArr.optJSONObject(i) ?: continue
                val pkg = it.optString("packageName", "").trim()
                val cls = it.optString("className", "").trim()
                val reqMode = it.optInt("targetWindowingMode", WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM)
                val reqBounds = if (it.optBoolean("applyBounds", false) && it.has("left") && it.has("right")) {
                    PixelRect(
                        it.optInt("left", 0),
                        it.optInt("top", 0),
                        it.optInt("right", 0),
                        it.optInt("bottom", 0),
                    ).takeIf { r -> r.isValid }
                } else null
                val preIds = HashSet<Int>()
                val preArr = it.optJSONArray("preLaunchTaskIds")
                if (preArr != null) {
                    for (j in 0 until preArr.length()) {
                        val id = preArr.optInt(j, -1)
                        if (id > 0) preIds.add(id)
                    }
                }
                val notes = mutableListOf<String>()
                val initDetail = it.optString("launchDetail", "").trim()
                if (initDetail.isNotEmpty()) notes.add(initDetail)
                val beforeRoot = it.optInt("beforeRootTaskId", -1)
                add(
                    ReconcileTrackState(
                        index = i,
                        pkg = pkg,
                        cls = cls,
                        requestedMode = reqMode,
                        requestedBounds = reqBounds,
                        started = it.optBoolean("started", false),
                        reused = it.optBoolean("reusedExistingTask", false),
                        launchViaOptsOnly = it.optBoolean("launchViaOptsOnly", false),
                        beforeTaskId = it.optInt("beforeTaskId", -1),
                        beforeRootTaskId = beforeRoot,
                        preLaunchTaskIds = preIds,
                        notes = notes,
                    ).also { st ->
                        if (beforeRoot > 0) st.rootTaskHistory.add(beforeRoot)
                    },
                )
            }
        }

        val overallStartNs = System.nanoTime()
        val overallDeadlineNs = overallStartNs + WorkspaceReconcilePolicy.TOTAL_RECONCILE_BUDGET_MS * 1_000_000L
        fun elapsedTotalMs(): Long = (System.nanoTime() - overallStartNs) / 1_000_000L
        fun remainingBudgetMs(): Long = ((overallDeadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)

        var targetDeskId = req.optInt("targetDeskId", -1)
        var deskSource = if (targetDeskId > 0) "stage2" else "none"
        var deskCountOnDisplay = if (targetDeskId > 0) 1 else 0
        var deskAmbiguous = false
        var abortedReason = ""
        var latestWindowSnapshot = WorkspaceTaskParser.ParsedWindowSnapshot(readable = false)
        var windowReadStatus = "not_checked"

        fun updateDesks(dumpOutput: String) {
            val res = WorkspaceTaskParser.parseDesksDetailed(dumpOutput, targetDisplayId)
            if (res.source != "none") deskSource = res.source
            deskCountOnDisplay = res.displayDeskCount
            deskAmbiguous = res.ambiguous
            val resolved = WorkspaceTaskParser.resolveDeskIdForDisplay(res.desks, targetDisplayId)
            if (resolved > 0) targetDeskId = resolved
        }

        fun updateWindowStateForState(
            s: ReconcileTrackState,
            task: WorkspaceTaskParser.ParsedTask?,
            snapshot: WorkspaceTaskParser.ParsedWindowSnapshot,
        ): Pair<WorkspaceTaskParser.WindowFrameEvaluation, Boolean> {
            val dispTrans = snapshot.transitionActiveByDisplay[targetDisplayId] == true
            if (task == null) {
                s.lastWindowFrame = null
                s.lastWindowFrameStatus = if (snapshot.readable) "not_found" else "unreadable"
                s.lastWindowFocused = null
                s.lastWindowTransitionActive = if (snapshot.readable) dispTrans else null
                return WorkspaceTaskParser.WindowFrameEvaluation(s.lastWindowFrameStatus) to dispTrans
            }
            val winState = WorkspaceTaskParser.findWindowForTask(snapshot, task, targetDisplayId)
            val eval = WorkspaceTaskParser.evaluateWindowFrameSync(
                taskBounds = task.bounds,
                windowState = winState,
                taskDisplayId = task.displayId,
                snapshotReadable = snapshot.readable,
            )
            s.lastWindowFrame = winState?.frame
            s.lastWindowFrameStatus = eval.status
            s.lastWindowFocused = winState?.focused
            s.lastWindowTransitionActive = if (snapshot.readable) {
                dispTrans || eval.status == "transitioning"
            } else {
                null
            }
            return eval to (dispTrans || eval.status == "transitioning")
        }

        fun activateStateTask(
            s: ReconcileTrackState,
            taskId: Int,
            reason: String,
            allowWctReorder: Boolean = true,
        ): Boolean {
            if (taskId <= 0 || s.activationCount >= WorkspaceReconcilePolicy.MAX_ACTIVATIONS_PER_APP) return false
            val method = activateTask(taskId, s.notes, allowWctReorder = allowWctReorder) ?: return false
            s.activationCount++
            s.activationMethodsUsed.add(method)
            s.placementActionPerformed = true
            s.postPlacementStability.resetForAction("activate:$reason")
            s.notes.add("act_$reason=$method")
            return true
        }

        /**
         * Finds a rootTaskId shared by >=2 sibling freeform tasks on targetDisplayId where
         * rootTaskId != taskId. Used ONLY as a heuristic hint to spot a standalone task that
         * hasn't completed container adoption — NEVER treated as or reported as the Desk ID.
         */
        fun detectSiblingSharedContainer(): Int {
            val counts = HashMap<Int, Int>()
            for (s in states) {
                val t = s.currentTask ?: continue
                if (t.displayId == targetDisplayId && !t.isMinimizedDesk &&
                    t.windowingMode.equals("freeform", ignoreCase = true) &&
                    t.rootTaskId > 0 && t.rootTaskId != t.taskId
                ) {
                    counts[t.rootTaskId] = (counts[t.rootTaskId] ?: 0) + 1
                }
            }
            return counts.entries.firstOrNull { it.value >= 2 }?.key ?: -1
        }

        // --- Stage 3: Adaptive initial stabilization (fast exit for healthy apps; tracks rootTask/desk changes) ---
        while (remainingBudgetMs() > 1_200L) {
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
                break
            }
            val elapsedMs = elapsedTotalMs()
            val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
            val dumpReadable = dump.exitCode == 0 && dump.output.isNotBlank()
            val tasks = if (dumpReadable) WorkspaceTaskParser.parseActiveTasks(dump.output) else emptyList()
            if (dumpReadable) updateDesks(dump.output)

            var allTrackedStabilized = true
            var anyMissingOrTransitioning = false
            var anyStillUnseen = false

            for (s in states) {
                if (!s.started && s.beforeTaskId <= 0) continue

                val found = if (dumpReadable) {
                    WorkspaceTaskParser.selectBestTask(
                        tasks = tasks,
                        packageName = s.pkg,
                        className = s.cls,
                        preferredDisplayId = targetDisplayId,
                        preferredTaskId = s.trackedTaskId,
                        preLaunchTaskIds = s.preLaunchTaskIds,
                        targetDeskId = targetDeskId,
                    )
                } else null

                // One bounded `am start` fallback if ActivityOptions silently produced no task after 900ms.
                if (dumpReadable && found == null && s.started && !s.reused &&
                    s.launchViaOptsOnly && !s.amFallbackSent && elapsedMs >= 900L
                ) {
                    s.amFallbackSent = true
                    s.notes.add("opts_silent_retry_am")
                    startViaAm(
                        userId = currentUser,
                        displayId = targetDisplayId,
                        windowingMode = s.requestedMode,
                        pkg = s.pkg,
                        cls = s.cls,
                        reorder = false,
                        notes = s.notes,
                    )
                }

                val obs = s.stability.observe(
                    task = found,
                    targetDisplayId = targetDisplayId,
                    dumpReadable = dumpReadable,
                    elapsedMs = elapsedMs,
                    targetDeskId = targetDeskId,
                )
                s.currentTask = s.stability.lastTask
                if (found != null) {
                    s.trackedTaskId = found.taskId
                    s.recordRootTask(found.rootTaskId, "s3")
                } else if (dumpReadable) {
                    s.trackedTaskId = -1
                }

                if (!obs.stabilized) {
                    allTrackedStabilized = false
                    if (found == null) {
                        anyStillUnseen = true
                        anyMissingOrTransitioning = true
                    } else if (obs.stableStreak <= 1 || obs.resetReason != null) {
                        anyMissingOrTransitioning = true
                    }
                }
            }

            val keepWaiting = WorkspaceReconcilePolicy.shouldContinueStabilizing(
                elapsedMs = elapsedTotalMs(),
                allTrackedStabilized = allTrackedStabilized,
                anyMissingOrTransitioning = anyMissingOrTransitioning,
                anyAppStillUnseen = anyStillUnseen,
            )
            if (!keepWaiting) break
            sleepQuietly(140L)
        }

        val stabilizeFinishMs = elapsedTotalMs()
        for (s in states) {
            if (s.started || s.beforeTaskId > 0) {
                s.stability.markWaitCompletedIfUnstabilized(stabilizeFinishMs)
            }
        }

        // --- Stage 3b + Stage 4: Selective transition activation & placement-only pass ---
        if (abortedReason.isEmpty()) {
            val sharedContainerHint = detectSiblingSharedContainer()
            for (s in states) {
                if (!isDisplayActive(targetDisplayId)) {
                    abortedReason = "aborted_display_disconnected"
                    break
                }
                if (remainingBudgetMs() < 600L) break
                val task = s.currentTask ?: continue
                if (s.pass1BeforeBounds == null) s.pass1BeforeBounds = task.bounds
                val beforeMode = task.windowingMode
                val beforeRoot = task.rootTaskId
                applyPlacementForState(s, task, targetDisplayId, targetDeskId, isReconcilePass = false)
                val afterTask = s.currentTask ?: task
                val modeChangedNow = !beforeMode.equals(afterTask.windowingMode, ignoreCase = true)
                val rootChangedNow = beforeRoot > 0 && afterTask.rootTaskId > 0 && beforeRoot != afterTask.rootTaskId
                if (modeChangedNow) s.modeJustChanged = true
                if (rootChangedNow) s.recordRootTask(afterTask.rootTaskId, "s4")

                val needsPostPlacementActivate = WorkspaceReconcilePolicy.shouldActivateForTransitionSync(
                    task = afterTask,
                    requestedMode = s.requestedMode,
                    targetDeskId = targetDeskId,
                    modeJustChanged = modeChangedNow || s.modeJustChanged,
                    rootTaskChanged = rootChangedNow || s.rootTaskChangedSincePlacement,
                    frameStatus = s.lastWindowFrameStatus,
                    windowFocused = s.lastWindowFocused,
                    siblingSharedRootTaskId = sharedContainerHint,
                )
                if (needsPostPlacementActivate && s.placementActionPerformed && remainingBudgetMs() >= 900L) {
                    activateStateTask(s, afterTask.taskId, reason = "s4_sync", allowWctReorder = true)
                    s.modeJustChanged = false
                    s.rootTaskChangedSincePlacement = false
                }
            }
        }

        // --- Stage 5: Post-placement group verification & bounded reconciliation ---
        var reconcilePasses = 0
        var reconcileAdjustedCount = 0
        var reconcileStopReason = if (abortedReason.isNotEmpty()) abortedReason else "pending"

        if (abortedReason.isEmpty() && remainingBudgetMs() >= 450L) {
            sleepQuietly(280L)
            for (pass in 1..WorkspaceReconcilePolicy.MAX_RECONCILE_PASSES) {
                if (!isDisplayActive(targetDisplayId)) {
                    abortedReason = "aborted_display_disconnected"
                    reconcileStopReason = abortedReason
                    break
                }
                reconcilePasses = pass
                val passDump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
                if (passDump.exitCode != 0 || passDump.output.isBlank()) {
                    for (s in states) {
                        s.reconcileStatus = "pass${pass}_dumpsys_unreadable"
                        s.postPlacementStability.observe(null, targetDisplayId, dumpReadable = false, elapsedMs = elapsedTotalMs())
                    }
                    if (pass < WorkspaceReconcilePolicy.MAX_RECONCILE_PASSES && remainingBudgetMs() >= 500L) {
                        sleepQuietly(200L)
                        continue
                    }
                    reconcileStopReason = "dumpsys_unreadable"
                    break
                }
                val passTasks = WorkspaceTaskParser.parseActiveTasks(passDump.output)
                updateDesks(passDump.output)

                // Single read-only WindowManager snapshot per pass shared across all apps in the profile.
                latestWindowSnapshot = readWindowSnapshot(null)
                windowReadStatus = if (latestWindowSnapshot.readable) "ok" else "unreadable"

                val sharedContainerHint = detectSiblingSharedContainer()
                var adjustedInPass = 0
                val passStates = ArrayList<WorkspaceReconcilePolicy.AppPassState>(states.size)

                for (s in states) {
                    val latest = WorkspaceTaskParser.selectBestTask(
                        tasks = passTasks,
                        packageName = s.pkg,
                        className = s.cls,
                        preferredDisplayId = targetDisplayId,
                        preferredTaskId = s.trackedTaskId,
                        preLaunchTaskIds = s.preLaunchTaskIds,
                        targetDeskId = targetDeskId,
                    )
                    if (latest == null) {
                        s.currentTask = null
                        s.trackedTaskId = -1
                        s.postPlacementStability.observe(null, targetDisplayId, dumpReadable = true, elapsedMs = elapsedTotalMs())
                        if (s.started) {
                            s.reconcileStatus = "pass${pass}_waiting_late_task"
                            passStates.add(WorkspaceReconcilePolicy.AppPassState.WAITING_LATE_TASK)
                        } else {
                            s.reconcileStatus = "not_started"
                            passStates.add(WorkspaceReconcilePolicy.AppPassState.TERMINAL_UNRESOLVED)
                        }
                        continue
                    }

                    val prev = s.currentTask
                    val rootChangedNow = prev != null && prev.rootTaskId > 0 && latest.rootTaskId > 0 &&
                        prev.rootTaskId != latest.rootTaskId
                    if (prev != null && prev.taskId != latest.taskId) {
                        s.notes.add("task_changed_p$pass(#${prev.taskId}->#${latest.taskId})")
                    }
                    s.recordRootTask(latest.rootTaskId, "p$pass")
                    val (frameEval, winTransitioning) = updateWindowStateForState(s, latest, latestWindowSnapshot)

                    // Feed post-placement stability tracker — NEVER ignore its return value!
                    val postObs = s.postPlacementStability.observe(
                        task = latest,
                        targetDisplayId = targetDisplayId,
                        dumpReadable = true,
                        elapsedMs = elapsedTotalMs(),
                        targetDeskId = targetDeskId,
                        windowFrame = s.lastWindowFrame,
                        windowFrameStatus = frameEval.status,
                        transitionActive = winTransitioning,
                    )
                    s.currentTask = latest
                    s.trackedTaskId = latest.taskId

                    val compliant = WorkspaceReconcilePolicy.isTaskCompliant(
                        task = latest,
                        targetDisplayId = targetDisplayId,
                        targetDeskId = targetDeskId,
                        requestedMode = s.requestedMode,
                        requestedBounds = s.requestedBounds,
                    )
                    val frameBlocked = frameEval.status == "frame_offset_mismatch" || frameEval.status == "transitioning"

                    if (compliant && !frameBlocked && !winTransitioning && !rootChangedNow) {
                        s.everMatchedBounds = true
                        if (postObs.stabilized) {
                            s.reconcileStatus = if (s.adjustmentCount > 0 || s.activationCount > 0) {
                                "verified_after_reconcile_p$pass"
                            } else {
                                "verified_ok_p$pass"
                            }
                            passStates.add(WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK)
                        } else {
                            // Require a fresh consecutive matching post-placement snapshot before stopping!
                            s.reconcileStatus = "await_post_stable_p$pass"
                            passStates.add(WorkspaceReconcilePolicy.AppPassState.WAITING_STABILIZATION)
                        }
                        continue
                    }

                    // Case A: Task bounds & mode match, but WindowManager frame is offset or transitioning!
                    // Trigger one bounded legitimate system activation before attempting another resize.
                    if (compliant && frameBlocked && !rootChangedNow) {
                        if (s.activationCount < WorkspaceReconcilePolicy.MAX_ACTIVATIONS_PER_APP && remainingBudgetMs() >= 700L) {
                            val activated = activateStateTask(
                                s,
                                latest.taskId,
                                reason = if (frameEval.status == "transitioning") "p${pass}_trans" else "p${pass}_frame",
                                allowWctReorder = true,
                            )
                            if (activated) {
                                s.reconcileStatus = "activated_for_frame_p$pass"
                                adjustedInPass++
                                reconcileAdjustedCount++
                                passStates.add(WorkspaceReconcilePolicy.AppPassState.NEEDS_ADJUSTMENT)
                                continue
                            }
                        }
                        if (frameEval.status == "transitioning" && remainingBudgetMs() >= 700L) {
                            s.reconcileStatus = "waiting_transition_p$pass"
                            passStates.add(WorkspaceReconcilePolicy.AppPassState.WAITING_STABILIZATION)
                            continue
                        }
                    }

                    val boundsRevertedAfterMatch = s.everMatchedBounds &&
                        s.requestedBounds != null &&
                        !WorkspaceTaskParser.boundsMatches(s.requestedBounds, latest.bounds)
                    if (boundsRevertedAfterMatch) {
                        s.notes.add("bounds_reverted_p$pass")
                    }

                    val onTargetAndFreeform = latest.displayId == targetDisplayId &&
                        !latest.isMinimizedDesk &&
                        latest.windowingMode.equals("freeform", ignoreCase = true)
                    val alreadyMinClamped = onTargetAndFreeform &&
                        !rootChangedNow &&
                        s.requestedBounds != null && latest.bounds != null &&
                        s.repeatedUnchangedResizeBounds &&
                        WorkspaceTaskParser.isFirmwareSizeConstrained(
                            task = latest,
                            requested = s.requestedBounds,
                            actual = latest.bounds,
                            resizeAttempted = s.resizeAttempted,
                            workArea = workArea,
                            repeatedUnchangedResizeBounds = true,
                        )
                    if (alreadyMinClamped) {
                        s.reconcileStatus = "min_size_clamped_p$pass"
                        passStates.add(WorkspaceReconcilePolicy.AppPassState.TERMINAL_UNRESOLVED)
                        continue
                    }

                    if (s.adjustmentCount >= WorkspaceReconcilePolicy.MAX_ADJUSTMENTS_PER_APP) {
                        s.reconcileStatus = "max_adjustments_reached_p$pass"
                        passStates.add(WorkspaceReconcilePolicy.AppPassState.TERMINAL_UNRESOLVED)
                        continue
                    }

                    // Brief settle read when a task appeared late, changed rootTask, or reverted bounds.
                    if ((prev == null || boundsRevertedAfterMatch || rootChangedNow) && remainingBudgetMs() > 900L) {
                        sleepQuietly(160L)
                        val refreshed = readTaskSnapshot(
                            pkg = s.pkg,
                            preferredTaskId = latest.taskId,
                            targetDisplayId = targetDisplayId,
                            cls = s.cls,
                            preLaunchTaskIds = s.preLaunchTaskIds,
                            targetDeskId = targetDeskId,
                        )
                        if (refreshed != null) {
                            s.recordRootTask(refreshed.rootTaskId, "p${pass}r")
                            s.currentTask = refreshed
                            s.trackedTaskId = refreshed.taskId
                        }
                    }

                    val targetForAdjust = s.currentTask ?: latest
                    s.notes.add("reconcile_p$pass")
                    val beforeMode = targetForAdjust.windowingMode
                    val beforeRoot = targetForAdjust.rootTaskId
                    applyPlacementForState(s, targetForAdjust, targetDisplayId, targetDeskId, isReconcilePass = true)
                    val afterAdjust = s.currentTask ?: targetForAdjust
                    val modeChangedNow = !beforeMode.equals(afterAdjust.windowingMode, ignoreCase = true)
                    val rootChangedAfterAdjust = beforeRoot > 0 && afterAdjust.rootTaskId > 0 && beforeRoot != afterAdjust.rootTaskId
                    if (WorkspaceReconcilePolicy.shouldActivateForTransitionSync(
                            task = afterAdjust,
                            requestedMode = s.requestedMode,
                            targetDeskId = targetDeskId,
                            modeJustChanged = modeChangedNow,
                            rootTaskChanged = rootChangedNow || rootChangedAfterAdjust,
                            frameStatus = frameEval.status,
                            windowFocused = s.lastWindowFocused,
                            siblingSharedRootTaskId = sharedContainerHint,
                        ) && remainingBudgetMs() >= 700L
                    ) {
                        activateStateTask(s, afterAdjust.taskId, reason = "p${pass}_sync", allowWctReorder = true)
                    }
                    s.rootTaskChangedSincePlacement = false
                    s.reconcileStatus = "adjusted_p$pass"
                    adjustedInPass++
                    reconcileAdjustedCount++
                    passStates.add(WorkspaceReconcilePolicy.AppPassState.NEEDS_ADJUSTMENT)
                }

                val action = WorkspaceReconcilePolicy.decideNextReconcileAction(
                    passNumber = pass,
                    maxPasses = WorkspaceReconcilePolicy.MAX_RECONCILE_PASSES,
                    remainingBudgetMs = remainingBudgetMs(),
                    adjustedInPass = adjustedInPass,
                    passStates = passStates,
                )
                when (action) {
                    WorkspaceReconcilePolicy.LoopAction.STOP_ALL_VERIFIED_STABLE -> {
                        reconcileStopReason = "all_verified_stable"
                        break
                    }
                    WorkspaceReconcilePolicy.LoopAction.STOP_ALL_SETTLED_OR_TERMINAL -> {
                        reconcileStopReason = "all_settled_or_terminal"
                        break
                    }
                    WorkspaceReconcilePolicy.LoopAction.STOP_BUDGET_EXHAUSTED -> {
                        reconcileStopReason = "budget_exhausted"
                        break
                    }
                    WorkspaceReconcilePolicy.LoopAction.STOP_MAX_PASSES -> {
                        reconcileStopReason = "max_passes_reached"
                        break
                    }
                    WorkspaceReconcilePolicy.LoopAction.WAIT_FOR_LATE_TASKS -> {
                        sleepQuietly(380L)
                    }
                    WorkspaceReconcilePolicy.LoopAction.CONTINUE_AFTER_ADJUSTMENTS,
                    WorkspaceReconcilePolicy.LoopAction.VERIFY_ONCE_MORE_AFTER_ADJUSTMENTS -> {
                        sleepQuietly(250L)
                    }
                }
            }
        } else if (abortedReason.isEmpty()) {
            reconcileStopReason = "budget_exhausted_before_reconcile"
        }

        // --- Stage 6: Strict final verification + expanded recovery (late tasks, misplaced, rootTask change, frame desync) ---
        var finalReadable = false
        var finalTasks: List<WorkspaceTaskParser.ParsedTask> = emptyList()
        var finalVerificationStatus = if (abortedReason.isNotEmpty()) "aborted:$abortedReason" else "dumpsys_unreadable"

        if (abortedReason.isEmpty()) {
            for (attempt in 1..3) {
                val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
                if (dump.exitCode == 0 && dump.output.isNotBlank()) {
                    finalReadable = true
                    finalTasks = WorkspaceTaskParser.parseActiveTasks(dump.output)
                    updateDesks(dump.output)
                    latestWindowSnapshot = readWindowSnapshot(null)
                    windowReadStatus = if (latestWindowSnapshot.readable) "ok" else "unreadable"
                    finalVerificationStatus = if (attempt == 1) "verified_live" else "verified_after_retry_$attempt"
                    break
                }
                if (attempt < 3 && remainingBudgetMs() >= 220L) {
                    sleepQuietly(180L)
                }
            }

            // Expanded Stage 6 recovery using fresh task + WindowManager snapshots (NOT restricted to currentTask == null!).
            if (finalReadable && remainingBudgetMs() >= 700L && isDisplayActive(targetDisplayId)) {
                var recoveredAny = false
                for (s in states) {
                    val freshTask = WorkspaceTaskParser.selectBestTask(
                        tasks = finalTasks,
                        packageName = s.pkg,
                        className = s.cls,
                        preferredDisplayId = targetDisplayId,
                        preferredTaskId = s.trackedTaskId,
                        preLaunchTaskIds = s.preLaunchTaskIds,
                        targetDeskId = targetDeskId,
                    ) ?: continue
                    val prevRoot = s.lastRootTaskId
                    val rootChanged = prevRoot > 0 && freshTask.rootTaskId > 0 && prevRoot != freshTask.rootTaskId
                    val (frameEval, _) = updateWindowStateForState(s, freshTask, latestWindowSnapshot)
                    val isClamped = s.requestedBounds != null && freshTask.bounds != null &&
                        s.repeatedUnchangedResizeBounds &&
                        WorkspaceTaskParser.isFirmwareSizeConstrained(
                            task = freshTask,
                            requested = s.requestedBounds,
                            actual = freshTask.bounds,
                            resizeAttempted = s.resizeAttempted,
                            workArea = workArea,
                            repeatedUnchangedResizeBounds = true,
                        )

                    val recovery = WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                        started = s.started,
                        freshTask = freshTask,
                        targetDisplayId = targetDisplayId,
                        targetDeskId = targetDeskId,
                        requestedMode = s.requestedMode,
                        requestedBounds = s.requestedBounds,
                        frameStatus = frameEval.status,
                        rootTaskChangedSinceLastCheck = rootChanged,
                        postPlacementStable = s.postPlacementStability.stabilized,
                        adjustmentCount = s.adjustmentCount,
                        activationCount = s.activationCount,
                        remainingBudgetMs = remainingBudgetMs(),
                        isFirmwareClamped = isClamped,
                    )
                    when (recovery) {
                        WorkspaceReconcilePolicy.Stage6RecoveryAction.NONE -> Unit
                        WorkspaceReconcilePolicy.Stage6RecoveryAction.ACTIVATE_ONLY -> {
                            s.notes.add("s6_activate_only")
                            s.currentTask = freshTask
                            s.trackedTaskId = freshTask.taskId
                            if (activateStateTask(s, freshTask.taskId, reason = "s6_frame", allowWctReorder = true)) {
                                reconcileAdjustedCount++
                                recoveredAny = true
                            }
                        }
                        WorkspaceReconcilePolicy.Stage6RecoveryAction.PLACE_AND_ACTIVATE -> {
                            s.notes.add("s6_recovery(rootChg=$rootChanged,frame=${frameEval.status})")
                            s.recordRootTask(freshTask.rootTaskId, "s6")
                            s.currentTask = freshTask
                            s.trackedTaskId = freshTask.taskId
                            applyPlacementForState(s, freshTask, targetDisplayId, targetDeskId, isReconcilePass = true)
                            val postTask = s.currentTask ?: freshTask
                            activateStateTask(s, postTask.taskId, reason = "s6_place", allowWctReorder = true)
                            reconcileAdjustedCount++
                            recoveredAny = true
                        }
                    }
                }
                if (recoveredAny) {
                    sleepQuietly(260L)
                    val reDump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
                    if (reDump.exitCode == 0 && reDump.output.isNotBlank()) {
                        finalReadable = true
                        finalTasks = WorkspaceTaskParser.parseActiveTasks(reDump.output)
                        updateDesks(reDump.output)
                        latestWindowSnapshot = readWindowSnapshot(null)
                        windowReadStatus = if (latestWindowSnapshot.readable) "ok" else "unreadable"
                        finalVerificationStatus = "verified_after_s6_recovery"
                    } else {
                        finalReadable = false
                        finalTasks = emptyList()
                        latestWindowSnapshot = WorkspaceTaskParser.ParsedWindowSnapshot(readable = false)
                        windowReadStatus = "unreadable_after_recovery"
                        finalVerificationStatus = "dumpsys_unreadable_after_s6_recovery"
                    }
                }
            }
        }

        val focusedComponent = latestWindowSnapshot.focusedByDisplay[targetDisplayId].orEmpty()
        val displayTransitionActive = latestWindowSnapshot.transitionActiveByDisplay[targetDisplayId]

        val resultsArray = JSONArray()
        for (s in states) {
            // Never fall back to stale s.currentTask when final dumpsys read failed!
            val verifiedTask = if (finalReadable) {
                WorkspaceTaskParser.selectBestTask(
                    tasks = finalTasks,
                    packageName = s.pkg,
                    className = s.cls,
                    preferredDisplayId = targetDisplayId,
                    preferredTaskId = s.trackedTaskId,
                    preLaunchTaskIds = s.preLaunchTaskIds,
                    targetDeskId = targetDeskId,
                )
            } else {
                null
            }

            if (verifiedTask != null) {
                s.recordRootTask(verifiedTask.rootTaskId, "fin")
            }
            val (finalFrameEval, finalWinTrans) = updateWindowStateForState(s, verifiedTask, latestWindowSnapshot)
            if (verifiedTask != null && finalReadable) {
                s.postPlacementStability.observe(
                    task = verifiedTask,
                    targetDisplayId = targetDisplayId,
                    dumpReadable = true,
                    elapsedMs = elapsedTotalMs(),
                    targetDeskId = targetDeskId,
                    windowFrame = s.lastWindowFrame,
                    windowFrameStatus = finalFrameEval.status,
                    transitionActive = finalWinTrans,
                )
            }

            val classification = if (abortedReason.isNotEmpty() && !finalReadable) {
                WorkspaceTaskParser.PlacementClassification(
                    outcome = if (s.started) AppLaunchOutcome.LAUNCHED_UNVERIFIED else AppLaunchOutcome.LAUNCH_FAILED,
                    reason = abortedReason,
                )
            } else {
                WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
                    started = s.started,
                    targetDisplayId = targetDisplayId,
                    requestedWindowingMode = s.requestedMode,
                    requestedBounds = s.requestedBounds,
                    verifiedTask = verifiedTask,
                    dumpsysReadable = finalReadable,
                    resizeAttempted = s.resizeAttempted,
                    workArea = workArea,
                    repeatedUnchangedResizeBounds = s.repeatedUnchangedResizeBounds,
                )
            }

            val finalReconcile = when {
                !finalReadable -> "final_unreadable"
                classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED && s.postPlacementStability.stabilized &&
                    (s.adjustmentCount > 0 || s.activationCount > 0) -> "reconciled_stable"
                classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED && s.postPlacementStability.stabilized ->
                    "verified_stable"
                classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED ->
                    "bounds_ok_post_pending"
                else -> s.reconcileStatus
            }

            val combinedResets = LinkedHashSet<String>().apply {
                addAll(s.stability.resetReasons)
            }.joinToString(",")
            val postResets = s.postPlacementStability.resetReasons.joinToString(",")
            val rootHistStr = s.rootTaskHistory.joinToString("->")

            val itemJson = JSONObject().apply {
                put("index", s.index)
                put("outcome", classification.outcome.name)
                put("classificationReason", classification.reason)
                put("taskId", verifiedTask?.taskId ?: -1)
                put("beforeTaskId", s.beforeTaskId)
                put("beforeRootTaskId", s.beforeRootTaskId)
                put("actualRootTaskId", verifiedTask?.rootTaskId ?: -1)
                put("rootTaskChanges", s.rootTaskChanges)
                put("rootTaskHistory", rootHistStr)
                put("deskId", verifiedTask?.rootTaskId ?: targetDeskId)
                put("reusedExistingTask", s.reused)
                put("actualComponent", verifiedTask?.component.orEmpty())
                put("actualDisplayId", verifiedTask?.displayId ?: -1)
                put("actualWindowingMode", verifiedTask?.windowingMode ?: "unknown")
                put("windowFrameStatus", finalFrameEval.status)
                s.lastWindowFrame?.let { wf ->
                    put("windowFrameLeft", wf.left)
                    put("windowFrameTop", wf.top)
                    put("windowFrameRight", wf.right)
                    put("windowFrameBottom", wf.bottom)
                }
                s.lastWindowFocused?.let { put("windowFocused", it) }
                s.lastWindowTransitionActive?.let { put("windowTransitionActive", it) }
                put("activationMethod", s.activationMethodsUsed.joinToString(","))
                put("activationCount", s.activationCount)
                put("resizeMethod", s.resizeMethod)
                put("resizeMethods", s.resizeMethodsUsed.joinToString(","))
                put("fallbackResult", s.fallbackResult)
                put("stabilizeWaitMs", s.stability.stabilizeWaitMs)
                put("taskIdChanges", s.stability.taskIdChanges + s.postPlacementStability.taskIdChanges)
                put("componentChanges", s.stability.componentChanges + s.postPlacementStability.componentChanges)
                put("stabilityResetReasons", combinedResets)
                put("postPlacementStable", s.postPlacementStability.stabilized)
                put("postPlacementResetReasons", postResets)
                put("boundsHistory", s.boundsHistory.joinToString("|"))
                put("reconcileResult", finalReconcile)
                put("finalVerificationStatus", finalVerificationStatus)
                verifiedTask?.bounds?.let { b ->
                    put("actualLeft", b.left)
                    put("actualTop", b.top)
                    put("actualRight", b.right)
                    put("actualBottom", b.bottom)
                }
                s.pass1BeforeBounds?.let { b0 ->
                    put("pass1BeforeLeft", b0.left)
                    put("pass1BeforeTop", b0.top)
                    put("pass1BeforeRight", b0.right)
                    put("pass1BeforeBottom", b0.bottom)
                }
                put("detail", s.notes.joinToString(";").take(320))
            }
            resultsArray.put(itemJson)
        }

        JSONObject().apply {
            put("ok", true)
            put("targetDeskId", targetDeskId)
            put("deskSource", deskSource)
            put("deskCountOnDisplay", deskCountOnDisplay)
            put("deskAmbiguous", deskAmbiguous)
            put("focusedComponent", focusedComponent)
            put("windowReadStatus", windowReadStatus)
            if (displayTransitionActive != null) put("displayTransitionActive", displayTransitionActive)
            put("reconcilePasses", reconcilePasses)
            put("reconcileAdjustedCount", reconcileAdjustedCount)
            put("reconcileStopReason", reconcileStopReason)
            put("finalVerificationStatus", finalVerificationStatus)
            put("abortedReason", abortedReason)
            put("results", resultsArray)
        }.toString()
    }

    /**
     * DEV8 Pass 2: Mandatory Warm Placement.
     * Runs with its own independent budget (`WARM_PASS_BUDGET_MS`), reproducing the exact effect
     * of pressing "Open workspace" a second time on already-running tasks without relaunching apps,
     * force-stopping, creating duplicates, or simulating clicks/touches.
     *
     * Key behaviors:
     * - Checks DeX display connectivity before starting and before every app.
     * - Reads fresh tasks, root tasks, Desks, and WindowManager snapshot.
     * - Activates each existing task via legitimate system API (`moveTaskToFront` / `WCT.reorder`).
     * - Unconditionally re-applies requested freeform bounds (`forceReapply = true`) — NEVER skips
     *   simply because ActivityTaskManager currently reports matching bounds.
     * - Performs a fresh final authoritative read after all warm placements complete.
     */
    private fun runWarmPlacementPass(req: JSONObject): String {
        val targetDisplayId = req.optInt("targetDisplayId", -1)
        val itemsArr = req.optJSONArray("items")
        if (targetDisplayId < 0 || itemsArr == null) {
            return errorReply("INVALID_PARAMS", "Missing displayId or items")
        }

        val workArea = if (req.has("workLeft") && req.has("workRight")) {
            PixelRect(
                req.optInt("workLeft", 0),
                req.optInt("workTop", 0),
                req.optInt("workRight", 0),
                req.optInt("workBottom", 0),
            ).takeIf { it.isValid }
        } else null

        val passStartNs = System.nanoTime()
        val passDeadlineNs = passStartNs + WorkspaceDualPassPolicy.WARM_PASS_BUDGET_MS * 1_000_000L
        fun remainingMs(): Long = ((passDeadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(0L)

        var targetDeskId = req.optInt("targetDeskId", -1)
        var deskSource = if (targetDeskId > 0) "pass1" else "none"
        var deskCountOnDisplay = if (targetDeskId > 0) 1 else 0
        var deskAmbiguous = false
        var abortedReason = ""
        var settleExtraMs = 0L

        fun updateDesks(dumpOutput: String) {
            val res = WorkspaceTaskParser.parseDesksDetailed(dumpOutput, targetDisplayId)
            if (res.source != "none") deskSource = res.source
            deskCountOnDisplay = res.displayDeskCount
            deskAmbiguous = res.ambiguous
            val resolved = WorkspaceTaskParser.resolveDeskIdForDisplay(res.desks, targetDisplayId)
            if (resolved > 0) targetDeskId = resolved
        }

        // Optional bounded extension of the settle wait (1000ms already elapsed in launcher) up to 1500ms
        // ONLY while WindowManager reports an active display transition.
        var winSnap = readWindowSnapshot(null)
        val extraCapMs = (WorkspaceDualPassPolicy.WARM_PASS_MAX_SETTLE_MS - WorkspaceDualPassPolicy.WARM_PASS_INITIAL_SETTLE_MS)
            .coerceAtLeast(0L)
        while (settleExtraMs < extraCapMs &&
            winSnap.readable &&
            winSnap.transitionActiveByDisplay[targetDisplayId] == true
        ) {
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
                break
            }
            val step = minOf(WorkspaceDualPassPolicy.WARM_PASS_SETTLE_POLL_MS, extraCapMs - settleExtraMs)
            sleepQuietly(step)
            settleExtraMs += step
            winSnap = readWindowSnapshot(null)
        }

        data class WarmItemState(
            val index: Int,
            val pkg: String,
            val cls: String,
            val requestedMode: Int,
            val requestedBounds: PixelRect?,
            val started: Boolean,
            val reused: Boolean,
            val beforeTaskId: Int,
            val beforeRootTaskId: Int,
            val pass1TaskId: Int,
            val pass1RootTaskId: Int,
            val preLaunchTaskIds: Set<Int>,
            val notes: MutableList<String> = mutableListOf(),
            var trackedTaskId: Int = if (pass1TaskId > 0) pass1TaskId else beforeTaskId,
            var p2BeforeBounds: PixelRect? = null,
            var p2BeforeRootTaskId: Int = -1,
            var activated: Boolean = false,
            var activationMethod: String = "",
            var activationCount: Int = 0,
            var placed: Boolean = false,
            var resizeAttempted: Boolean = false,
            var resizeMethod: String = "none",
            val resizeMethodsUsed: LinkedHashSet<String> = LinkedHashSet(),
            var fallbackResult: String = "not_needed",
            var lastBoundsAfterAdjust: PixelRect? = null,
            var repeatedUnchangedResizeBounds: Boolean = false,
            var warmResult: String = "pending",
        )

        val states = buildList(itemsArr.length()) {
            for (i in 0 until itemsArr.length()) {
                val it = itemsArr.optJSONObject(i) ?: continue
                val pkg = it.optString("packageName", "").trim()
                val cls = it.optString("className", "").trim()
                val reqMode = it.optInt("targetWindowingMode", WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM)
                val reqBounds = if (it.optBoolean("applyBounds", false) && it.has("left") && it.has("right")) {
                    PixelRect(
                        it.optInt("left", 0),
                        it.optInt("top", 0),
                        it.optInt("right", 0),
                        it.optInt("bottom", 0),
                    ).takeIf { r -> r.isValid }
                } else null
                val preIds = HashSet<Int>()
                val preArr = it.optJSONArray("preLaunchTaskIds")
                if (preArr != null) {
                    for (j in 0 until preArr.length()) {
                        val id = preArr.optInt(j, -1)
                        if (id > 0) preIds.add(id)
                    }
                }
                add(
                    WarmItemState(
                        index = i,
                        pkg = pkg,
                        cls = cls,
                        requestedMode = reqMode,
                        requestedBounds = reqBounds,
                        started = it.optBoolean("started", false),
                        reused = it.optBoolean("reusedExistingTask", false),
                        beforeTaskId = it.optInt("beforeTaskId", -1),
                        beforeRootTaskId = it.optInt("beforeRootTaskId", -1),
                        pass1TaskId = it.optInt("pass1TaskId", -1),
                        pass1RootTaskId = it.optInt("pass1RootTaskId", -1),
                        preLaunchTaskIds = preIds,
                    ),
                )
            }
        }

        // Read fresh live tasks, root tasks, Desks, and WindowManager state before Pass 2 begins.
        var initialReadable = false
        var initialTasks: List<WorkspaceTaskParser.ParsedTask> = emptyList()
        if (abortedReason.isEmpty()) {
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
            } else {
                val initDump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
                if (initDump.exitCode == 0 && initDump.output.isNotBlank()) {
                    initialReadable = true
                    initialTasks = WorkspaceTaskParser.parseActiveTasks(initDump.output)
                    updateDesks(initDump.output)
                } else {
                    abortedReason = "warm_initial_dumpsys_unreadable"
                }
            }
        }

        var anyPlacementSent = false
        if (abortedReason.isEmpty() && initialReadable) {
            for (s in states) {
                if (!isDisplayActive(targetDisplayId)) {
                    abortedReason = "aborted_display_disconnected"
                    break
                }
                if (remainingMs() < 450L) {
                    s.warmResult = "budget_exhausted"
                    continue
                }
                val liveTask = WorkspaceTaskParser.selectBestTask(
                    tasks = initialTasks,
                    packageName = s.pkg,
                    className = s.cls,
                    preferredDisplayId = targetDisplayId,
                    preferredTaskId = s.trackedTaskId,
                    preLaunchTaskIds = s.preLaunchTaskIds,
                    targetDeskId = targetDeskId,
                )
                if (liveTask == null) {
                    s.warmResult = "task_missing"
                    s.notes.add("p2_task_missing")
                    continue
                }

                s.trackedTaskId = liveTask.taskId
                s.p2BeforeBounds = liveTask.bounds
                s.p2BeforeRootTaskId = liveTask.rootTaskId

                val wantsFreeform = s.requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
                val expectedModeName = if (wantsFreeform) "freeform" else "fullscreen"
                var active = liveTask

                // 1. Reproduce warm second-launch activation on existing task (NO restart, NO force-stop, NO click).
                val actMethod = activateTask(active.taskId, s.notes, allowWctReorder = true)
                if (actMethod != null) {
                    s.activated = true
                    s.activationMethod = actMethod
                    s.activationCount++
                    sleepQuietly(WorkspaceDualPassPolicy.WARM_PASS_POST_ACTIVATE_DELAY_MS)
                } else {
                    s.notes.add("p2_activate_failed")
                }

                // 2. Ensure target display & active Desk (restore from MinimizedDesk or move to active Desk).
                val wrongDesk = wantsFreeform && targetDeskId > 0 && active.rootTaskId > 0 && active.rootTaskId != targetDeskId
                if (active.displayId != targetDisplayId || active.isMinimizedDesk || wrongDesk) {
                    if (moveExistingTaskToDisplay(active, targetDisplayId, targetDeskId, s.notes)) {
                        active = awaitTaskOnDisplay(
                            pkg = s.pkg,
                            cls = s.cls,
                            preferredTaskId = active.taskId,
                            preLaunchTaskIds = s.preLaunchTaskIds,
                            targetDisplayId = targetDisplayId,
                            maxWaitMs = 600L,
                            targetDeskId = targetDeskId,
                        ) ?: active
                        s.trackedTaskId = active.taskId
                        anyPlacementSent = true
                    }
                }

                if (active.displayId != targetDisplayId || active.isMinimizedDesk || !active.isLeafStandardTask) {
                    s.warmResult = "wrong_display_or_minimized"
                    continue
                }

                // 3. Ensure target windowing mode before applying bounds.
                if (!active.windowingMode.equals(expectedModeName, ignoreCase = true)) {
                    active = ensureWindowingModeVerified(
                        task = active,
                        targetDisplayId = targetDisplayId,
                        targetDeskId = targetDeskId,
                        requestedMode = s.requestedMode,
                        expectedModeName = expectedModeName,
                        notes = s.notes,
                        cls = s.cls,
                        preLaunchTaskIds = s.preLaunchTaskIds,
                    )
                    s.trackedTaskId = active.taskId
                    anyPlacementSent = true
                }

                // 4. Unconditionally re-apply requested freeform bounds (NEVER skip even if ATM reports matched!).
                val reqBounds = s.requestedBounds
                if (WorkspaceDualPassPolicy.shouldForceReapplyInWarmPass(s.requestedMode, reqBounds) &&
                    reqBounds != null &&
                    active.displayId == targetDisplayId &&
                    !active.isMinimizedDesk &&
                    active.windowingMode.equals("freeform", ignoreCase = true)
                ) {
                    val res = applyAndVerifyTaskBoundsDetailed(
                        initialTask = active,
                        pkg = s.pkg,
                        cls = s.cls,
                        preLaunchTaskIds = s.preLaunchTaskIds,
                        targetDisplayId = targetDisplayId,
                        requestedBounds = reqBounds,
                        notes = s.notes,
                        skipPostSettleRetry = true,
                        targetDeskId = targetDeskId,
                        forceReapply = true,
                        reorderOnWct = true,
                        perStrategyWaitMs = WorkspaceDualPassPolicy.WARM_PASS_PER_APP_RESIZE_WAIT_MS,
                    )
                    s.trackedTaskId = res.task.taskId
                    s.resizeAttempted = res.resizeAttempted
                    s.placed = res.resizeAttempted
                    s.resizeMethodsUsed.addAll(res.methodsTried)
                    s.resizeMethod = res.method
                    s.fallbackResult = res.fallbackResult
                    s.lastBoundsAfterAdjust = res.task.bounds
                    if (res.resizeAttempted && liveTask.bounds == res.task.bounds &&
                        !WorkspaceTaskParser.boundsMatches(reqBounds, res.task.bounds)
                    ) {
                        s.repeatedUnchangedResizeBounds = true
                    }
                    anyPlacementSent = true
                    s.warmResult = if (res.resizeAttempted) "reapplied" else "reapply_not_sent"
                } else if (!wantsFreeform && active.windowingMode.equals("fullscreen", ignoreCase = true)) {
                    s.placed = s.activated
                    s.warmResult = "fullscreen_activated"
                } else {
                    s.warmResult = "mode_not_ready:${active.windowingMode}"
                }
            }
        }

        // Wait briefly for WMShell/One UI to settle all Pass 2 transactions, then perform fresh final verification.
        if (abortedReason.isEmpty() && anyPlacementSent) {
            sleepQuietly(WorkspaceDualPassPolicy.WARM_PASS_POST_GROUP_DELAY_MS)
        }

        var finalReadable = false
        var finalTasks: List<WorkspaceTaskParser.ParsedTask> = emptyList()
        var finalVerificationStatus = if (abortedReason.isNotEmpty()) "aborted:$abortedReason" else "dumpsys_unreadable"

        if (abortedReason.isEmpty() || abortedReason == "warm_initial_dumpsys_unreadable") {
            for (attempt in 1..2) {
                val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
                if (dump.exitCode == 0 && dump.output.isNotBlank()) {
                    finalReadable = true
                    finalTasks = WorkspaceTaskParser.parseActiveTasks(dump.output)
                    updateDesks(dump.output)
                    winSnap = readWindowSnapshot(null)
                    finalVerificationStatus = if (attempt == 1) "warm_verified_live" else "warm_verified_retry_$attempt"
                    break
                }
                if (attempt < 2 && remainingMs() >= 250L) sleepQuietly(180L)
            }
        }

        val focusedComponent = winSnap.focusedByDisplay[targetDisplayId].orEmpty()
        val displayTransitionActive = winSnap.transitionActiveByDisplay[targetDisplayId]
        val windowReadStatus = if (winSnap.readable) "ok" else "unreadable"

        val resultsArray = JSONArray()
        val summaryInputs = mutableListOf<WorkspaceDualPassPolicy.WarmPassAppStatus>()

        for (s in states) {
            // Never fall back to stale snapshots when final dumpsys read failed!
            val verifiedTask = if (finalReadable) {
                WorkspaceTaskParser.selectBestTask(
                    tasks = finalTasks,
                    packageName = s.pkg,
                    className = s.cls,
                    preferredDisplayId = targetDisplayId,
                    preferredTaskId = s.trackedTaskId,
                    preLaunchTaskIds = s.preLaunchTaskIds,
                    targetDeskId = targetDeskId,
                )
            } else null

            val winState = if (verifiedTask != null) {
                WorkspaceTaskParser.findWindowForTask(winSnap, verifiedTask, targetDisplayId)
            } else null
            val frameEval = if (verifiedTask != null) {
                WorkspaceTaskParser.evaluateWindowFrameSync(
                    taskBounds = verifiedTask.bounds,
                    windowState = winState,
                    taskDisplayId = verifiedTask.displayId,
                    snapshotReadable = winSnap.readable,
                )
            } else {
                WorkspaceTaskParser.WindowFrameEvaluation(if (winSnap.readable) "not_found" else "unreadable")
            }

            val classification = if (abortedReason.isNotEmpty() && !finalReadable) {
                WorkspaceTaskParser.PlacementClassification(
                    outcome = if (s.started) AppLaunchOutcome.LAUNCHED_UNVERIFIED else AppLaunchOutcome.LAUNCH_FAILED,
                    reason = abortedReason,
                )
            } else {
                WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
                    started = s.started,
                    targetDisplayId = targetDisplayId,
                    requestedWindowingMode = s.requestedMode,
                    requestedBounds = s.requestedBounds,
                    verifiedTask = verifiedTask,
                    dumpsysReadable = finalReadable,
                    resizeAttempted = s.resizeAttempted,
                    workArea = workArea,
                    repeatedUnchangedResizeBounds = s.repeatedUnchangedResizeBounds,
                )
            }

            val finalWarmResult = when {
                !finalReadable -> "final_unreadable"
                classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED && s.placed -> "ok_reapplied"
                classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED -> "ok_verified"
                else -> "${s.warmResult}:${classification.reason}"
            }

            summaryInputs.add(
                WorkspaceDualPassPolicy.WarmPassAppStatus(
                    eligible = true,
                    activated = s.activated,
                    placed = s.placed,
                    outcome = classification.outcome,
                ),
            )

            val rootChanged = (s.pass1RootTaskId > 0 && verifiedTask != null && verifiedTask.rootTaskId > 0 &&
                s.pass1RootTaskId != verifiedTask.rootTaskId) ||
                (s.p2BeforeRootTaskId > 0 && verifiedTask != null && verifiedTask.rootTaskId > 0 &&
                    s.p2BeforeRootTaskId != verifiedTask.rootTaskId)

            val itemJson = JSONObject().apply {
                put("index", s.index)
                put("outcome", classification.outcome.name)
                put("classificationReason", classification.reason)
                put("taskId", verifiedTask?.taskId ?: -1)
                put("beforeTaskId", s.beforeTaskId)
                put("beforeRootTaskId", s.beforeRootTaskId)
                put("actualRootTaskId", verifiedTask?.rootTaskId ?: -1)
                put("rootTaskChanges", if (rootChanged) 1 else 0)
                put("deskId", verifiedTask?.rootTaskId ?: targetDeskId)
                put("reusedExistingTask", s.reused)
                put("actualComponent", verifiedTask?.component.orEmpty())
                put("actualDisplayId", verifiedTask?.displayId ?: -1)
                put("actualWindowingMode", verifiedTask?.windowingMode ?: "unknown")
                put("windowFrameStatus", frameEval.status)
                winState?.frame?.let { wf ->
                    put("windowFrameLeft", wf.left)
                    put("windowFrameTop", wf.top)
                    put("windowFrameRight", wf.right)
                    put("windowFrameBottom", wf.bottom)
                }
                winState?.focused?.let { put("windowFocused", it) }
                if (winSnap.readable) {
                    put("windowTransitionActive", (displayTransitionActive == true) || frameEval.status == "transitioning")
                }
                put("activationMethod", s.activationMethod)
                put("activationCount", s.activationCount)
                put("warmPassActivated", s.activated)
                put("warmPassPlaced", s.placed)
                put("warmPassResult", finalWarmResult)
                put("resizeMethod", s.resizeMethod)
                put("resizeMethods", s.resizeMethodsUsed.joinToString(","))
                put("fallbackResult", s.fallbackResult)
                put("postPlacementStable", finalReadable && classification.outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED)
                put("reconcileResult", finalWarmResult)
                put("finalVerificationStatus", finalVerificationStatus)
                s.p2BeforeBounds?.let { b0 ->
                    put("pass2BeforeLeft", b0.left)
                    put("pass2BeforeTop", b0.top)
                    put("pass2BeforeRight", b0.right)
                    put("pass2BeforeBottom", b0.bottom)
                }
                verifiedTask?.bounds?.let { b1 ->
                    put("actualLeft", b1.left)
                    put("actualTop", b1.top)
                    put("actualRight", b1.right)
                    put("actualBottom", b1.bottom)
                }
                put("detail", s.notes.joinToString(";").take(260))
            }
            resultsArray.put(itemJson)
        }

        val summary = WorkspaceDualPassPolicy.summarizeWarmPass(summaryInputs)
        return JSONObject().apply {
            put("ok", true)
            put("targetDeskId", targetDeskId)
            put("deskSource", deskSource)
            put("deskCountOnDisplay", deskCountOnDisplay)
            put("deskAmbiguous", deskAmbiguous)
            put("focusedComponent", focusedComponent)
            put("windowReadStatus", windowReadStatus)
            if (displayTransitionActive != null) put("displayTransitionActive", displayTransitionActive)
            put("warmPassExecuted", true)
            put("warmPassActivatedTasks", summary.activatedTasks)
            put("warmPassPlacedTasks", summary.placedTasks)
            put("warmPassFailedTasks", summary.failedTasks)
            put("warmPassSettleExtraMs", settleExtraMs)
            put("finalVerificationStatus", finalVerificationStatus)
            put("abortedReason", abortedReason)
            put("results", resultsArray)
        }.toString()
    }

    private data class MinimizeBinderTarget(
        val label: String,
        val instance: Any,
        val method: java.lang.reflect.Method,
        val isBatch: Boolean,
        val argKind: MinimizeBinderArgKind,
    )

    private enum class MinimizeBinderArgKind {
        TASK_ID,
        TASK_ID_BOOL_TRUE,
        TASK_ID_MIN_DESK,
        DISPLAY_ID,
        DESK_ID,
    }

    private data class MinimizeProbeResult(
        val batchTargets: List<MinimizeBinderTarget>,
        val singleTargets: List<MinimizeBinderTarget>,
        val discoveredMethodHints: List<String>,
    )

    /**
     * DEV11: Minimizes all visible standard user app windows on the target DeX display before
     * automatic workspace launch with strict API signature/return validation, batch-first
     * execution, exact-token WMShell command probing, bounded verification reads, and honest
     * failure reporting. Never closes, kills, removes tasks, finishes activities, moves tasks
     * to back, sets hidden, sends input events, or touches phone/other displays/launcher/SystemUI.
     */
    private fun runMinimizeVisibleTasks(req: JSONObject): String {
        val startNs = System.nanoTime()
        fun elapsedMs(): Long = (System.nanoTime() - startNs) / 1_000_000L
        fun remainingBudgetMs(): Long =
            (WorkspaceMinimizePolicy.MINIMIZE_TOTAL_BUDGET_MS - elapsedMs()).coerceAtLeast(0L)
        val targetDisplayId = req.optInt("targetDisplayId", -1)

        fun replyJson(
            status: String,
            visibleCount: Int = 0,
            remainingVisibleCount: Int = 0,
            minimizedCount: Int = 0,
            minDeskCount: Int = 0,
            hiddenCount: Int = 0,
            failedCount: Int = 0,
            missingCount: Int = 0,
            method: String = "none",
            availableApis: String = "",
            wmShellCommands: String = "",
            failureReason: String = "",
            detail: String = "",
        ): String = JSONObject()
            .put("ok", true)
            .put("displayId", targetDisplayId)
            .put("status", status)
            .put("visibleCount", visibleCount)
            .put("remainingVisibleCount", remainingVisibleCount)
            .put("minimizedCount", minimizedCount)
            .put("minDeskCount", minDeskCount)
            .put("hiddenCount", hiddenCount)
            .put("failedCount", failedCount)
            .put("missingCount", missingCount)
            .put("method", method)
            .put("availableApis", availableApis.take(220))
            .put("wmShellCommands", wmShellCommands.take(180))
            .put("failureReason", failureReason.take(160))
            .put("durationMs", elapsedMs())
            .put("detail", detail.take(200))
            .toString()

        if (targetDisplayId <= 0) {
            return replyJson(
                status = "refused_invalid_display",
                failureReason = "display_must_be_secondary",
            )
        }

        if (!isDisplayActive(targetDisplayId)) {
            return replyJson(
                status = "aborted_display_disconnected",
                failureReason = "display_inactive",
            )
        }

        val initDump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
        if (initDump.exitCode != 0 || initDump.output.isBlank()) {
            return replyJson(
                status = "dumpsys_unreadable",
                failureReason = "initial_dumpsys_exit_${initDump.exitCode}",
            )
        }

        val initialTasks = WorkspaceTaskParser.parseActiveTasks(initDump.output)
        val candidates = WorkspaceMinimizePolicy.selectTasksToMinimize(initialTasks, targetDisplayId)
        if (candidates.isEmpty()) {
            return replyJson(
                status = "none_visible",
                detail = "no_visible_user_tasks",
            )
        }

        val activeDeskId = WorkspaceTaskParser.resolveDeskIdForDisplay(
            WorkspaceTaskParser.parseDesks(initDump.output),
            targetDisplayId,
        )
        val minimizedDeskId = WorkspaceTaskParser.parseMinimizedDeskIdForDisplay(initDump.output, targetDisplayId)

        // Probe real device capabilities across ATM, Samsung MultiTaskingBinder, and MultiWindowManager.
        val binderProbe = probeMinimizeBinders()

        // Probe WMShell desktopmode help strictly; if empty/unrecognized, fall back once to WMShell help for diagnostics.
        val dmHelpOut = runShell(2, "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "desktopmode", "help")
        val dmProbe = if (dmHelpOut.exitCode == 0 && dmHelpOut.output.isNotBlank()) {
            WorkspaceMinimizePolicy.parseWmShellMinimizeCommands(dmHelpOut.output)
        } else {
            WorkspaceMinimizePolicy.WmShellCommandProbe(null, null, emptyList())
        }
        val wmRootDiscovered = if (
            dmProbe.batchCommand == null &&
            dmProbe.singleTaskCommand == null &&
            dmProbe.discoveredCommandNames.isEmpty()
        ) {
            val rootHelpOut = runShell(2, "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "help")
            if (rootHelpOut.exitCode == 0 && rootHelpOut.output.isNotBlank()) {
                WorkspaceMinimizePolicy.parseWmShellMinimizeCommands(rootHelpOut.output)
                    .discoveredCommandNames
                    .map { "root:$it" }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }

        val wmShellCmdSummary = when {
            dmProbe.discoveredCommandNames.isNotEmpty() -> dmProbe.discoveredCommandNames.joinToString(",")
            wmRootDiscovered.isNotEmpty() -> wmRootDiscovered.joinToString(",")
            dmHelpOut.exitCode != 0 -> "help_exit_${dmHelpOut.exitCode}"
            else -> "empty"
        }

        val usableSingleTargets = binderProbe.singleTargets.filter {
            it.argKind != MinimizeBinderArgKind.TASK_ID_MIN_DESK || minimizedDeskId > 0
        }
        val usableBatchTargets = binderProbe.batchTargets.filter {
            it.argKind != MinimizeBinderArgKind.DESK_ID || activeDeskId > 0
        }
        val wmBatchUsable = dmProbe.batchCommand?.takeIf {
            when (it.argKind) {
                WorkspaceMinimizePolicy.WmShellArgKind.NONE -> true
                WorkspaceMinimizePolicy.WmShellArgKind.DISPLAY_ID -> targetDisplayId > 0
                WorkspaceMinimizePolicy.WmShellArgKind.DESK_ID -> activeDeskId > 0
                else -> false
            }
        }
        val wmSingleUsable = dmProbe.singleTaskCommand?.takeIf {
            when (it.argKind) {
                WorkspaceMinimizePolicy.WmShellArgKind.TASK_ID -> true
                WorkspaceMinimizePolicy.WmShellArgKind.TASK_AND_DESK -> activeDeskId > 0
                else -> false
            }
        }

        val availList = mutableListOf<String>()
        usableBatchTargets.forEach { availList.add(it.label) }
        usableSingleTargets.forEach { availList.add(it.label) }
        if (wmBatchUsable != null) availList.add("wmBatch:${wmBatchUsable.name}(${wmBatchUsable.argKind.name.lowercase(Locale.ROOT)})")
        if (wmSingleUsable != null) availList.add("wm:${wmSingleUsable.name}(${wmSingleUsable.argKind.name.lowercase(Locale.ROOT)})")
        if (minimizedDeskId > 0) availList.add("minDesk:#$minimizedDeskId")
        if (availList.isEmpty() && binderProbe.discoveredMethodHints.isNotEmpty()) {
            availList.addAll(binderProbe.discoveredMethodHints.map { "hint:$it" })
        }
        val availSummary = availList.distinct().joinToString(",")

        if (
            usableBatchTargets.isEmpty() &&
            usableSingleTargets.isEmpty() &&
            wmBatchUsable == null &&
            wmSingleUsable == null &&
            minimizedDeskId <= 0
        ) {
            return replyJson(
                status = "unsupported",
                visibleCount = candidates.size,
                remainingVisibleCount = candidates.size,
                failedCount = candidates.size,
                method = "none_supported",
                availableApis = availSummary,
                wmShellCommands = wmShellCmdSummary,
                failureReason = "no_minimize_api_detected",
                detail = if (binderProbe.discoveredMethodHints.isNotEmpty()) {
                    "hints=${binderProbe.discoveredMethodHints.joinToString(",")}"
                } else {
                    "no_batch_or_single_api"
                },
            )
        }

        val methodsAccepted = LinkedHashSet<String>()
        val failureReasons = LinkedHashSet<String>()
        val notes = mutableListOf<String>()
        var verifyReadsUsed = 0
        var verifiedReadable = false
        var verifiedTasks: List<WorkspaceTaskParser.ParsedTask> = emptyList()
        var abortedReason = ""

        fun performBoundedVerifyRead(): Boolean {
            if (verifyReadsUsed >= WorkspaceMinimizePolicy.MAX_MINIMIZE_VERIFY_READS) return false
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
                return false
            }
            sleepQuietly(WorkspaceMinimizePolicy.MINIMIZE_SETTLE_DELAY_MS)
            val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
            verifyReadsUsed++
            if (dump.exitCode != 0 || dump.output.isBlank()) {
                failureReasons.add("verify_exit_${dump.exitCode}")
                return false
            }
            verifiedReadable = true
            verifiedTasks = WorkspaceTaskParser.parseActiveTasks(dump.output)
            return true
        }

        fun remainingVisibleCandidates(): List<WorkspaceTaskParser.ParsedTask> {
            if (!verifiedReadable) return candidates
            return candidates.filter { cand ->
                val after = WorkspaceTaskParser.findLeafTaskById(verifiedTasks, cand.taskId)
                after != null && !WorkspaceMinimizePolicy.isTaskConfirmedMinimized(after)
            }
        }

        // Phase A: Batch-first system Minimize-All API (at most one verify read after batch phase).
        var batchAccepted = false
        for (target in usableBatchTargets) {
            if (remainingBudgetMs() < 400L) break
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
                break
            }
            val accepted = invokeMinimizeBinderTarget(
                target = target,
                taskId = -1,
                targetDisplayId = targetDisplayId,
                activeDeskId = activeDeskId,
                minimizedDeskId = minimizedDeskId,
                failureReasons = failureReasons,
                notes = notes,
            )
            if (accepted) {
                methodsAccepted.add(target.label)
                batchAccepted = true
                break
            }
        }

        if (abortedReason.isEmpty() && !batchAccepted && wmBatchUsable != null && remainingBudgetMs() >= 400L) {
            if (!isDisplayActive(targetDisplayId)) {
                abortedReason = "aborted_display_disconnected"
            } else {
                val cmdArgs = buildWmShellMinimizeArgs(wmBatchUsable, taskId = -1, targetDisplayId = targetDisplayId, activeDeskId = activeDeskId)
                if (cmdArgs != null) {
                    val cmd = runShell(3, *cmdArgs)
                    if (WorkspaceMinimizePolicy.isShellCommandAccepted(cmd.exitCode, cmd.output)) {
                        methodsAccepted.add("wmBatch:${wmBatchUsable.name}")
                        batchAccepted = true
                    } else {
                        val reason = if (cmd.exitCode != 0) "wmBatch_exit_${cmd.exitCode}" else "wmBatch_rejected"
                        failureReasons.add(reason)
                        notes.add("${wmBatchUsable.name}:$reason")
                    }
                }
            }
        }

        if (abortedReason.isEmpty() && batchAccepted) {
            performBoundedVerifyRead()
        }

        // Phase B: Single-task fallback ONLY for tasks still visible after Phase A.
        var remaining = remainingVisibleCandidates()
        val strategies = buildList {
            usableSingleTargets.forEach { add("binder:${it.label}") }
            if (wmSingleUsable != null) add("wmshell")
            if (minimizedDeskId > 0) add("minDesk")
        }
        val attemptedStrategies = HashSet<String>()
        var singleAcceptedInAttempt = false

        if (abortedReason.isEmpty() && remaining.isNotEmpty() && strategies.isNotEmpty()) {
            // Pass 1 across remaining tasks using the first accepted strategy per task.
            for (task in remaining) {
                if (remainingBudgetMs() < 400L) {
                    failureReasons.add("budget_exhausted")
                    break
                }
                if (!isDisplayActive(targetDisplayId)) {
                    abortedReason = "aborted_display_disconnected"
                    break
                }
                val used = tryMinimizeSingleTaskStrict(
                    task = task,
                    singleTargets = usableSingleTargets,
                    wmSingleCmd = wmSingleUsable,
                    activeDeskId = activeDeskId,
                    minimizedDeskId = minimizedDeskId,
                    skipStrategies = emptySet(),
                    failureReasons = failureReasons,
                    notes = notes,
                )
                if (used != null) {
                    methodsAccepted.add(used)
                    attemptedStrategies.add(used)
                    singleAcceptedInAttempt = true
                }
            }

            if (abortedReason.isEmpty() && singleAcceptedInAttempt && verifyReadsUsed < WorkspaceMinimizePolicy.MAX_MINIMIZE_VERIFY_READS) {
                performBoundedVerifyRead()
                remaining = remainingVisibleCandidates()
            }

            // Bounded single fallback: if verify showed accepted strategy left tasks visible, try untried strategy once.
            if (
                abortedReason.isEmpty() &&
                remaining.isNotEmpty() &&
                attemptedStrategies.isNotEmpty() &&
                verifyReadsUsed < WorkspaceMinimizePolicy.MAX_MINIMIZE_VERIFY_READS &&
                remainingBudgetMs() >= 700L
            ) {
                var fallbackAccepted = false
                for (task in remaining) {
                    if (remainingBudgetMs() < 400L) {
                        failureReasons.add("budget_exhausted")
                        break
                    }
                    if (!isDisplayActive(targetDisplayId)) {
                        abortedReason = "aborted_display_disconnected"
                        break
                    }
                    val used = tryMinimizeSingleTaskStrict(
                        task = task,
                        singleTargets = usableSingleTargets,
                        wmSingleCmd = wmSingleUsable,
                        activeDeskId = activeDeskId,
                        minimizedDeskId = minimizedDeskId,
                        skipStrategies = attemptedStrategies,
                        failureReasons = failureReasons,
                        notes = notes,
                    )
                    if (used != null) {
                        methodsAccepted.add(used)
                        fallbackAccepted = true
                    }
                }
                if (abortedReason.isEmpty() && fallbackAccepted) {
                    performBoundedVerifyRead()
                }
            }
        }

        var minimizedCount = 0
        var minDeskCount = 0
        var hiddenCount = 0
        var failedCount = 0
        var missingCount = 0
        var remainingVisibleCount = 0

        for (task in candidates) {
            if (!verifiedReadable) {
                failedCount++
                remainingVisibleCount++
                continue
            }
            val after = WorkspaceTaskParser.findLeafTaskById(verifiedTasks, task.taskId)
            when {
                after == null -> {
                    failedCount++
                    missingCount++
                }
                after.isMinimizedDesk -> {
                    minimizedCount++
                    minDeskCount++
                }
                !after.visible && !after.visibleRequested -> {
                    minimizedCount++
                    hiddenCount++
                }
                else -> {
                    failedCount++
                    remainingVisibleCount++
                }
            }
        }

        val status = when {
            abortedReason.isNotEmpty() -> abortedReason
            methodsAccepted.isEmpty() -> "minimize_failed_no_cmd_accepted"
            !verifiedReadable -> "verify_dumpsys_unreadable"
            failedCount == 0 -> "completed"
            minimizedCount > 0 -> "partial"
            else -> "failed"
        }

        if (status == "failed" || status == "partial") {
            if (remainingVisibleCount > 0) failureReasons.add("still_visible:$remainingVisibleCount")
            if (missingCount > 0) failureReasons.add("task_missing:$missingCount")
        }

        val primaryReason = when {
            abortedReason.isNotEmpty() -> abortedReason
            status == "completed" -> ""
            failureReasons.isNotEmpty() -> failureReasons.take(4).joinToString(",")
            else -> status
        }

        return replyJson(
            status = status,
            visibleCount = candidates.size,
            remainingVisibleCount = remainingVisibleCount,
            minimizedCount = minimizedCount,
            minDeskCount = minDeskCount,
            hiddenCount = hiddenCount,
            failedCount = failedCount,
            missingCount = missingCount,
            method = if (methodsAccepted.isNotEmpty()) methodsAccepted.joinToString(",") else "none_accepted",
            availableApis = availSummary,
            wmShellCommands = wmShellCmdSummary,
            failureReason = primaryReason,
            detail = notes.take(4).joinToString(";"),
        )
    }

    private fun getSystemServiceBinder(serviceName: String, stubClassNames: List<String>): Any? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, serviceName) as? IBinder
            ?: return null
        for (stubName in stubClassNames) {
            val proxy = runCatching {
                val stub = Class.forName(stubName)
                stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            }.getOrNull()
            if (proxy != null) return proxy
        }
        null
    }.getOrNull()

    private fun isValidMinimizeReturnType(returnType: Class<*>): Boolean = when (returnType) {
        Void.TYPE, Void::class.java,
        Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java,
        Int::class.javaPrimitiveType, java.lang.Integer::class.java,
        Long::class.javaPrimitiveType, java.lang.Long::class.java -> true
        else -> false
    }

    private fun probeMinimizeBinders(): MinimizeProbeResult {
        val batchTargets = mutableListOf<MinimizeBinderTarget>()
        val singleTargets = mutableListOf<MinimizeBinderTarget>()
        val hints = LinkedHashSet<String>()

        val sources = listOf(
            "atm" to getActivityTaskManager(),
            "mtb" to getSystemServiceBinder(
                "multi_tasking",
                listOf("com.samsung.android.multiwindow.IMultiTaskingBinder\$Stub"),
            ),
            "mwm" to getSystemServiceBinder(
                "multiwindow",
                listOf(
                    "android.view.IMultiWindowManager\$Stub",
                    "com.samsung.android.multiwindow.IMultiWindowManager\$Stub",
                ),
            ),
        )

        val displayBatchNames = listOf(
            "minimizeAllTasksOnDisplay",
            "minimizeAllTasks",
            "minimizeAllFreeformTasks",
            "minimizeAllTasksPane",
        )
        val deskBatchNames = listOf("minimizeAllDeskTasks")
        val singleIntNames = listOf("minimizeTask", "minimizeTaskById", "moveTaskToMinimizedDesk")
        val singleBoolNames = listOf("minimizeTask", "minimizeTaskById")

        for ((prefix, instance) in sources) {
            if (instance == null) continue
            val methods = instance.javaClass.methods

            for (name in displayBatchNames) {
                val m = methods.firstOrNull {
                    it.name == name && it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        isValidMinimizeReturnType(it.returnType)
                }
                if (m != null) {
                    batchTargets.add(MinimizeBinderTarget("$prefix:${m.name}(int)", instance, m, true, MinimizeBinderArgKind.DISPLAY_ID))
                }
            }
            for (name in deskBatchNames) {
                val m = methods.firstOrNull {
                    it.name == name && it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        isValidMinimizeReturnType(it.returnType)
                }
                if (m != null) {
                    batchTargets.add(MinimizeBinderTarget("$prefix:${m.name}(desk)", instance, m, true, MinimizeBinderArgKind.DESK_ID))
                }
            }
            for (name in singleIntNames) {
                val m = methods.firstOrNull {
                    it.name == name && it.parameterCount == 1 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        isValidMinimizeReturnType(it.returnType)
                }
                if (m != null) {
                    singleTargets.add(MinimizeBinderTarget("$prefix:${m.name}(int)", instance, m, false, MinimizeBinderArgKind.TASK_ID))
                }
            }
            for (name in singleBoolNames) {
                val m = methods.firstOrNull {
                    it.name == name && it.parameterCount == 2 &&
                        it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                        isValidMinimizeReturnType(it.returnType)
                }
                if (m != null) {
                    singleTargets.add(MinimizeBinderTarget("$prefix:${m.name}(int,bool)", instance, m, false, MinimizeBinderArgKind.TASK_ID_BOOL_TRUE))
                }
            }
            val moveMinDesk2 = methods.firstOrNull {
                it.name == "moveTaskToMinimizedDesk" && it.parameterCount == 2 &&
                    it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    isValidMinimizeReturnType(it.returnType)
            }
            if (moveMinDesk2 != null) {
                singleTargets.add(MinimizeBinderTarget("$prefix:moveTaskToMinimizedDesk(int,int)", instance, moveMinDesk2, false, MinimizeBinderArgKind.TASK_ID_MIN_DESK))
            }

            // Read-only signature discovery for diagnostics (never invokes unknown/ambiguous methods).
            for (m in methods) {
                if (hints.size >= 8) break
                val lower = m.name.lowercase(Locale.ROOT)
                if (!lower.contains("minimize")) continue
                if (
                    lower.contains("unminimize") || lower.contains("restore") ||
                    lower.contains("listener") || lower.contains("callback") ||
                    lower.contains("register") || lower.contains("observer") ||
                    lower.contains("notify")
                ) continue
                hints.add("$prefix:${m.name}/${m.parameterCount}")
            }
        }

        return MinimizeProbeResult(
            batchTargets = batchTargets,
            singleTargets = singleTargets,
            discoveredMethodHints = hints.toList(),
        )
    }

    private fun invokeMinimizeBinderTarget(
        target: MinimizeBinderTarget,
        taskId: Int,
        targetDisplayId: Int,
        activeDeskId: Int,
        minimizedDeskId: Int,
        failureReasons: MutableSet<String>,
        notes: MutableList<String>,
    ): Boolean {
        val result = runCatching {
            val ret = when (target.argKind) {
                MinimizeBinderArgKind.DISPLAY_ID -> target.method.invoke(target.instance, targetDisplayId)
                MinimizeBinderArgKind.DESK_ID -> {
                    if (activeDeskId <= 0) return false
                    target.method.invoke(target.instance, activeDeskId)
                }
                MinimizeBinderArgKind.TASK_ID -> target.method.invoke(target.instance, taskId)
                MinimizeBinderArgKind.TASK_ID_BOOL_TRUE -> target.method.invoke(target.instance, taskId, true)
                MinimizeBinderArgKind.TASK_ID_MIN_DESK -> {
                    if (minimizedDeskId <= 0) return false
                    target.method.invoke(target.instance, taskId, minimizedDeskId)
                }
            }
            WorkspaceMinimizePolicy.isBinderReturnAccepted(target.method.returnType, ret) to ret
        }.getOrElse { err ->
            val cause = err.cause ?: err
            val reason = "${target.label}:err:${cause.javaClass.simpleName}"
            failureReasons.add("err:${cause.javaClass.simpleName}")
            notes.add(reason)
            return false
        }

        if (!result.first) {
            val reason = when (result.second) {
                is Boolean -> "ret_false"
                is Int, is Long -> "ret_neg"
                else -> "ret_rejected"
            }
            failureReasons.add(reason)
            notes.add("${target.label}:$reason")
            return false
        }
        return true
    }

    private fun buildWmShellMinimizeArgs(
        spec: WorkspaceMinimizePolicy.WmShellCommandSpec,
        taskId: Int,
        targetDisplayId: Int,
        activeDeskId: Int,
    ): Array<String>? {
        val prefix = arrayOf("/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "desktopmode", spec.name)
        return when (spec.argKind) {
            WorkspaceMinimizePolicy.WmShellArgKind.NONE -> prefix
            WorkspaceMinimizePolicy.WmShellArgKind.DISPLAY_ID ->
                if (targetDisplayId > 0) prefix + targetDisplayId.toString() else null
            WorkspaceMinimizePolicy.WmShellArgKind.DESK_ID ->
                if (activeDeskId > 0) prefix + activeDeskId.toString() else null
            WorkspaceMinimizePolicy.WmShellArgKind.TASK_ID ->
                if (taskId > 0) prefix + taskId.toString() else null
            WorkspaceMinimizePolicy.WmShellArgKind.TASK_AND_DESK ->
                if (taskId > 0 && activeDeskId > 0) prefix + arrayOf(taskId.toString(), activeDeskId.toString()) else null
            WorkspaceMinimizePolicy.WmShellArgKind.UNKNOWN -> null
        }
    }

    private fun tryMinimizeSingleTaskStrict(
        task: WorkspaceTaskParser.ParsedTask,
        singleTargets: List<MinimizeBinderTarget>,
        wmSingleCmd: WorkspaceMinimizePolicy.WmShellCommandSpec?,
        activeDeskId: Int,
        minimizedDeskId: Int,
        skipStrategies: Set<String>,
        failureReasons: MutableSet<String>,
        notes: MutableList<String>,
    ): String? {
        // 1. Probed Binder minimize methods (strict return-value validation; tries next on false/neg/error).
        for (target in singleTargets) {
            if (target.label in skipStrategies) continue
            val accepted = invokeMinimizeBinderTarget(
                target = target,
                taskId = task.taskId,
                targetDisplayId = task.displayId,
                activeDeskId = activeDeskId,
                minimizedDeskId = minimizedDeskId,
                failureReasons = failureReasons,
                notes = notes,
            )
            if (accepted) return target.label
        }

        // 2. Exact-token WMShell desktopmode single-task minimize command (if advertised by help).
        val wmLabel = wmSingleCmd?.let { "wm:${it.name}" }
        if (wmSingleCmd != null && wmLabel != null && wmLabel !in skipStrategies) {
            val args = buildWmShellMinimizeArgs(wmSingleCmd, taskId = task.taskId, targetDisplayId = task.displayId, activeDeskId = activeDeskId)
            if (args != null) {
                val cmd = runShell(3, *args)
                if (WorkspaceMinimizePolicy.isShellCommandAccepted(cmd.exitCode, cmd.output)) {
                    return wmLabel
                }
                val reason = if (cmd.exitCode != 0) "wm_exit_${cmd.exitCode}" else "wm_rejected"
                failureReasons.add(reason)
                notes.add("$wmLabel:$reason")
            }
        }

        // 3. Explicit MinimizedDesk move via WMShell desktopmode moveTaskToDesk.
        val minDeskLabel = "wm:moveTaskToMinDesk"
        if (minimizedDeskId > 0 && minDeskLabel !in skipStrategies) {
            val cmd = runShell(
                3,
                "/system/bin/dumpsys",
                "activity",
                "service",
                "SystemUIService",
                "WMShell",
                "desktopmode",
                "moveTaskToDesk",
                task.taskId.toString(),
                minimizedDeskId.toString(),
            )
            if (WorkspaceMinimizePolicy.isShellCommandAccepted(cmd.exitCode, cmd.output)) {
                return minDeskLabel
            }
            val reason = if (cmd.exitCode != 0) "minDesk_exit_${cmd.exitCode}" else "minDesk_rejected"
            failureReasons.add(reason)
            notes.add("$minDeskLabel:$reason")
        }

        return null
    }

    private fun applyPlacementForState(
        state: ReconcileTrackState,
        initialTask: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        targetDeskId: Int,
        isReconcilePass: Boolean,
    ) {
        var active = initialTask
        val wantsFreeform = state.requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
        val expectedModeName = if (wantsFreeform) "freeform" else "fullscreen"
        val beforeBounds = active.bounds
        state.adjustmentCount++
        state.placementActionPerformed = true
        state.postPlacementStability.resetForAction(if (isReconcilePass) "reconcile_place" else "stage4_place")

        // 1. Ensure target display & active Desk (restore from MinimizedDesk, move from phone, or move to active Desk).
        val wrongDesk = wantsFreeform && targetDeskId > 0 && active.rootTaskId > 0 && active.rootTaskId != targetDeskId
        if (active.displayId != targetDisplayId || active.isMinimizedDesk || wrongDesk) {
            if (moveExistingTaskToDisplay(active, targetDisplayId, targetDeskId, state.notes)) {
                active = awaitTaskOnDisplay(
                    pkg = state.pkg,
                    cls = state.cls,
                    preferredTaskId = active.taskId,
                    preLaunchTaskIds = state.preLaunchTaskIds,
                    targetDisplayId = targetDisplayId,
                    maxWaitMs = 700L,
                    targetDeskId = targetDeskId,
                ) ?: active
                state.recordRootTask(active.rootTaskId, "move")
                state.currentTask = active
                state.trackedTaskId = active.taskId
            }
        }

        if (active.displayId != targetDisplayId || active.isMinimizedDesk || !active.isLeafStandardTask) {
            return
        }

        // 2. Verify/transition windowing mode BEFORE resizing; re-verify task existence & mode.
        if (!active.windowingMode.equals(expectedModeName, ignoreCase = true)) {
            state.modeJustChanged = true
            active = ensureWindowingModeVerified(
                task = active,
                targetDisplayId = targetDisplayId,
                targetDeskId = targetDeskId,
                requestedMode = state.requestedMode,
                expectedModeName = expectedModeName,
                notes = state.notes,
                cls = state.cls,
                preLaunchTaskIds = state.preLaunchTaskIds,
            )
            state.recordRootTask(active.rootTaskId, "mode")
            state.currentTask = active
            state.trackedTaskId = active.taskId
        }

        // 3. Apply & independently verify bounds via bounded multi-strategy fallback engine.
        val reqBounds = state.requestedBounds
        if (wantsFreeform && reqBounds != null &&
            active.displayId == targetDisplayId &&
            !active.isMinimizedDesk &&
            active.windowingMode.equals("freeform", ignoreCase = true)
        ) {
            val res = applyAndVerifyTaskBoundsDetailed(
                initialTask = active,
                pkg = state.pkg,
                cls = state.cls,
                preLaunchTaskIds = state.preLaunchTaskIds,
                targetDisplayId = targetDisplayId,
                requestedBounds = reqBounds,
                notes = state.notes,
                skipPostSettleRetry = isReconcilePass,
                targetDeskId = targetDeskId,
            )
            state.recordRootTask(res.task.rootTaskId, "bounds")
            state.currentTask = res.task
            state.trackedTaskId = res.task.taskId
            if (res.resizeAttempted) {
                state.resizeAttempted = true
                if (state.lastBoundsAfterAdjust != null && state.lastBoundsAfterAdjust == res.task.bounds) {
                    state.repeatedUnchangedResizeBounds = true
                }
                state.lastBoundsAfterAdjust = res.task.bounds
            }
            state.resizeMethodsUsed.addAll(res.methodsTried)
            if (res.method != "already_matched" || state.resizeMethod == "none") {
                state.resizeMethod = res.method
            }
            state.fallbackResult = res.fallbackResult
            if (WorkspaceTaskParser.boundsMatches(reqBounds, res.task.bounds)) {
                state.everMatchedBounds = true
            }
            if (state.boundsHistory.size < 4) {
                val b0 = beforeBounds?.toShortString() ?: "null"
                val b1 = res.task.bounds?.toShortString() ?: "null"
                state.boundsHistory.add("$b0->$b1")
            }
        }
    }

    private fun isDisplayActive(displayId: Int): Boolean {
        if (displayId == Display.DEFAULT_DISPLAY) return true
        return runCatching {
            val dmgClass = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val dmg = dmgClass.getMethod("getInstance").invoke(null)
            val getDisplayInfo = dmgClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType)
            val info = getDisplayInfo.invoke(dmg, displayId) ?: return false
            readIntField(info, "state", Display.STATE_OFF) == Display.STATE_ON
        }.getOrDefault(true)
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (Process.myUid() != 2000 || (ownerUid > 0 && caller != ownerUid && caller != 2000)) {
            throw SecurityException("Unauthorized destroy caller $caller")
        }
        Process.killProcess(Process.myPid())
        exitProcess(0)
    }

    // --- Shell & Binder helpers ---

    private fun isComponentInstalled(pm: PackageManager, pkg: String, cls: String): Boolean {
        val hasActivity = runCatching {
            pm.getActivityInfo(ComponentName(pkg, cls), 0)
            true
        }.getOrDefault(false)
        if (hasActivity) return true
        return runCatching {
            pm.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
    }

    private fun resolveMainLauncherClass(pm: PackageManager?, pkg: String): String {
        if (pm == null) return ""
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val list = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrDefault(emptyList())
        return list.firstOrNull()?.activityInfo?.name.orEmpty()
    }

    private fun startWithBestMethod(
        userId: Int,
        displayId: Int,
        windowingMode: Int,
        bounds: PixelRect?,
        pkg: String,
        cls: String,
        reorder: Boolean,
        notes: MutableList<String>,
    ): Boolean = startWithMethodInfo(
        userId = userId,
        displayId = displayId,
        windowingMode = windowingMode,
        bounds = bounds,
        pkg = pkg,
        cls = cls,
        reorder = reorder,
        notes = notes,
    ).first

    private fun startWithMethodInfo(
        userId: Int,
        displayId: Int,
        windowingMode: Int,
        bounds: PixelRect?,
        pkg: String,
        cls: String,
        reorder: Boolean,
        notes: MutableList<String>,
    ): Pair<Boolean, Boolean> {
        if (bounds != null && startViaActivityOptions(displayId, windowingMode, bounds, pkg, cls, reorder, notes)) {
            return true to true
        }
        return startViaAm(userId, displayId, windowingMode, pkg, cls, reorder, notes) to false
    }

    private fun startViaActivityOptions(
        displayId: Int,
        windowingMode: Int,
        bounds: PixelRect,
        pkg: String,
        cls: String,
        reorder: Boolean,
        notes: MutableList<String>,
    ): Boolean {
        val ctx = shellContext() ?: return false
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                component = ComponentName(pkg, cls)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (reorder) addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            }
            val options = android.app.ActivityOptions.makeBasic().apply {
                setLaunchDisplayId(displayId)
                setLaunchBounds(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom))
            }
            runCatching {
                options.javaClass.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                    .invoke(options, windowingMode)
            }
            ctx.startActivity(intent, options.toBundle())
            notes.add("optsStart(d=$displayId,m=$windowingMode,${bounds.toShortString()})")
            true
        }.getOrElse { err ->
            notes.add("optsStart_fb=${err.javaClass.simpleName}")
            false
        }
    }

    private fun moveExistingTaskToDisplay(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        targetDeskId: Int,
        notes: MutableList<String>,
    ): Boolean {
        if (!task.isLeafStandardTask) return false
        // Primary on Samsung One UI 9 / Android 17: verified WMShell desktopmode moveTaskToDesk.
        if (targetDeskId > 0) {
            val cmd = runShell(
                4,
                "/system/bin/dumpsys",
                "activity",
                "service",
                "SystemUIService",
                "WMShell",
                "desktopmode",
                "moveTaskToDesk",
                task.taskId.toString(),
                targetDeskId.toString(),
            )
            val lower = cmd.output.lowercase(Locale.ROOT)
            val rejected = lower.contains("invalid command") ||
                lower.contains("unknown command") ||
                lower.contains("not implemented") ||
                lower.contains("permission denial") ||
                lower.contains("securityexception")
            if (cmd.exitCode == 0 && !rejected) {
                notes.add("moveTaskToDesk(#${task.taskId}->desk#$targetDeskId)")
                return true
            }
            notes.add("moveTaskToDesk_err=${cmd.exitCode}")
        }

        // Secondary: IActivityTaskManager.moveRootTaskToDisplay via reflection.
        val atm = getActivityTaskManager()
        if (atm != null && task.displayId != targetDisplayId) {
            val moved = runCatching {
                val method = atm.javaClass.getMethod(
                    "moveRootTaskToDisplay",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                method.invoke(atm, task.rootTaskId, targetDisplayId)
                true
            }.getOrDefault(false)
            if (moved) {
                notes.add("atmMoveRootTask(#${task.rootTaskId}->d$targetDisplayId)")
                return true
            }
        }
        return false
    }

    private fun bringTaskToFront(taskId: Int, notes: MutableList<String>): Boolean =
        activateTask(taskId, notes, allowWctReorder = false) != null

    /**
     * Legitimate system task activation (NO simulated click/touch).
     * Tries IActivityTaskManager.moveTaskToFront (4-arg or 5-arg overload), with optional
     * WindowContainerTransaction.reorder(token, true) fallback to trigger transition/focus commit.
     */
    private fun activateTask(
        taskId: Int,
        notes: MutableList<String>,
        allowWctReorder: Boolean = true,
    ): String? {
        if (taskId <= 0) return null
        val atm = getActivityTaskManager()
        if (atm != null) {
            val m4 = findMethod(atm.javaClass, "moveTaskToFront", 4)
            if (m4 != null) {
                val ok = runCatching {
                    m4.invoke(atm, null, "com.android.shell", taskId, 0)
                    true
                }.getOrElse { err ->
                    val cause = err.cause ?: err
                    notes.add("front4_err=${cause.javaClass.simpleName}")
                    false
                }
                if (ok) {
                    notes.add("moveTaskToFront4(#$taskId)")
                    return "atm_front4"
                }
            }
            val m5 = findMethod(atm.javaClass, "moveTaskToFront", 5)
            if (m5 != null) {
                val ok = runCatching {
                    m5.invoke(atm, null, "com.android.shell", taskId, 0, null)
                    true
                }.getOrElse { err ->
                    val cause = err.cause ?: err
                    notes.add("front5_err=${cause.javaClass.simpleName}")
                    false
                }
                if (ok) {
                    notes.add("moveTaskToFront5(#$taskId)")
                    return "atm_front5"
                }
            }
        }
        if (allowWctReorder && tryApplyWindowContainerTransaction(taskId, windowingMode = null, bounds = null, notes = notes, reorderToTop = true)) {
            return "wct_reorder"
        }
        return null
    }

    private fun startViaAm(
        userId: Int,
        displayId: Int,
        windowingMode: Int,
        pkg: String,
        cls: String,
        reorder: Boolean,
        notes: MutableList<String>,
    ): Boolean {
        val args = mutableListOf(
            "/system/bin/am",
            "start",
            "--user",
            userId.toString(),
            "--display",
            displayId.toString(),
            "--windowingMode",
            windowingMode.toString(),
            "-a",
            Intent.ACTION_MAIN,
            "-c",
            Intent.CATEGORY_LAUNCHER,
            "-n",
            "$pkg/$cls",
        )
        if (reorder) {
            args.add("--activity-reorder-to-front")
        }
        val res = runShell(5, *args.toTypedArray())
        val lower = res.output.lowercase(Locale.ROOT)
        val ok = res.exitCode == 0 && !lower.contains("error:") && !lower.contains("exception") && !lower.contains("permission denial")
        notes.add("am_start(exit=${res.exitCode},d=$displayId,m=$windowingMode)")
        if (ok) return true

        // Retry once without --windowingMode in case a firmware/app rejects the flag at launch time.
        val fallbackArgs = mutableListOf(
            "/system/bin/am",
            "start",
            "--user",
            userId.toString(),
            "--display",
            displayId.toString(),
            "-a",
            Intent.ACTION_MAIN,
            "-c",
            Intent.CATEGORY_LAUNCHER,
            "-n",
            "$pkg/$cls",
        )
        if (reorder) fallbackArgs.add("--activity-reorder-to-front")
        val retry = runShell(5, *fallbackArgs.toTypedArray())
        val retryLower = retry.output.lowercase(Locale.ROOT)
        notes.add("am_start_fallback(exit=${retry.exitCode})")
        return retry.exitCode == 0 && !retryLower.contains("error:") && !retryLower.contains("exception")
    }

    private fun ensureWindowingModeVerified(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        targetDeskId: Int,
        requestedMode: Int,
        expectedModeName: String,
        notes: MutableList<String>,
        cls: String = "",
        preLaunchTaskIds: Set<Int> = emptySet(),
    ): WorkspaceTaskParser.ParsedTask {
        var current = task
        // On Samsung One UI 9 DeX, moving a fullscreen task into the active Desk puts it into freeform mode.
        if (requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM &&
            targetDeskId > 0 && current.rootTaskId != targetDeskId
        ) {
            if (moveExistingTaskToDisplay(current, targetDisplayId, targetDeskId, notes)) {
                current = awaitWindowingMode(
                    task = current,
                    targetDisplayId = targetDisplayId,
                    expectedModeName = expectedModeName,
                    maxWaitMs = 500L,
                    cls = cls,
                    preLaunchTaskIds = preLaunchTaskIds,
                )
                if (current.windowingMode.equals(expectedModeName, ignoreCase = true)) return current
            }
        }

        // Try WindowContainerTransaction windowing mode change (native WMShell path).
        if (tryApplyWindowContainerTransaction(current.taskId, requestedMode, null, notes)) {
            current = awaitWindowingMode(
                task = current,
                targetDisplayId = targetDisplayId,
                expectedModeName = expectedModeName,
                maxWaitMs = 450L,
                cls = cls,
                preLaunchTaskIds = preLaunchTaskIds,
            )
            if (current.windowingMode.equals(expectedModeName, ignoreCase = true)) return current
        }

        // Fallback: IActivityTaskManager.setTaskWindowingMode.
        if (trySetTaskWindowingMode(current.taskId, requestedMode, notes)) {
            current = awaitWindowingMode(
                task = current,
                targetDisplayId = targetDisplayId,
                expectedModeName = expectedModeName,
                maxWaitMs = 450L,
                cls = cls,
                preLaunchTaskIds = preLaunchTaskIds,
            )
        }
        return current
    }

    private fun trySetTaskWindowingMode(taskId: Int, mode: Int, notes: MutableList<String>): Boolean {
        val atm = getActivityTaskManager() ?: return false
        return runCatching {
            val m3 = findMethod(atm.javaClass, "setTaskWindowingMode", 3)
            if (m3 != null) {
                m3.invoke(atm, taskId, mode, false)
                notes.add("setMode3(#$taskId=$mode)")
                return true
            }
            val m2 = findMethod(atm.javaClass, "setTaskWindowingMode", 2)
            if (m2 != null) {
                m2.invoke(atm, taskId, mode)
                notes.add("setMode2(#$taskId=$mode)")
                return true
            }
            false
        }.getOrElse { err ->
            notes.add("setMode_err=${err.javaClass.simpleName}")
            false
        }
    }

    private data class ResizeExecutionResult(
        val task: WorkspaceTaskParser.ParsedTask,
        val method: String,
        val fallbackResult: String,
        val resizeAttempted: Boolean,
        val methodsTried: List<String> = emptyList(),
    )

    private fun applyAndVerifyTaskBounds(
        initialTask: WorkspaceTaskParser.ParsedTask,
        pkg: String,
        targetDisplayId: Int,
        requestedBounds: PixelRect,
        notes: MutableList<String>,
    ): WorkspaceTaskParser.ParsedTask = applyAndVerifyTaskBoundsDetailed(
        initialTask = initialTask,
        pkg = pkg,
        cls = "",
        preLaunchTaskIds = emptySet(),
        targetDisplayId = targetDisplayId,
        requestedBounds = requestedBounds,
        notes = notes,
        skipPostSettleRetry = false,
        targetDeskId = -1,
    ).task

    /**
     * Multi-strategy verified resize engine.
     * Never assumes a non-throwing Binder call succeeded: reads actual task bounds from
     * `dumpsys activity activities` after each bounded strategy and stops immediately once matched.
     */
    private fun applyAndVerifyTaskBoundsDetailed(
        initialTask: WorkspaceTaskParser.ParsedTask,
        pkg: String,
        cls: String,
        preLaunchTaskIds: Set<Int>,
        targetDisplayId: Int,
        requestedBounds: PixelRect,
        notes: MutableList<String>,
        skipPostSettleRetry: Boolean,
        targetDeskId: Int = -1,
        forceReapply: Boolean = false,
        reorderOnWct: Boolean = false,
        perStrategyWaitMs: Long = 420L,
    ): ResizeExecutionResult {
        var current = initialTask
        if (!forceReapply && WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
            notes.add("bounds_already_matched")
            return ResizeExecutionResult(current, "already_matched", "not_needed", resizeAttempted = false)
        }
        if (forceReapply && WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
            notes.add("force_reapply_matched")
        }

        var lastMethod = "none"
        var attempted = false
        val methodsTried = mutableListOf<String>()
        val startBounds = current.bounds

        // Strategy 1: WindowContainerTransaction (same native WindowManager path as DeX drag-resize).
        val wctSent = tryApplyWindowContainerTransaction(
            taskId = current.taskId,
            windowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
            bounds = requestedBounds,
            notes = notes,
            reorderToTop = reorderOnWct,
        )
        if (wctSent) {
            attempted = true
            lastMethod = "wct"
            methodsTried.add("wct")
            current = awaitBoundsMatchOrSettle(pkg, cls, preLaunchTaskIds, current, targetDisplayId, requestedBounds, maxWaitMs = perStrategyWaitMs, targetDeskId = targetDeskId)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=wct")
                return ResizeExecutionResult(current, "wct", "primary_ok", resizeAttempted = true, methodsTried = methodsTried)
            }
        }

        // Strategy 2: IActivityTaskManager.resizeTask with RESIZE_MODE_USER_FORCED (3 = PRESERVE_WINDOW | FORCED).
        val userForcedSent = invokeAtmResizeTask(current.taskId, requestedBounds, resizeMode = 3, notes = notes)
        if (userForcedSent) {
            attempted = true
            lastMethod = "atm_user_forced"
            methodsTried.add("atm_user_forced")
            current = awaitBoundsMatchOrSettle(pkg, cls, preLaunchTaskIds, current, targetDisplayId, requestedBounds, maxWaitMs = perStrategyWaitMs, targetDeskId = targetDeskId)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=atm_user_forced")
                return ResizeExecutionResult(current, "atm_user_forced", "fallback_atm_ok", resizeAttempted = true, methodsTried = methodsTried)
            }
        }

        // Strategy 3: `am task resize` shell command (always tried if bounds still differ, even when Binder did not throw!).
        val amSent = invokeAmTaskResize(current.taskId, requestedBounds, notes = notes)
        if (amSent) {
            attempted = true
            lastMethod = "am_resize"
            methodsTried.add("am_resize")
            current = awaitBoundsMatchOrSettle(pkg, cls, preLaunchTaskIds, current, targetDisplayId, requestedBounds, maxWaitMs = perStrategyWaitMs, targetDeskId = targetDeskId)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=am_resize")
                return ResizeExecutionResult(current, "am_resize", "fallback_am_ok", resizeAttempted = true, methodsTried = methodsTried)
            }
        }

        // Strategy 4: One bounded post-trampoline settled retry when running standalone (Stage 5 handles group retries).
        if (!skipPostSettleRetry) {
            val beforeSettleBounds = current.bounds
            val beforeComponent = current.component
            sleepQuietly(260L)
            val settled = readTaskSnapshot(pkg, current.taskId, targetDisplayId, cls, preLaunchTaskIds, targetDeskId) ?: current
            current = settled
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=post_settle")
                return ResizeExecutionResult(current, lastMethod, "settled_ok", resizeAttempted = attempted, methodsTried = methodsTried)
            }
            val componentChanged = current.component != beforeComponent
            val boundsReverted = beforeSettleBounds != current.bounds
            val boundsNeverMoved = startBounds == current.bounds
            if (current.displayId == targetDisplayId && current.isLeafStandardTask &&
                (componentChanged || boundsReverted || boundsNeverMoved)
            ) {
                notes.add("retry_settled(compChg=$componentChanged,rev=$boundsReverted)")
                val retriedWct = tryApplyWindowContainerTransaction(
                    taskId = current.taskId,
                    windowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                    bounds = requestedBounds,
                    notes = notes,
                )
                val retriedAm = if (!retriedWct) invokeAmTaskResize(current.taskId, requestedBounds, notes = notes) else false
                if (retriedWct || retriedAm) {
                    attempted = true
                    lastMethod = if (retriedWct) "wct_retry" else "am_resize_retry"
                    methodsTried.add(lastMethod)
                    current = awaitBoundsMatchOrSettle(pkg, cls, preLaunchTaskIds, current, targetDisplayId, requestedBounds, maxWaitMs = perStrategyWaitMs, targetDeskId = targetDeskId)
                    if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                        return ResizeExecutionResult(current, lastMethod, "retry_ok", resizeAttempted = true, methodsTried = methodsTried)
                    }
                }
            }
        }

        if (current.minWidth > 0 || current.minHeight > 0) {
            notes.add("minSize=${current.minWidth}x${current.minHeight}")
        }
        val fb = when {
            !attempted -> "not_attempted"
            WorkspaceTaskParser.boundsChanged(startBounds, current.bounds) -> "partial_changed"
            else -> "unchanged"
        }
        return ResizeExecutionResult(current, lastMethod, fb, resizeAttempted = attempted, methodsTried = methodsTried)
    }

    private fun tryApplyWindowContainerTransaction(
        taskId: Int,
        windowingMode: Int?,
        bounds: PixelRect?,
        notes: MutableList<String>,
        reorderToTop: Boolean = false,
    ): Boolean {
        val atm = getActivityTaskManager() ?: return false
        return runCatching {
            val token = findTaskWindowContainerToken(atm, taskId)
            if (token == null) {
                notes.add("wct_no_token(#$taskId)")
                return false
            }
            val wctClass = Class.forName("android.window.WindowContainerTransaction")
            val tokenClass = Class.forName("android.window.WindowContainerToken")
            val wct = wctClass.getDeclaredConstructor().newInstance()

            if (windowingMode != null) {
                wctClass.getMethod("setWindowingMode", tokenClass, Int::class.javaPrimitiveType)
                    .invoke(wct, token, windowingMode)
            }
            if (bounds != null) {
                val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
                wctClass.getMethod("setBounds", tokenClass, Rect::class.java)
                    .invoke(wct, token, rect)
                // Also clear any pending forced-bounds override or request non-zero bounds cleanly if API exists.
                runCatching {
                    wctClass.getMethod("setAppBounds", tokenClass, Rect::class.java)
                        .invoke(wct, token, rect)
                }
            }
            if (reorderToTop) {
                wctClass.getMethod("reorder", tokenClass, Boolean::class.javaPrimitiveType)
                    .invoke(wct, token, true)
            }

            val organizer = atm.javaClass.getMethod("getWindowOrganizerController").invoke(atm)
                ?: run {
                    notes.add("wct_no_organizer")
                    return false
                }
            organizer.javaClass.getMethod("applyTransaction", wctClass).invoke(organizer, wct)
            notes.add("wct(#$taskId,m=$windowingMode,${bounds?.toShortString() ?: "noBounds"},top=$reorderToTop)")
            true
        }.getOrElse { err ->
            val cause = err.cause ?: err
            notes.add("wct_err=${cause.javaClass.simpleName}")
            false
        }
    }

    private fun findTaskWindowContainerToken(atm: Any, taskId: Int): Any? {
        val tasksList: List<*> = runCatching {
            val m4 = findMethod(atm.javaClass, "getTasks", 4)
            if (m4 != null) {
                m4.invoke(atm, 64, false, false, Display.INVALID_DISPLAY) as? List<*>
            } else {
                val m3 = findMethod(atm.javaClass, "getTasks", 3)
                if (m3 != null) {
                    m3.invoke(atm, 64, false, false) as? List<*>
                } else {
                    val m1 = findMethod(atm.javaClass, "getTasks", 1)
                    m1?.invoke(atm, 64) as? List<*>
                }
            }
        }.getOrNull() ?: return null

        for (item in tasksList) {
            if (item == null) continue
            val id = readIntField(item, "taskId", -1)
            if (id == taskId) {
                return runCatching { item.javaClass.getField("token").get(item) }.getOrNull()
                    ?: runCatching { item.javaClass.getMethod("getToken").invoke(item) }.getOrNull()
            }
        }
        return null
    }

    private fun invokeAtmResizeTask(
        taskId: Int,
        bounds: PixelRect,
        resizeMode: Int,
        notes: MutableList<String>,
    ): Boolean {
        val atm = getActivityTaskManager() ?: return false
        val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        return runCatching {
            val method = atm.javaClass.getMethod(
                "resizeTask",
                Int::class.javaPrimitiveType,
                Rect::class.java,
                Int::class.javaPrimitiveType,
            )
            method.invoke(atm, taskId, rect, resizeMode)
            notes.add("atmResize(#$taskId,rm=$resizeMode,${bounds.toShortString()})")
            true
        }.getOrElse { err ->
            val cause = err.cause ?: err
            notes.add("atmResize_err=${cause.javaClass.simpleName}")
            false
        }
    }

    private fun invokeAmTaskResize(
        taskId: Int,
        bounds: PixelRect,
        notes: MutableList<String>,
    ): Boolean {
        val cmd = runShell(
            4,
            "/system/bin/am",
            "task",
            "resize",
            taskId.toString(),
            bounds.left.toString(),
            bounds.top.toString(),
            bounds.right.toString(),
            bounds.bottom.toString(),
        )
        notes.add("amResize(exit=${cmd.exitCode})")
        return cmd.exitCode == 0
    }

    /**
     * Reads a single read-only WindowManager snapshot (`dumpsys window windows`) per checkpoint.
     * Falls back to `dumpsys window displays` focus info only if `windows` did not report focus.
     * Never persists or returns raw dumpsys output.
     */
    private fun readWindowSnapshot(existingDisplaysDump: String?): WorkspaceTaskParser.ParsedWindowSnapshot {
        val winDump = runShell(3, "/system/bin/dumpsys", "window", "windows")
        val primary = if (winDump.exitCode == 0 && winDump.output.isNotBlank()) {
            WorkspaceTaskParser.parseWindowSnapshot(winDump.output)
        } else {
            WorkspaceTaskParser.ParsedWindowSnapshot(readable = false)
        }
        if (primary.readable && primary.focusedByDisplay.isNotEmpty() && primary.windows.isNotEmpty()) {
            return primary
        }
        val dispText = existingDisplaysDump ?: runShell(3, "/system/bin/dumpsys", "window", "displays")
            .takeIf { it.exitCode == 0 }?.output.orEmpty()
        if (dispText.isBlank()) return primary
        val dispSnap = WorkspaceTaskParser.parseWindowSnapshot(dispText)
        if (!primary.readable) return dispSnap
        val mergedFocus = LinkedHashMap<Int, String>().apply {
            putAll(dispSnap.focusedByDisplay)
            putAll(primary.focusedByDisplay)
        }
        val mergedTrans = LinkedHashMap<Int, Boolean>().apply {
            putAll(dispSnap.transitionActiveByDisplay)
            putAll(primary.transitionActiveByDisplay)
        }
        val mergedWindows = if (primary.windows.isNotEmpty()) {
            primary.windows.map { w ->
                val fComp = mergedFocus[w.displayId]
                if (!w.focused && !fComp.isNullOrEmpty() && w.component == fComp) w.copy(focused = true) else w
            }
        } else {
            dispSnap.windows
        }
        return WorkspaceTaskParser.ParsedWindowSnapshot(
            readable = true,
            focusedByDisplay = mergedFocus,
            transitionActiveByDisplay = mergedTrans,
            windows = mergedWindows,
        )
    }

    private fun readTaskSnapshot(
        pkg: String,
        preferredTaskId: Int,
        targetDisplayId: Int,
        cls: String = "",
        preLaunchTaskIds: Set<Int> = emptySet(),
        targetDeskId: Int = -1,
    ): WorkspaceTaskParser.ParsedTask? {
        val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
        if (dump.exitCode != 0 || dump.output.isBlank()) return null
        val tasks = WorkspaceTaskParser.parseActiveTasks(dump.output)
        return WorkspaceTaskParser.selectBestTask(
            tasks = tasks,
            packageName = pkg,
            className = cls,
            preferredDisplayId = targetDisplayId,
            preferredTaskId = preferredTaskId,
            preLaunchTaskIds = preLaunchTaskIds,
            targetDeskId = targetDeskId,
        )
    }

    private fun awaitTaskOnDisplay(
        pkg: String,
        cls: String,
        preferredTaskId: Int,
        preLaunchTaskIds: Set<Int>,
        targetDisplayId: Int,
        maxWaitMs: Long,
        targetDeskId: Int = -1,
    ): WorkspaceTaskParser.ParsedTask? {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var best: WorkspaceTaskParser.ParsedTask? = null
        while (System.nanoTime() < deadline) {
            sleepQuietly(110L)
            val found = readTaskSnapshot(pkg, preferredTaskId, targetDisplayId, cls, preLaunchTaskIds, targetDeskId) ?: continue
            best = found
            if (found.displayId == targetDisplayId && !found.isMinimizedDesk) {
                return found
            }
        }
        return best
    }

    private fun awaitStableTask(
        pkg: String,
        preferredTaskId: Int,
        targetDisplayId: Int,
        maxWaitMs: Long,
    ): WorkspaceTaskParser.ParsedTask? {
        val startNs = System.nanoTime()
        val deadline = startNs + maxWaitMs * 1_000_000L
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        while (System.nanoTime() < deadline) {
            val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities")
            val readable = dump.exitCode == 0 && dump.output.isNotBlank()
            val found = if (readable) {
                WorkspaceTaskParser.selectBestTask(
                    tasks = WorkspaceTaskParser.parseActiveTasks(dump.output),
                    packageName = pkg,
                    preferredDisplayId = targetDisplayId,
                    preferredTaskId = tracker.lastTask?.taskId ?: preferredTaskId,
                )
            } else null
            val obs = tracker.observe(
                task = found,
                targetDisplayId = targetDisplayId,
                dumpReadable = readable,
                elapsedMs = (System.nanoTime() - startNs) / 1_000_000L,
            )
            if (obs.stabilized && found != null && found.displayId == targetDisplayId && !found.isMinimizedDesk) {
                return found
            }
            sleepQuietly(130L)
        }
        return tracker.lastTask
    }

    private fun awaitWindowingMode(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        expectedModeName: String,
        maxWaitMs: Long,
        cls: String = "",
        preLaunchTaskIds: Set<Int> = emptySet(),
        targetDeskId: Int = -1,
    ): WorkspaceTaskParser.ParsedTask {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var latest = task
        while (System.nanoTime() < deadline) {
            sleepQuietly(100L)
            val snap = readTaskSnapshot(task.packageName, latest.taskId, targetDisplayId, cls, preLaunchTaskIds, targetDeskId) ?: continue
            latest = snap
            if (snap.windowingMode.equals(expectedModeName, ignoreCase = true)) {
                return snap
            }
        }
        return latest
    }

    private fun awaitBoundsMatchOrSettle(
        pkg: String,
        cls: String,
        preLaunchTaskIds: Set<Int>,
        beforeTask: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        requestedBounds: PixelRect,
        maxWaitMs: Long,
        targetDeskId: Int = -1,
    ): WorkspaceTaskParser.ParsedTask {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var latest = beforeTask
        while (System.nanoTime() < deadline) {
            sleepQuietly(110L)
            val snap = readTaskSnapshot(pkg, latest.taskId, targetDisplayId, cls, preLaunchTaskIds, targetDeskId) ?: continue
            latest = snap
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, snap.bounds)) {
                return snap
            }
        }
        return latest
    }

    private fun getActivityTaskManager(): Any? = runCatching {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "activity_task") as? IBinder
            ?: return null
        val stub = Class.forName("android.app.IActivityTaskManager\$Stub")
        stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.getOrNull()

    private fun currentUserId(): Int = runCatching {
        Class.forName("android.app.ActivityManager")
            .getMethod("getCurrentUser")
            .invoke(null) as? Int ?: 0
    }.getOrDefault(0)

    private fun readSemPlatformInt(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    /** Informational metadata only; never used to block resizing on Samsung DeX. */
    private fun readResizeableHint(ai: android.content.pm.ActivityInfo): Boolean = runCatching {
        val field = ai.javaClass.getField("resizeMode")
        val mode = field.getInt(ai)
        mode != 0
    }.getOrDefault(true)

    private fun findMethod(clazz: Class<*>, name: String, paramCount: Int): java.lang.reflect.Method? =
        clazz.methods.firstOrNull { it.name == name && it.parameterCount == paramCount }

    private fun readIntField(target: Any?, name: String, fallback: Int): Int {
        if (target == null) return fallback
        return runCatching { target.javaClass.getField(name).getInt(target) }.getOrDefault(fallback)
    }

    private fun readStringField(target: Any?, name: String, fallback: String): String {
        if (target == null) return fallback
        return runCatching { target.javaClass.getField(name).get(target) as? String }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null &&
            drawable.bitmap.width == sizePx && drawable.bitmap.height == sizePx
        ) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }

    private data class ShellOut(val exitCode: Int, val output: String)

    private fun runShell(timeoutSec: Long, vararg command: String): ShellOut {
        return try {
            val process = ProcessBuilder(*command).redirectErrorStream(true).start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                        val buf = CharArray(2048)
                        var total = 0
                        while (true) {
                            val read = br.read(buf)
                            if (read < 0) break
                            if (total < 1_048_576) {
                                val take = minOf(read, 1_048_576 - total)
                                sb.append(buf, 0, take)
                                total += take
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(300L)
                ShellOut(-1, sb.toString())
            } else {
                reader.join(500L)
                ShellOut(process.exitValue(), sb.toString())
            }
        } catch (t: Throwable) {
            ShellOut(-1, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun errorReply(code: String, detail: String): String = JSONObject()
        .put("ok", false)
        .put("outcome", AppLaunchOutcome.LAUNCH_FAILED.name)
        .put("code", code)
        .put("detail", detail)
        .toString()
}
