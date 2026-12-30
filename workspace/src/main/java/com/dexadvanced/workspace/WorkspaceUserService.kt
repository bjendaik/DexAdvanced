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
        val parsedDesks = if (dumpReadable) WorkspaceTaskParser.parseDesks(dumpResult.output) else emptyList()
        val canReadBounds = dumpReadable && (
            parsedTasks.any { it.bounds != null } ||
                dumpResult.output.contains("mBounds=Rect(")
            )

        val winDump = runShell(4, "/system/bin/dumpsys", "window", "displays")
        val workAreas = if (winDump.exitCode == 0) {
            WorkspaceTaskParser.parseDisplayWorkAreas(winDump.output)
        } else emptyMap()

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
        out.put("detail", "tasks=${parsedTasks.size},desks=${parsedDesks.size},workAreas=${workAreas.size}")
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
        val verifiedTask = readTaskSnapshot(pkg, trackedTaskId, targetDisplayId) ?: activeTask

        val outcome = WorkspaceTaskParser.classifyPlacementOutcome(
            started = started,
            targetDisplayId = targetDisplayId,
            requestedWindowingMode = requestedMode,
            requestedBounds = requestedBounds,
            verifiedTask = verifiedTask,
        )

        JSONObject().apply {
            put("ok", outcome == AppLaunchOutcome.LAUNCHED_AND_PLACED || outcome.isPartialSuccess)
            put("outcome", outcome.name)
            put("taskId", verifiedTask?.taskId ?: -1)
            put("reusedExistingTask", reused)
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
    ): Boolean {
        if (bounds != null && startViaActivityOptions(displayId, windowingMode, bounds, pkg, cls, reorder, notes)) {
            return true
        }
        return startViaAm(userId, displayId, windowingMode, pkg, cls, reorder, notes)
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

    private fun bringTaskToFront(taskId: Int, notes: MutableList<String>): Boolean {
        val atm = getActivityTaskManager() ?: return false
        return runCatching {
            val method = findMethod(atm.javaClass, "moveTaskToFront", 4)
            if (method != null) {
                method.invoke(atm, null, "com.android.shell", taskId, 0)
                notes.add("moveTaskToFront(#$taskId)")
                true
            } else {
                false
            }
        }.getOrDefault(false)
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
    ): WorkspaceTaskParser.ParsedTask {
        var current = task
        // On Samsung One UI 9 DeX, moving a fullscreen task into the active Desk puts it into freeform mode.
        if (requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM &&
            targetDeskId > 0 && current.rootTaskId != targetDeskId
        ) {
            if (moveExistingTaskToDisplay(current, targetDisplayId, targetDeskId, notes)) {
                current = awaitWindowingMode(current, targetDisplayId, expectedModeName, maxWaitMs = 500L)
                if (current.windowingMode.equals(expectedModeName, ignoreCase = true)) return current
            }
        }

        // Try WindowContainerTransaction windowing mode change (native WMShell path).
        if (tryApplyWindowContainerTransaction(current.taskId, requestedMode, null, notes)) {
            current = awaitWindowingMode(current, targetDisplayId, expectedModeName, maxWaitMs = 450L)
            if (current.windowingMode.equals(expectedModeName, ignoreCase = true)) return current
        }

        // Fallback: IActivityTaskManager.setTaskWindowingMode.
        if (trySetTaskWindowingMode(current.taskId, requestedMode, notes)) {
            current = awaitWindowingMode(current, targetDisplayId, expectedModeName, maxWaitMs = 450L)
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

    /**
     * Multi-strategy verified resize engine.
     * Never assumes a non-throwing Binder call succeeded: reads actual task bounds from
     * `dumpsys activity activities` after each bounded strategy and stops immediately once matched.
     */
    private fun applyAndVerifyTaskBounds(
        initialTask: WorkspaceTaskParser.ParsedTask,
        pkg: String,
        targetDisplayId: Int,
        requestedBounds: PixelRect,
        notes: MutableList<String>,
    ): WorkspaceTaskParser.ParsedTask {
        var current = initialTask
        if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
            notes.add("bounds_already_matched")
            return current
        }

        // Strategy 1: WindowContainerTransaction (same native WindowManager path as DeX drag-resize).
        val wctSent = tryApplyWindowContainerTransaction(
            taskId = current.taskId,
            windowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
            bounds = requestedBounds,
            notes = notes,
        )
        if (wctSent) {
            current = awaitBoundsMatchOrSettle(pkg, current, targetDisplayId, requestedBounds, maxWaitMs = 450L)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=wct")
                return current
            }
        }

        // Strategy 2: IActivityTaskManager.resizeTask with RESIZE_MODE_USER_FORCED (3 = PRESERVE_WINDOW | FORCED).
        val userForcedSent = invokeAtmResizeTask(current.taskId, requestedBounds, resizeMode = 3, notes = notes)
        if (userForcedSent) {
            current = awaitBoundsMatchOrSettle(pkg, current, targetDisplayId, requestedBounds, maxWaitMs = 450L)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=atm_user_forced")
                return current
            }
        }

        // Strategy 3: `am task resize` shell command (always tried if bounds still differ, even when Binder did not throw!).
        val amSent = invokeAmTaskResize(current.taskId, requestedBounds, notes = notes)
        if (amSent) {
            current = awaitBoundsMatchOrSettle(pkg, current, targetDisplayId, requestedBounds, maxWaitMs = 450L)
            if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
                notes.add("verified=am_resize")
                return current
            }
        }

        // Strategy 4: One bounded post-trampoline settled retry for system apps (e.g. Samsung Settings
        // trampolining from .Settings -> .homepage.SettingsHomepageActivity and resetting bounds once).
        val beforeSettleBounds = current.bounds
        val beforeComponent = current.component
        sleepQuietly(260L)
        val settled = readTaskSnapshot(pkg, current.taskId, targetDisplayId) ?: current
        current = settled
        if (WorkspaceTaskParser.boundsMatches(requestedBounds, current.bounds)) {
            notes.add("verified=post_settle")
            return current
        }
        val componentChanged = current.component != beforeComponent
        val boundsReverted = beforeSettleBounds != current.bounds
        val boundsNeverMoved = initialTask.bounds == current.bounds
        if (current.displayId == targetDisplayId && current.isLeafStandardTask &&
            (componentChanged || boundsReverted || boundsNeverMoved)
        ) {
            notes.add("retry_settled(compChg=$componentChanged,rev=$boundsReverted)")
            val retried = tryApplyWindowContainerTransaction(
                taskId = current.taskId,
                windowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                bounds = requestedBounds,
                notes = notes,
            ) || invokeAmTaskResize(current.taskId, requestedBounds, notes = notes)
            if (retried) {
                current = awaitBoundsMatchOrSettle(pkg, current, targetDisplayId, requestedBounds, maxWaitMs = 450L)
            }
        }

        if (current.minWidth > 0 || current.minHeight > 0) {
            notes.add("minSize=${current.minWidth}x${current.minHeight}")
        }
        return current
    }

    private fun tryApplyWindowContainerTransaction(
        taskId: Int,
        windowingMode: Int?,
        bounds: PixelRect?,
        notes: MutableList<String>,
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

            val organizer = atm.javaClass.getMethod("getWindowOrganizerController").invoke(atm)
                ?: run {
                    notes.add("wct_no_organizer")
                    return false
                }
            organizer.javaClass.getMethod("applyTransaction", wctClass).invoke(organizer, wct)
            notes.add("wct(#$taskId,m=$windowingMode,${bounds?.toShortString() ?: "noBounds"})")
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

    private fun readTaskSnapshot(
        pkg: String,
        preferredTaskId: Int,
        targetDisplayId: Int,
    ): WorkspaceTaskParser.ParsedTask? {
        val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities").output
        val tasks = WorkspaceTaskParser.parseActiveTasks(dump)
        if (preferredTaskId > 0) {
            val exact = WorkspaceTaskParser.findLeafTaskById(tasks, preferredTaskId)
            if (exact != null && exact.packageName == pkg) return exact
        }
        return WorkspaceTaskParser.findReusableTask(tasks, pkg, targetDisplayId)
    }

    private fun awaitStableTask(
        pkg: String,
        preferredTaskId: Int,
        targetDisplayId: Int,
        maxWaitMs: Long,
    ): WorkspaceTaskParser.ParsedTask? {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var best: WorkspaceTaskParser.ParsedTask? = null
        while (System.nanoTime() < deadline) {
            val found = readTaskSnapshot(pkg, preferredTaskId, targetDisplayId)
            if (found != null) {
                best = found
                if (found.displayId == targetDisplayId && found.visible && !found.isMinimizedDesk) {
                    return found
                }
            }
            sleepQuietly(100L)
        }
        return best
    }

    private fun awaitWindowingMode(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        expectedModeName: String,
        maxWaitMs: Long,
    ): WorkspaceTaskParser.ParsedTask {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var latest = task
        while (System.nanoTime() < deadline) {
            sleepQuietly(100L)
            val snap = readTaskSnapshot(task.packageName, task.taskId, targetDisplayId) ?: continue
            latest = snap
            if (snap.windowingMode.equals(expectedModeName, ignoreCase = true)) {
                return snap
            }
        }
        return latest
    }

    private fun awaitBoundsMatchOrSettle(
        pkg: String,
        beforeTask: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        requestedBounds: PixelRect,
        maxWaitMs: Long,
    ): WorkspaceTaskParser.ParsedTask {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var latest = beforeTask
        while (System.nanoTime() < deadline) {
            sleepQuietly(110L)
            val snap = readTaskSnapshot(pkg, beforeTask.taskId, targetDisplayId) ?: continue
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
