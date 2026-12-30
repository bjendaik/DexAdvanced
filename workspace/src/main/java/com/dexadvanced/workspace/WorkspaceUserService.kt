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
        val notes = mutableListOf<String>()

        // 2. Snapshot current tasks & One UI Desks before launching.
        val beforeDump = runShell(5, "/system/bin/dumpsys", "activity", "activities").output
        val beforeTasks = WorkspaceTaskParser.parseActiveTasks(beforeDump)
        val beforeDesks = WorkspaceTaskParser.parseDesks(beforeDump)
        val targetDeskId = WorkspaceTaskParser.resolveDeskIdForDisplay(beforeDesks, targetDisplayId)
        val existingTask = WorkspaceTaskParser.findReusableTask(beforeTasks, pkg, targetDisplayId)

        var started = false
        var reused = false

        // 3. Reuse existing task when available, or launch cleanly on target display.
        if (existingTask != null) {
            reused = true
            notes.add("reused=#${existingTask.taskId}@d${existingTask.displayId}")
            if (existingTask.displayId != targetDisplayId) {
                val moved = moveExistingTaskToDisplay(existingTask, targetDisplayId, targetDeskId, notes)
                if (moved) {
                    started = true
                } else {
                    // Fallback: re-deliver launcher intent to target display without MULTIPLE_TASK.
                    started = startViaAm(currentUser, targetDisplayId, requestedMode, pkg, cls, reorder = true, notes = notes)
                }
            } else {
                // Already on target display: bring to front / unminimize cleanly.
                val brought = bringTaskToFront(existingTask.taskId, notes)
                if (!brought || existingTask.isMinimizedDesk || !existingTask.visible) {
                    started = startViaAm(currentUser, targetDisplayId, requestedMode, pkg, cls, reorder = true, notes = notes) || brought
                } else {
                    started = true
                }
            }
        } else {
            started = startViaAm(currentUser, targetDisplayId, requestedMode, pkg, cls, reorder = false, notes = notes)
        }

        // 4. Poll for the running task so we can apply exact mode & bounds and verify placement.
        var activeTask = awaitTask(pkg, targetDisplayId, maxWaitMs = 1_500L)
        if (activeTask != null && activeTask.displayId != targetDisplayId && targetDeskId > 0) {
            val movedLate = moveExistingTaskToDisplay(activeTask, targetDisplayId, targetDeskId, notes)
            if (movedLate) {
                sleepQuietly(180L)
                activeTask = awaitTask(pkg, targetDisplayId, maxWaitMs = 600L) ?: activeTask
            }
        }

        // 5. Apply target windowing mode and pixel bounds when supported.
        if (activeTask != null && activeTask.displayId == targetDisplayId) {
            val wantsFreeform = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
            if (wantsFreeform && !activeTask.windowingMode.equals("freeform", ignoreCase = true)) {
                trySetTaskWindowingMode(activeTask.taskId, WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM, notes)
                sleepQuietly(150L)
            } else if (!wantsFreeform && !activeTask.windowingMode.equals("fullscreen", ignoreCase = true)) {
                trySetTaskWindowingMode(activeTask.taskId, WorkspaceLayoutEngine.WINDOWING_MODE_FULLSCREEN, notes)
                sleepQuietly(150L)
            }

            if (wantsFreeform && requestedBounds != null) {
                applyTaskBounds(activeTask.taskId, requestedBounds, notes)
                sleepQuietly(220L)
            }
        }

        // 6. Independent AFTER verification.
        var verifiedTask: WorkspaceTaskParser.ParsedTask? = null
        for (attempt in 0 until 2) {
            val afterDump = runShell(5, "/system/bin/dumpsys", "activity", "activities").output
            val afterTasks = WorkspaceTaskParser.parseActiveTasks(afterDump)
            verifiedTask = WorkspaceTaskParser.findReusableTask(afterTasks, pkg, targetDisplayId)
            if (verifiedTask != null && verifiedTask.displayId == targetDisplayId &&
                (requestedBounds == null || verifiedTask.bounds != null && rectWithinTolerance(requestedBounds, verifiedTask.bounds, WorkspaceTaskParser.BOUNDS_TOLERANCE_PX))
            ) {
                break
            }
            if (attempt == 0) sleepQuietly(160L)
        }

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
            put("detail", notes.joinToString(";").take(320))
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

    private fun moveExistingTaskToDisplay(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        targetDeskId: Int,
        notes: MutableList<String>,
    ): Boolean {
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
                sleepQuietly(140L)
                return true
            }
            notes.add("moveTaskToDesk_err=${cmd.exitCode}")
        }

        // Secondary: IActivityTaskManager.moveRootTaskToDisplay via reflection.
        val atm = getActivityTaskManager()
        if (atm != null) {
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
                sleepQuietly(140L)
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

    private fun applyTaskBounds(taskId: Int, bounds: PixelRect, notes: MutableList<String>): Boolean {
        val rect = Rect(bounds.left, bounds.top, bounds.right, bounds.bottom)
        val atm = getActivityTaskManager()
        if (atm != null) {
            val binderOk = runCatching {
                val method = atm.javaClass.getMethod(
                    "resizeTask",
                    Int::class.javaPrimitiveType,
                    Rect::class.java,
                    Int::class.javaPrimitiveType,
                )
                // RESIZE_MODE_FORCED = 2 (or RESIZE_MODE_USER_FORCED = 3 on newer Android)
                method.invoke(atm, taskId, rect, 2)
                notes.add("atmResize(#$taskId=${bounds.toShortString()})")
                true
            }.getOrElse { err ->
                notes.add("atmResize_err=${err.javaClass.simpleName}")
                false
            }
            if (binderOk) return true
        }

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

    private fun awaitTask(pkg: String, preferredDisplayId: Int, maxWaitMs: Long): WorkspaceTaskParser.ParsedTask? {
        val deadline = System.nanoTime() + maxWaitMs * 1_000_000L
        var best: WorkspaceTaskParser.ParsedTask? = null
        while (System.nanoTime() < deadline) {
            val dump = runShell(4, "/system/bin/dumpsys", "activity", "activities").output
            val tasks = WorkspaceTaskParser.parseActiveTasks(dump)
            val found = WorkspaceTaskParser.findReusableTask(tasks, pkg, preferredDisplayId)
            if (found != null) {
                best = found
                if (found.displayId == preferredDisplayId) return found
            }
            sleepQuietly(120L)
        }
        return best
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

    private fun readResizeableHint(ai: android.content.pm.ActivityInfo): Boolean = runCatching {
        val field = ai.javaClass.getField("resizeMode")
        val mode = field.getInt(ai)
        // RESIZE_MODE_UNRESIZEABLE == 0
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
