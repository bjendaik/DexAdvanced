package com.dexadvanced.workspace

import java.util.Locale
import java.util.regex.Pattern

/**
 * Pure parsers for Android 12-17 / Samsung One UI `dumpsys activity activities` and
 * `dumpsys window displays`, plus honest post-launch task outcome classification.
 */
object WorkspaceTaskParser {
    private val DISPLAY_HEADER = Pattern.compile("^Display(?:\\s+#|:\\s*mDisplayId=)(\\d+)\\b")
    private val NON_HIERARCHY_SECTION = Pattern.compile(
        "^(?:Resumed activities|Recent tasks|Last reported|VisibleActivityProcess|KeyguardController|LockTaskController|ACTIVITY MANAGER RECENT TASKS|DesktopUserRepositories|RootTaskDesksOrganizer|TaskOrganizer)",
        Pattern.CASE_INSENSITIVE,
    )
    private val DESK_ORGANIZER_SECTION = Pattern.compile(
        "^(?:DesktopUserRepositories|RootTaskDesksOrganizer)\\b",
        Pattern.CASE_INSENSITIVE,
    )
    private val TASK_HEADER = Pattern.compile("Task\\{[0-9a-fA-F]+\\s+#(\\d+)\\s+(.*)")
    private val CHILD_RECORD_HEADER = Pattern.compile("^(?:\\*\\s*)?(?:TaskFragment|ActivityRecord)\\{")
    private val REAL_ACTIVITY_PATTERN = Pattern.compile("\\brealActivity=([A-Za-z0-9._$]+/[A-Za-z0-9._$]+)")
    private val TOP_ACTIVITY_PATTERN = Pattern.compile("\\b(?:topActivity|mActivityComponent)=([A-Za-z0-9._$]+/[A-Za-z0-9._$]+)")
    private val ORIG_ACTIVITY_PATTERN = Pattern.compile("\\borigActivity=([A-Za-z0-9._$]+/[A-Za-z0-9._$]+)")
    private val AFFINITY_PATTERN = Pattern.compile("\\bA=(?:\\d+:)?([A-Za-z0-9._/-]+)")
    private val ACTIVITY_RECORD_COMP_PATTERN = Pattern.compile("(?:\\bu\\d+\\s+|\\{[0-9a-zA-Z]+\\s+)([A-Za-z0-9._]+/[A-Za-z0-9._$]+)")
    private val NAME_PATTERN = Pattern.compile("name=([^\\s}]+)")
    private val TYPE_PATTERN = Pattern.compile("type=([a-zA-Z0-9_]+)")
    private val MODE_PATTERN = Pattern.compile("(?:mode|windowingMode)=([a-zA-Z0-9_]+)")
    private val BOUNDS_PATTERN = Pattern.compile("(?<![A-Za-z])(?:mBounds|bounds)=Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)")
    private val ROOT_TASK_ID_PATTERN = Pattern.compile("rootTaskId=(\\d+)")
    private val TASK_DISPLAY_ID_PATTERN = Pattern.compile("\\bm?DisplayId\\s*[=:]\\s*(\\d+)\\b", Pattern.CASE_INSENSITIVE)
    private val VISIBLE_PATTERN = Pattern.compile("\\bvisible=(true|false)\\b")
    private val VISIBLE_REQ_PATTERN = Pattern.compile("\\bvisibleRequested=(true|false)\\b")
    private val MAXIMIZED_PATTERN = Pattern.compile("\\b(?:isMaximized|maximized)=(true|false)\\b", Pattern.CASE_INSENSITIVE)
    private val IS_LEAF_PATTERN = Pattern.compile("isLeafTask=(true|false)")
    private val RESIZE_MODE_PATTERN = Pattern.compile("mResizeMode=([A-Z0-9_]+)|resizeMode=([A-Z0-9_]+)")
    private val MIN_WIDTH_PATTERN = Pattern.compile("\\bm?MinWidth=(-?\\d+)\\b", Pattern.CASE_INSENSITIVE)
    private val MIN_HEIGHT_PATTERN = Pattern.compile("\\bm?MinHeight=(-?\\d+)\\b", Pattern.CASE_INSENSITIVE)
    private val EXPLICIT_DESK_ID_PATTERN = Pattern.compile("\\b(?:activeDeskId|deskId)\\s*[=:]\\s*(\\d+)\\b", Pattern.CASE_INSENSITIVE)
    private val DESK_NAME_PATTERN = Pattern.compile("^(?:desk(?:[_#-]?\\d+)?|desktop(?:desk)?)$", Pattern.CASE_INSENSITIVE)
    private val DESK_ROOT_FLAG_PATTERN = Pattern.compile("\\b(?:m?isDeskRoot|isDesk)\\s*=\\s*true\\b", Pattern.CASE_INSENSITIVE)
    private val DESK_MINIMIZED_FLAG_PATTERN = Pattern.compile("\\b(?:minimizeddesk|isMinimizedDesk\\s*=\\s*true)\\b", Pattern.CASE_INSENSITIVE)
    private val DESK_ORGANIZER_ENTRY = Pattern.compile("\\bDesk\\s*[#=:]\\s*(\\d+)\\b", Pattern.CASE_INSENSITIVE)

    // dumpsys window displays patterns
    private val WINDOW_DISPLAY_HEADER = Pattern.compile("^DISPLAY CONTENTS.*|^Display: mDisplayId=(\\d+)")
    private val DISPLAY_APP_SIZE = Pattern.compile("\\bapp=(\\d+)x(\\d+)\\b")
    private val DISPLAY_CUR_SIZE = Pattern.compile("\\bcur=(\\d+)x(\\d+)\\b")
    private val DISPLAY_FRAMES_SIZE = Pattern.compile("DisplayFrames\\s+w=(\\d+)\\s+h=(\\d+)")
    private val INSET_SOURCE_FRAME = Pattern.compile(
        "InsetsSource\\{[^}]*type=(statusBars|navigationBars|taskbar|extraNavigationBar|captionBar)[^}]*frame=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\][^}]*visible=(true|false)",
        Pattern.CASE_INSENSITIVE,
    )

    // dumpsys window windows / displays patterns (read-only WindowManager state; sanitized titles only)
    private val WINDOW_ENTRY_HEADER = Pattern.compile("^Window\\s+#\\d+\\s+Window\\{[0-9a-fA-F]+\\s+u\\d+\\s+([^}]+)\\}")
    private val WINDOW_DISPLAY_ID = Pattern.compile("\\bmDisplayId\\s*=\\s*(\\d+)\\b")
    private val WINDOW_TASK_ID = Pattern.compile("\\b(?:taskId\\s*=\\s*|mTaskId\\s*=\\s*|\\bt)(\\d+)\\b")
    private val WINDOW_FRAME = Pattern.compile("\\b(?:mFrame|frame)=\\[(-?\\d+),(-?\\d+)\\]\\[(-?\\d+),(-?\\d+)\\]")
    private val WINDOW_DRAW_STATE = Pattern.compile("\\bmDrawState=([A-Z_]+)")
    private val WINDOW_HAS_SURFACE = Pattern.compile("\\bmHasSurface=(true|false)")
    private val WINDOW_READY_FOR_DISPLAY = Pattern.compile("\\bisReadyForDisplay\\(\\)=(true|false)")
    private val WINDOW_LAST_HIDDEN = Pattern.compile("\\bmLastHidden=(true|false)")
    private val WINDOW_ANIMATING_EXIT = Pattern.compile("\\bmAnimatingExit=(true|false)")
    private val WINDOW_SYNC_STATE = Pattern.compile("\\bmSyncState=([A-Z0-9_]+)")
    private val WINDOW_CURRENT_FOCUS = Pattern.compile("mCurrentFocus=Window\\{[^\\s]+\\s+u\\d+\\s+([^}]+)\\}")
    private val WINDOW_FOCUSED_WINDOW = Pattern.compile("mFocusedWindow=Window\\{[^\\s]+\\s+u\\d+\\s+([^}]+)\\}")
    private val WINDOW_FOCUSED_APP = Pattern.compile("mFocusedApp=ActivityRecord\\{[^\\s]+\\s+u\\d+\\s+([A-Za-z0-9._$]+/[A-Za-z0-9._$]+)")
    private val WINDOW_APP_TRANSITION_STATE = Pattern.compile("\\bmAppTransitionState=([A-Z_]+)")
    private val WINDOW_IN_TRANSITION = Pattern.compile("\\b(?:inTransition|isAnimating|mTransitionRunning)=(true|false)\\b", Pattern.CASE_INSENSITIVE)
    private val SANITIZE_COMPONENT_PATTERN = Pattern.compile("^([A-Za-z][A-Za-z0-9._$]*(?:/[A-Za-z0-9._$]+)?)")

    const val BOUNDS_TOLERANCE_PX = 56
    const val WINDOW_FRAME_SIDE_TOLERANCE_PX = 72
    const val WINDOW_FRAME_TOP_INSET_MAX_PX = 148
    const val WINDOW_FRAME_TOP_EXPAND_MAX_PX = 24

    data class ParsedTask(
        val taskId: Int,
        val displayId: Int,
        val rootTaskId: Int,
        val packageName: String,
        val className: String,
        val component: String,
        val type: String,
        val windowingMode: String,
        val bounds: PixelRect?,
        val visible: Boolean,
        val resizeMode: String,
        val isDeskOrContainer: Boolean,
        val isMinimizedDesk: Boolean,
        val isLeafTask: Boolean = true,
        val minWidth: Int = -1,
        val minHeight: Int = -1,
        val affinityPackage: String = "",
        val activityPackages: Set<String> = emptySet(),
        val activityComponents: Set<String> = emptySet(),
        val visibleRequested: Boolean = false,
        val isMaximized: Boolean = false,
    ) {
        /** Active leaf standard user task (excludes containers and MinimizedDesk). */
        val isStandardUserTask: Boolean
            get() = isLeafStandardTask && !isMinimizedDesk

        /** Any leaf standard user task, including tasks currently inside MinimizedDesk. */
        val isLeafStandardTask: Boolean
            get() {
                if (!isLeafTask || isDeskOrContainer) return false
                val lowerType = type.lowercase(Locale.ROOT)
                if (lowerType == "home" || lowerType == "recents" || lowerType == "dream" || lowerType == "assistant") {
                    return false
                }
                val standardType = lowerType == "standard" || lowerType == "unknown" || lowerType == "undefined"
                return standardType && (packageName.isNotEmpty() || activityPackages.isNotEmpty())
            }

        /** True if this task belongs to [targetPackage] by realActivity, child ActivityRecord, or affinity. */
        fun matchesApp(targetPackage: String): Boolean {
            if (targetPackage.isBlank()) return false
            if (packageName == targetPackage) return true
            if (targetPackage in activityPackages) return true
            if (affinityPackage == targetPackage) return true
            return false
        }

        /** True if this task explicitly hosts [targetPackage]/[targetClass] (normalized). */
        fun matchesComponent(targetPackage: String, targetClass: String): Boolean {
            if (targetPackage.isBlank() || targetClass.isBlank()) return false
            if (packageName == targetPackage && className == targetClass) return true
            val normalizedTarget = "$targetPackage/$targetClass"
            return activityComponents.any { comp ->
                val (p, c) = splitComponent(comp)
                p == targetPackage && c == targetClass
            } || component == normalizedTarget
        }
    }

    data class ParsedDesk(
        val displayId: Int,
        val deskId: Int,
        val visible: Boolean,
        val visibleRequested: Boolean,
        val windowingMode: String,
    )

    data class ParsedWorkArea(
        val displayId: Int,
        val fullWidth: Int,
        val fullHeight: Int,
        val workArea: PixelRect,
        val source: String,
    )

    data class PlacementClassification(
        val outcome: AppLaunchOutcome,
        val reason: String,
    )

    data class DeskParseResult(
        val desks: List<ParsedDesk>,
        val source: String,
        val displayDeskCount: Int,
        val ambiguous: Boolean,
    )

    data class ParsedWindowState(
        val displayId: Int,
        val taskId: Int,
        val component: String,
        val packageName: String,
        val frame: PixelRect?,
        val focused: Boolean,
        val hasSurface: Boolean? = null,
        val drawState: String = "",
        val readyForDisplay: Boolean? = null,
        val lastHidden: Boolean? = null,
        val animatingExit: Boolean = false,
        val syncWaiting: Boolean = false,
    )

    data class ParsedWindowSnapshot(
        val readable: Boolean,
        val focusedByDisplay: Map<Int, String> = emptyMap(),
        val transitionActiveByDisplay: Map<Int, Boolean> = emptyMap(),
        val windows: List<ParsedWindowState> = emptyList(),
    )

    data class WindowFrameEvaluation(
        val status: String,
        val offsetX: Int = 0,
        val offsetY: Int = 0,
    )

    fun parseActiveTasks(dumpsysOutput: String): List<ParsedTask> {
        if (dumpsysOutput.isBlank()) return emptyList()
        val byId = LinkedHashMap<Int, ParsedTask>()
        val minimizedDeskIds = HashSet<Int>()

        var currentDisplay = -1
        var curTaskDisplay = -1
        var taskId = -1
        var rootTaskId = -1
        var realComponent = ""
        var topComponent = ""
        var origComponent = ""
        var childComponents = LinkedHashSet<String>()
        var affinityRaw = ""
        var type = "unknown"
        var mode = "unknown"
        var bounds: PixelRect? = null
        var visible = false
        var visibleSeen = false
        var visibleRequested = false
        var isMaximized = false
        var resizeMode = ""
        var hasDeskHint = false
        var isMinimizedDesk = false
        var leafTaskFlag = true
        var seenLeafFlag = false
        var inChildRecord = false
        var minWidth = -1
        var minHeight = -1

        fun resetTaskVars() {
            taskId = -1
            curTaskDisplay = -1
            rootTaskId = -1
            realComponent = ""
            topComponent = ""
            origComponent = ""
            childComponents = LinkedHashSet()
            affinityRaw = ""
            type = "unknown"
            mode = "unknown"
            bounds = null
            visible = false
            visibleSeen = false
            visibleRequested = false
            isMaximized = false
            resizeMode = ""
            hasDeskHint = false
            isMinimizedDesk = false
            leafTaskFlag = true
            seenLeafFlag = false
            inChildRecord = false
            minWidth = -1
            minHeight = -1
        }

        fun flush() {
            val resolvedDisplay = if (curTaskDisplay >= 0) curTaskDisplay else currentDisplay
            if (taskId <= 0 || resolvedDisplay < 0) return
            if (isMinimizedDesk) {
                minimizedDeskIds.add(taskId)
            }
            val lowerType = type.lowercase(Locale.ROOT)
            if (lowerType == "home" || lowerType == "recents" || lowerType == "dream" || lowerType == "assistant") return
            val isContainer = hasDeskHint || (seenLeafFlag && !leafTaskFlag)

            val allComps = LinkedHashSet<String>()
            if (realComponent.isNotEmpty()) allComps.add(realComponent)
            if (topComponent.isNotEmpty()) allComps.add(topComponent)
            allComps.addAll(childComponents)
            if (origComponent.isNotEmpty()) allComps.add(origComponent)

            val primaryComponent = realComponent
                .ifEmpty { topComponent }
                .ifEmpty { childComponents.firstOrNull().orEmpty() }
                .ifEmpty { origComponent }
                .ifEmpty { affinityRaw }

            if (primaryComponent.isEmpty() && !isContainer) return

            val (pkg, cls) = splitComponent(primaryComponent)
            val (affPkg, _) = splitComponent(affinityRaw)
            val pkgs = LinkedHashSet<String>()
            if (pkg.isNotEmpty()) pkgs.add(pkg)
            allComps.forEach { comp ->
                val (p, _) = splitComponent(comp)
                if (p.isNotEmpty()) pkgs.add(p)
            }
            if (affPkg.isNotEmpty() && affPkg.contains('.')) pkgs.add(affPkg)

            val existing = byId[taskId]
            if (existing != null && existing.bounds != null && bounds == null) return
            byId[taskId] = ParsedTask(
                taskId = taskId,
                displayId = resolvedDisplay,
                rootTaskId = rootTaskId,
                packageName = pkg,
                className = cls,
                component = primaryComponent,
                type = type,
                windowingMode = mode,
                bounds = bounds,
                visible = visible,
                resizeMode = resizeMode,
                isDeskOrContainer = isContainer,
                isMinimizedDesk = isMinimizedDesk || (rootTaskId in minimizedDeskIds),
                isLeafTask = !isContainer && leafTaskFlag,
                minWidth = minWidth,
                minHeight = minHeight,
                affinityPackage = affPkg,
                activityPackages = pkgs,
                activityComponents = allComps,
                visibleRequested = visibleRequested,
                isMaximized = isMaximized,
            )
        }

        for (raw in dumpsysOutput.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (NON_HIERARCHY_SECTION.matcher(line).find()) {
                flush()
                resetTaskVars()
                currentDisplay = -1
                continue
            }

            val dm = DISPLAY_HEADER.matcher(line)
            if (dm.find()) {
                flush()
                resetTaskVars()
                currentDisplay = dm.group(1)?.toIntOrNull() ?: -1
                continue
            }

            val tm = TASK_HEADER.matcher(line)
            if (tm.find() && (line.startsWith("* Task{") || line.startsWith("Task{"))) {
                flush()
                resetTaskVars()
                taskId = tm.group(1)?.toIntOrNull() ?: -1
                val rest = tm.group(2).orEmpty()
                curTaskDisplay = extractInt(TASK_DISPLAY_ID_PATTERN, rest, -1)
                rootTaskId = extractInt(ROOT_TASK_ID_PATTERN, rest, taskId)
                realComponent = extractString(REAL_ACTIVITY_PATTERN, rest)
                topComponent = extractString(TOP_ACTIVITY_PATTERN, rest)
                origComponent = extractString(ORIG_ACTIVITY_PATTERN, rest)
                affinityRaw = extractString(AFFINITY_PATTERN, rest)
                type = extractString(TYPE_PATTERN, rest).ifEmpty { "unknown" }
                mode = extractString(MODE_PATTERN, rest).ifEmpty { "unknown" }
                bounds = extractBounds(rest)
                resizeMode = extractResizeMode(rest)
                minWidth = extractInt(MIN_WIDTH_PATTERN, rest, -1)
                minHeight = extractInt(MIN_HEIGHT_PATTERN, rest, -1)
                val visStr = extractString(VISIBLE_PATTERN, rest)
                visibleSeen = visStr.isNotEmpty()
                visible = visStr.equals("true", ignoreCase = true)
                visibleRequested = extractString(VISIBLE_REQ_PATTERN, rest).equals("true", ignoreCase = true)
                isMaximized = extractString(MAXIMIZED_PATTERN, rest).equals("true", ignoreCase = true)
                val leafStr = extractString(IS_LEAF_PATTERN, rest)
                seenLeafFlag = leafStr.isNotEmpty()
                leafTaskFlag = if (seenLeafFlag) leafStr.equals("true", ignoreCase = true) else true
                inChildRecord = false
                val name = extractString(NAME_PATTERN, rest)
                val lowerRest = rest.lowercase(Locale.ROOT)
                isMinimizedDesk = name.equals("minimizeddesk", ignoreCase = true) ||
                    DESK_MINIMIZED_FLAG_PATTERN.matcher(rest).find()
                hasDeskHint = !isMinimizedDesk && (
                    DESK_NAME_PATTERN.matcher(name).matches() ||
                        DESK_ROOT_FLAG_PATTERN.matcher(rest).find() ||
                        lowerRest.contains("stage")
                    )
                if (isMinimizedDesk && taskId > 0) minimizedDeskIds.add(taskId)
                continue
            }

            if (taskId <= 0) continue

            // Entering a child TaskFragment (e.g. Samsung Settings split-pane) or ActivityRecord:
            // never let child bounds/mode/visibility overwrite the parent leaf Task's properties.
            // Only extract real activity components so affinity mismatches / aliases still resolve.
            if (CHILD_RECORD_HEADER.matcher(line).find()) {
                inChildRecord = true
                extractActivityRecordComponent(line)?.let { childComponents.add(it) }
                val rc = extractString(REAL_ACTIVITY_PATTERN, line)
                if (rc.isNotEmpty()) childComponents.add(rc)
                val tc = extractString(TOP_ACTIVITY_PATTERN, line)
                if (tc.isNotEmpty()) childComponents.add(tc)
                continue
            }

            if (inChildRecord) {
                val rc = extractString(REAL_ACTIVITY_PATTERN, line)
                if (rc.isNotEmpty()) childComponents.add(rc)
                val tc = extractString(TOP_ACTIVITY_PATTERN, line)
                if (tc.isNotEmpty()) childComponents.add(tc)
                continue
            }

            if (curTaskDisplay < 0) {
                val attrDisp = extractInt(TASK_DISPLAY_ID_PATTERN, line, -1)
                if (attrDisp >= 0) curTaskDisplay = attrDisp
            }
            if (bounds == null) bounds = extractBounds(line)
            if (realComponent.isEmpty()) {
                val rc = extractString(REAL_ACTIVITY_PATTERN, line)
                if (rc.isNotEmpty()) realComponent = rc
            }
            if (topComponent.isEmpty()) {
                val tc = extractString(TOP_ACTIVITY_PATTERN, line)
                if (tc.isNotEmpty()) topComponent = tc
            }
            if (origComponent.isEmpty()) {
                val oc = extractString(ORIG_ACTIVITY_PATTERN, line)
                if (oc.isNotEmpty()) origComponent = oc
            }
            if (affinityRaw.isEmpty()) {
                val af = extractString(AFFINITY_PATTERN, line)
                if (af.isNotEmpty()) affinityRaw = af
            }
            if (mode == "unknown") {
                val m = extractString(MODE_PATTERN, line)
                if (m.isNotEmpty()) mode = m
            }
            if (resizeMode.isEmpty()) resizeMode = extractResizeMode(line)
            if (minWidth < 0) minWidth = extractInt(MIN_WIDTH_PATTERN, line, -1)
            if (minHeight < 0) minHeight = extractInt(MIN_HEIGHT_PATTERN, line, -1)
            if (!visibleSeen) {
                val visStr = extractString(VISIBLE_PATTERN, line)
                if (visStr.isNotEmpty()) {
                    visibleSeen = true
                    visible = visStr.equals("true", ignoreCase = true)
                }
            }
            if (!visibleRequested && extractString(VISIBLE_REQ_PATTERN, line).equals("true", ignoreCase = true)) {
                visibleRequested = true
            }
            if (!isMaximized && extractString(MAXIMIZED_PATTERN, line).equals("true", ignoreCase = true)) {
                isMaximized = true
            }
            if (rootTaskId == taskId) {
                val r = extractInt(ROOT_TASK_ID_PATTERN, line, taskId)
                if (r > 0) rootTaskId = r
            }
            if (!seenLeafFlag) {
                val leafStr = extractString(IS_LEAF_PATTERN, line)
                if (leafStr.isNotEmpty()) {
                    seenLeafFlag = true
                    leafTaskFlag = leafStr.equals("true", ignoreCase = true)
                }
            }
            val lowerLine = line.lowercase(Locale.ROOT)
            if (DESK_ROOT_FLAG_PATTERN.matcher(line).find() || lowerLine.contains("haschildtasks=true")) {
                hasDeskHint = true
            }
            if (DESK_MINIMIZED_FLAG_PATTERN.matcher(line).find()) {
                isMinimizedDesk = true
                minimizedDeskIds.add(taskId)
            }
        }
        flush()

        return byId.values.map { task ->
            if (!task.isMinimizedDesk && task.rootTaskId in minimizedDeskIds) {
                task.copy(isMinimizedDesk = true)
            } else {
                task
            }
        }
    }

    /** Parses real One UI Desktop Desk containers (never MinimizedDesk) per display. */
    fun parseDesks(dumpsysOutput: String): List<ParsedDesk> =
        parseDesksDetailed(dumpsysOutput, targetDisplayId = -1).desks

    /**
     * Parses explicit One UI / Android DesktopMode Desk definitions with source metadata.
     * Supports task-hierarchy containers (`name=Desk...`, `isDeskRoot=true`, `mIsDeskRoot=true`,
     * `isDesk=true`) and explicit `RootTaskDesksOrganizer` / `DesktopUserRepositories` entries.
     * Never infers a Desk ID from a single leaf app task's `rootTaskId`, and excludes `MinimizedDesk`.
     */
    fun parseDesksDetailed(dumpsysOutput: String, targetDisplayId: Int): DeskParseResult {
        if (dumpsysOutput.isBlank()) {
            return DeskParseResult(emptyList(), source = "none", displayDeskCount = 0, ambiguous = false)
        }
        val hierarchyDesks = LinkedHashMap<Int, ParsedDesk>()
        val organizerDesks = LinkedHashMap<Int, ParsedDesk>()

        var currentDisplay = -1
        var curTaskDisplay = -1
        var curTaskId = -1
        var curRootTaskId = -1
        var curName = ""
        var curType = ""
        var curMode = "unknown"
        var curVisible = false
        var curVisibleSeen = false
        var curVisibleReq = false
        var curIsDesk = false
        var curMinimized = false
        var curDeskRootFlag = false

        var inOrganizerSection = false
        var orgDisplayId = -1
        var orgActiveDeskId = -1

        fun flushHierarchy() {
            val disp = if (curTaskDisplay >= 0) curTaskDisplay else currentDisplay
            if (curTaskId <= 0 || disp < 0 || curMinimized) return
            val lowerType = curType.lowercase(Locale.ROOT)
            if (lowerType == "home" || lowerType == "recents" || lowerType == "dream") return
            if (!curIsDesk && !curDeskRootFlag) return
            if (curRootTaskId > 0 && curRootTaskId != curTaskId && !curDeskRootFlag) return
            hierarchyDesks[curTaskId] = ParsedDesk(
                displayId = disp,
                deskId = curTaskId,
                visible = curVisible,
                visibleRequested = curVisibleReq,
                windowingMode = curMode,
            )
        }

        for (raw in dumpsysOutput.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            if (DESK_ORGANIZER_SECTION.matcher(line).find()) {
                flushHierarchy()
                curTaskId = -1
                curTaskDisplay = -1
                currentDisplay = -1
                inOrganizerSection = true
                orgDisplayId = -1
                orgActiveDeskId = -1
                continue
            }

            if (inOrganizerSection) {
                val lowerOrg = line.lowercase(Locale.ROOT)
                // Exit organizer section when a completely unrelated top-level dumpsys header begins.
                if (DISPLAY_HEADER.matcher(line).find() ||
                    line.startsWith("ACTIVITY MANAGER ") ||
                    line.startsWith("Resumed activities") ||
                    line.startsWith("Recent tasks") ||
                    line.startsWith("KeyguardController") ||
                    line.startsWith("LockTaskController")
                ) {
                    inOrganizerSection = false
                    orgDisplayId = -1
                    orgActiveDeskId = -1
                    // Fall through to let DISPLAY_HEADER be processed normally if present.
                } else {
                    val dId = extractInt(TASK_DISPLAY_ID_PATTERN, line, -1)
                    if (dId >= 0) orgDisplayId = dId
                    if (lowerOrg.contains("minimizeddesk")) continue

                    val explicitDesk = extractInt(EXPLICIT_DESK_ID_PATTERN, line, -1)
                    val deskHeaderId = if (explicitDesk > 0) explicitDesk else extractInt(DESK_ORGANIZER_ENTRY, line, -1)
                    val isActiveLine = lowerOrg.contains("activedeskid") || lowerOrg.contains("active=true") || lowerOrg.contains("visible=true")
                    if (isActiveLine && explicitDesk > 0) {
                        orgActiveDeskId = explicitDesk
                    }
                    if (deskHeaderId > 0 && orgDisplayId >= 0) {
                        val existing = organizerDesks[deskHeaderId]
                        val visible = isActiveLine || deskHeaderId == orgActiveDeskId || existing?.visible == true
                        organizerDesks[deskHeaderId] = ParsedDesk(
                            displayId = orgDisplayId,
                            deskId = deskHeaderId,
                            visible = visible,
                            visibleRequested = visible || existing?.visibleRequested == true,
                            windowingMode = existing?.windowingMode ?: "freeform",
                        )
                    }
                    continue
                }
            }

            if (NON_HIERARCHY_SECTION.matcher(line).find()) {
                flushHierarchy()
                curTaskId = -1
                curTaskDisplay = -1
                currentDisplay = -1
                continue
            }
            val dm = DISPLAY_HEADER.matcher(line)
            if (dm.find()) {
                flushHierarchy()
                curTaskId = -1
                curTaskDisplay = -1
                currentDisplay = dm.group(1)?.toIntOrNull() ?: -1
                continue
            }
            val tm = TASK_HEADER.matcher(line)
            if (tm.find() && (line.startsWith("* Task{") || line.startsWith("Task{"))) {
                flushHierarchy()
                curTaskId = tm.group(1)?.toIntOrNull() ?: -1
                val rest = tm.group(2).orEmpty()
                curTaskDisplay = extractInt(TASK_DISPLAY_ID_PATTERN, rest, -1)
                curRootTaskId = extractInt(ROOT_TASK_ID_PATTERN, rest, curTaskId)
                curName = extractString(NAME_PATTERN, rest)
                curType = extractString(TYPE_PATTERN, rest)
                curMode = extractString(MODE_PATTERN, rest).ifEmpty { "unknown" }
                val visStr = extractString(VISIBLE_PATTERN, rest)
                curVisibleSeen = visStr.isNotEmpty()
                curVisible = visStr.equals("true", ignoreCase = true)
                curVisibleReq = extractString(VISIBLE_REQ_PATTERN, rest).equals("true", ignoreCase = true)
                curMinimized = curName.equals("minimizeddesk", ignoreCase = true) ||
                    DESK_MINIMIZED_FLAG_PATTERN.matcher(rest).find()
                curIsDesk = !curMinimized && DESK_NAME_PATTERN.matcher(curName).matches()
                curDeskRootFlag = !curMinimized && DESK_ROOT_FLAG_PATTERN.matcher(rest).find()
                continue
            }
            if (curTaskId <= 0) continue
            if (curTaskDisplay < 0) {
                val attrDisp = extractInt(TASK_DISPLAY_ID_PATTERN, line, -1)
                if (attrDisp >= 0) curTaskDisplay = attrDisp
            }
            if (!curVisibleSeen) {
                val visStr = extractString(VISIBLE_PATTERN, line)
                if (visStr.isNotEmpty()) {
                    curVisibleSeen = true
                    curVisible = visStr.equals("true", ignoreCase = true)
                }
            }
            if (!curVisibleReq) {
                val reqStr = extractString(VISIBLE_REQ_PATTERN, line)
                if (reqStr.equals("true", ignoreCase = true)) curVisibleReq = true
            }
            if (DESK_ROOT_FLAG_PATTERN.matcher(line).find()) curDeskRootFlag = true
            if (DESK_MINIMIZED_FLAG_PATTERN.matcher(line).find()) {
                curMinimized = true
                curIsDesk = false
                curDeskRootFlag = false
            }
        }
        flushHierarchy()

        // Prefer explicit task-hierarchy desks; supplement with organizer entries not already present.
        val merged = LinkedHashMap<Int, ParsedDesk>()
        merged.putAll(hierarchyDesks)
        var usedOrganizer = false
        for ((id, d) in organizerDesks) {
            if (!merged.containsKey(id)) {
                merged[id] = d
                usedOrganizer = true
            }
        }
        val list = merged.values.toList()
        val matching = if (targetDisplayId >= 0) list.filter { it.displayId == targetDisplayId } else list
        val source = when {
            hierarchyDesks.isNotEmpty() && usedOrganizer -> "hierarchy+organizer"
            hierarchyDesks.isNotEmpty() -> "task_hierarchy"
            usedOrganizer -> "desk_organizer"
            else -> "none"
        }
        val visibleCount = matching.count { it.visible || it.visibleRequested }
        val ambiguous = matching.size > 1 && visibleCount != 1
        return DeskParseResult(
            desks = list,
            source = source,
            displayDeskCount = matching.size,
            ambiguous = ambiguous,
        )
    }

    /** Picks the unambiguous active/preferred Desk ID on [targetDisplayId], or -1 if none. */
    fun resolveDeskIdForDisplay(desks: List<ParsedDesk>, targetDisplayId: Int): Int {
        val candidates = desks.filter { it.displayId == targetDisplayId }
        if (candidates.isEmpty()) return -1
        if (candidates.size == 1) return candidates.first().deskId
        val visible = candidates.filter { it.visible || it.visibleRequested }
        if (visible.size == 1) return visible.first().deskId
        return visible.firstOrNull()?.deskId ?: candidates.first().deskId
    }

    /**
     * Parses the explicit `MinimizedDesk` container ID on [targetDisplayId] (if exposed by One UI),
     * or returns `-1`. Never infers or hardcodes an ID and never alters active Desk detection.
     */
    fun parseMinimizedDeskIdForDisplay(dumpsysOutput: String, targetDisplayId: Int): Int {
        if (dumpsysOutput.isBlank() || targetDisplayId < 0) return -1
        var currentDisplay = -1
        var curTaskId = -1
        var curTaskDisplay = -1
        var curIsMinimizedDesk = false
        var curIsContainer = false

        fun flush(): Int? {
            val disp = if (curTaskDisplay >= 0) curTaskDisplay else currentDisplay
            return if (curTaskId > 0 && disp == targetDisplayId && curIsMinimizedDesk && curIsContainer) {
                curTaskId
            } else {
                null
            }
        }

        for (raw in dumpsysOutput.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (NON_HIERARCHY_SECTION.matcher(line).find()) {
                flush()?.let { return it }
                curTaskId = -1
                curTaskDisplay = -1
                curIsMinimizedDesk = false
                curIsContainer = false
                currentDisplay = -1
                continue
            }
            val dm = DISPLAY_HEADER.matcher(line)
            if (dm.find()) {
                flush()?.let { return it }
                curTaskId = -1
                curTaskDisplay = -1
                curIsMinimizedDesk = false
                curIsContainer = false
                currentDisplay = dm.group(1)?.toIntOrNull() ?: -1
                continue
            }
            val tm = TASK_HEADER.matcher(line)
            if (tm.find() && (line.startsWith("* Task{") || line.startsWith("Task{"))) {
                flush()?.let { return it }
                curTaskId = tm.group(1)?.toIntOrNull() ?: -1
                val rest = tm.group(2).orEmpty()
                curTaskDisplay = extractInt(TASK_DISPLAY_ID_PATTERN, rest, -1)
                val name = extractString(NAME_PATTERN, rest)
                val type = extractString(TYPE_PATTERN, rest).lowercase(Locale.ROOT)
                curIsMinimizedDesk = name.equals("minimizeddesk", ignoreCase = true) ||
                    DESK_MINIMIZED_FLAG_PATTERN.matcher(rest).find()
                curIsContainer = name.equals("minimizeddesk", ignoreCase = true) ||
                    type == "undefined" ||
                    rest.lowercase(Locale.ROOT).contains("isdesktask=false")
                continue
            }
            if (curTaskId <= 0) continue
            if (curTaskDisplay < 0) {
                val attrDisp = extractInt(TASK_DISPLAY_ID_PATTERN, line, -1)
                if (attrDisp >= 0) curTaskDisplay = attrDisp
            }
            if (DESK_MINIMIZED_FLAG_PATTERN.matcher(line).find()) {
                curIsMinimizedDesk = true
            }
        }
        return flush() ?: -1
    }

    /**
     * Parses read-only WindowManager state from `dumpsys window windows` (and optionally
     * `dumpsys window displays`) to inspect actual window frames, focus, and transition flags.
     * Sanitizes all window titles to package/component identifiers only — never logs private text.
     */
    fun parseWindowSnapshot(dumpsysWindowOutput: String): ParsedWindowSnapshot {
        if (dumpsysWindowOutput.isBlank()) {
            return ParsedWindowSnapshot(readable = false)
        }
        val focusedByDisplay = LinkedHashMap<Int, String>()
        val focusedRawByDisplay = LinkedHashMap<Int, String>()
        val transitionActiveByDisplay = LinkedHashMap<Int, Boolean>()
        val windows = mutableListOf<ParsedWindowState>()

        var currentSectionDisplay = -1
        var curWinTitleRaw = ""
        var curWinComponent = ""
        var curWinPkg = ""
        var curWinDisplay = -1
        var curWinTaskId = -1
        var curWinFrame: PixelRect? = null
        var curHasSurface: Boolean? = null
        var curDrawState = ""
        var curReady: Boolean? = null
        var curLastHidden: Boolean? = null
        var curAnimatingExit = false
        var curSyncWaiting = false

        fun flushWindow() {
            if (curWinComponent.isEmpty() || curWinDisplay < 0) return
            val focusedTitle = focusedRawByDisplay[curWinDisplay]
            val focusedComp = focusedByDisplay[curWinDisplay]
            val isFocused = when {
                !focusedTitle.isNullOrEmpty() && curWinTitleRaw == focusedTitle -> true
                !focusedComp.isNullOrEmpty() && curWinComponent == focusedComp -> true
                else -> false
            }
            windows.add(
                ParsedWindowState(
                    displayId = curWinDisplay,
                    taskId = curWinTaskId,
                    component = curWinComponent,
                    packageName = curWinPkg,
                    frame = curWinFrame,
                    focused = isFocused,
                    hasSurface = curHasSurface,
                    drawState = curDrawState,
                    readyForDisplay = curReady,
                    lastHidden = curLastHidden,
                    animatingExit = curAnimatingExit,
                    syncWaiting = curSyncWaiting,
                ),
            )
        }

        for (raw in dumpsysWindowOutput.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue

            val dispHeader = DISPLAY_HEADER.matcher(line)
            if (dispHeader.find()) {
                flushWindow()
                curWinComponent = ""
                currentSectionDisplay = dispHeader.group(1)?.toIntOrNull() ?: -1
                continue
            }

            // Capture display-level focus & transition state (also appears in `dumpsys window displays` blocks).
            val cfM = WINDOW_CURRENT_FOCUS.matcher(line)
            if (cfM.find() && currentSectionDisplay >= 0) {
                val rawFocus = cfM.group(1).orEmpty().trim()
                if (!rawFocus.equals("null", ignoreCase = true)) {
                    focusedRawByDisplay[currentSectionDisplay] = rawFocus
                    val clean = sanitizeFocusComponent(rawFocus)
                    if (clean.isNotEmpty()) focusedByDisplay[currentSectionDisplay] = clean
                }
            }
            val fwM = WINDOW_FOCUSED_WINDOW.matcher(line)
            if (fwM.find() && currentSectionDisplay >= 0 && !focusedByDisplay.containsKey(currentSectionDisplay)) {
                val rawFocus = fwM.group(1).orEmpty().trim()
                if (!rawFocus.equals("null", ignoreCase = true)) {
                    focusedRawByDisplay.putIfAbsent(currentSectionDisplay, rawFocus)
                    val clean = sanitizeFocusComponent(rawFocus)
                    if (clean.isNotEmpty()) focusedByDisplay[currentSectionDisplay] = clean
                }
            }
            val faM = WINDOW_FOCUSED_APP.matcher(line)
            if (faM.find() && currentSectionDisplay >= 0 && !focusedByDisplay.containsKey(currentSectionDisplay)) {
                val clean = sanitizeFocusComponent(faM.group(1).orEmpty())
                if (clean.isNotEmpty()) focusedByDisplay[currentSectionDisplay] = clean
            }
            val transStateM = WINDOW_APP_TRANSITION_STATE.matcher(line)
            if (transStateM.find() && currentSectionDisplay >= 0) {
                val st = transStateM.group(1).orEmpty()
                if (st == "APP_STATE_RUNNING" || st == "APP_STATE_READY") {
                    transitionActiveByDisplay[currentSectionDisplay] = true
                } else if (st == "APP_STATE_IDLE") {
                    transitionActiveByDisplay.putIfAbsent(currentSectionDisplay, false)
                }
            }
            val inTransM = WINDOW_IN_TRANSITION.matcher(line)
            if (inTransM.find() && currentSectionDisplay >= 0) {
                val active = inTransM.group(1).equals("true", ignoreCase = true)
                if (active) transitionActiveByDisplay[currentSectionDisplay] = true
            }

            val winM = WINDOW_ENTRY_HEADER.matcher(line)
            if (winM.find()) {
                flushWindow()
                curWinTitleRaw = winM.group(1).orEmpty().trim()
                curWinComponent = sanitizeFocusComponent(curWinTitleRaw)
                curWinPkg = splitComponent(curWinComponent).first
                curWinDisplay = currentSectionDisplay
                curWinTaskId = -1
                curWinFrame = null
                curHasSurface = null
                curDrawState = ""
                curReady = null
                curLastHidden = null
                curAnimatingExit = false
                curSyncWaiting = false
                continue
            }

            if (curWinComponent.isEmpty()) continue

            val winDispM = WINDOW_DISPLAY_ID.matcher(line)
            if (winDispM.find()) {
                curWinDisplay = winDispM.group(1)?.toIntOrNull() ?: curWinDisplay
            }
            if (curWinTaskId <= 0) {
                val tM = WINDOW_TASK_ID.matcher(line)
                if (tM.find() && (line.contains("taskId") || line.contains("mTaskId") || line.contains("ActivityRecord"))) {
                    curWinTaskId = tM.group(1)?.toIntOrNull() ?: -1
                }
            }
            if (curWinFrame == null) {
                val fM = WINDOW_FRAME.matcher(line)
                if (fM.find()) {
                    val l = fM.group(1)?.toIntOrNull()
                    val t = fM.group(2)?.toIntOrNull()
                    val r = fM.group(3)?.toIntOrNull()
                    val b = fM.group(4)?.toIntOrNull()
                    if (l != null && t != null && r != null && b != null) {
                        curWinFrame = PixelRect(l, t, r, b).takeIf { it.isValid }
                    }
                }
            }
            if (curHasSurface == null) {
                val hsM = WINDOW_HAS_SURFACE.matcher(line)
                if (hsM.find()) curHasSurface = hsM.group(1).equals("true", ignoreCase = true)
            }
            if (curDrawState.isEmpty()) {
                val dsM = WINDOW_DRAW_STATE.matcher(line)
                if (dsM.find()) curDrawState = dsM.group(1).orEmpty()
            }
            if (curReady == null) {
                val rdM = WINDOW_READY_FOR_DISPLAY.matcher(line)
                if (rdM.find()) curReady = rdM.group(1).equals("true", ignoreCase = true)
            }
            if (curLastHidden == null) {
                val lhM = WINDOW_LAST_HIDDEN.matcher(line)
                if (lhM.find()) curLastHidden = lhM.group(1).equals("true", ignoreCase = true)
            }
            val aeM = WINDOW_ANIMATING_EXIT.matcher(line)
            if (aeM.find() && aeM.group(1).equals("true", ignoreCase = true)) {
                curAnimatingExit = true
            }
            val ssM = WINDOW_SYNC_STATE.matcher(line)
            if (ssM.find()) {
                val st = ssM.group(1).orEmpty()
                if (st.contains("WAITING", ignoreCase = true) || st == "SYNC_STATE_WAITING_FOR_DRAW") {
                    curSyncWaiting = true
                }
            }
        }
        flushWindow()

        // Re-apply focus match in case `mCurrentFocus` appeared AFTER the `Window #N` block.
        val resolvedWindows = if (focusedRawByDisplay.isNotEmpty() || focusedByDisplay.isNotEmpty()) {
            windows.map { w ->
                val fComp = focusedByDisplay[w.displayId]
                val focused = w.focused || (!fComp.isNullOrEmpty() && w.component == fComp)
                if (focused == w.focused) w else w.copy(focused = focused)
            }
        } else {
            windows
        }

        return ParsedWindowSnapshot(
            readable = true,
            focusedByDisplay = focusedByDisplay,
            transitionActiveByDisplay = transitionActiveByDisplay,
            windows = resolvedWindows,
        )
    }

    /** Finds the best matching real application window for [task] on [targetDisplayId]. */
    fun findWindowForTask(
        snapshot: ParsedWindowSnapshot,
        task: ParsedTask,
        targetDisplayId: Int,
    ): ParsedWindowState? {
        if (!snapshot.readable || snapshot.windows.isEmpty()) return null
        val candidates = snapshot.windows.filter { w ->
            w.displayId == targetDisplayId &&
                (w.taskId == task.taskId || w.packageName == task.packageName || w.packageName in task.activityPackages)
        }
        if (candidates.isEmpty()) return null
        return candidates.maxByOrNull { w ->
            var s = 0
            if (w.taskId == task.taskId && task.taskId > 0) s += 500
            if (task.component.isNotEmpty() && w.component == task.component) s += 200
            if (w.packageName == task.packageName) s += 100
            if (w.frame != null) s += 60
            if (w.drawState == "HAS_DRAWN") s += 40
            if (w.readyForDisplay == true) s += 25
            if (w.focused) s += 20
            if (!w.animatingExit) s += 10
            if (w.lastHidden != true) s += 10
            s
        }
    }

    /**
     * Evaluates whether a real WindowManager window frame agrees with [taskBounds], accounting
     * for legitimate DeX caption bar / border / inset differences instead of demanding pixel equality.
     * Never returns "matched" when the window frame cannot be read reliably.
     */
    fun evaluateWindowFrameSync(
        taskBounds: PixelRect?,
        windowState: ParsedWindowState?,
        taskDisplayId: Int,
        snapshotReadable: Boolean,
    ): WindowFrameEvaluation {
        if (!snapshotReadable) return WindowFrameEvaluation("unreadable")
        if (windowState == null) return WindowFrameEvaluation("not_found")
        if (windowState.displayId != taskDisplayId) return WindowFrameEvaluation("wrong_display")
        if (windowState.syncWaiting || windowState.animatingExit ||
            (windowState.drawState.isNotEmpty() && windowState.drawState != "HAS_DRAWN" && windowState.drawState != "NO_SURFACE")
        ) {
            return WindowFrameEvaluation("transitioning")
        }
        val frame = windowState.frame ?: return WindowFrameEvaluation("frame_missing")
        if (taskBounds == null) return WindowFrameEvaluation("task_bounds_missing")

        val dxLeft = frame.left - taskBounds.left
        val dyTop = frame.top - taskBounds.top
        val dxRight = frame.right - taskBounds.right
        val dyBottom = frame.bottom - taskBounds.bottom

        val leftOk = kotlin.math.abs(dxLeft) <= WINDOW_FRAME_SIDE_TOLERANCE_PX
        val rightOk = kotlin.math.abs(dxRight) <= WINDOW_FRAME_SIDE_TOLERANCE_PX
        val bottomOk = kotlin.math.abs(dyBottom) <= WINDOW_FRAME_SIDE_TOLERANCE_PX
        val topOk = dyTop >= -WINDOW_FRAME_TOP_EXPAND_MAX_PX && dyTop <= WINDOW_FRAME_TOP_INSET_MAX_PX

        return if (leftOk && rightOk && bottomOk && topOk) {
            WindowFrameEvaluation("matched", offsetX = dxLeft, offsetY = dyTop)
        } else {
            WindowFrameEvaluation("frame_offset_mismatch", offsetX = dxLeft, offsetY = dyTop)
        }
    }

    /** Strips document/page titles from WindowManager titles, keeping only `pkg` or `pkg/cls`. */
    fun sanitizeFocusComponent(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val m = SANITIZE_COMPONENT_PATTERN.matcher(trimmed)
        if (!m.find()) return ""
        val candidate = m.group(1).orEmpty()
        if (!candidate.contains('.')) return ""
        return candidate
    }

    /**
     * Parses `dumpsys window displays` to determine each display's real usable work area
     * excluding taskbar, status bars, and navigation bars.
     */
    fun parseDisplayWorkAreas(dumpsysWindowDisplays: String): Map<Int, ParsedWorkArea> {
        if (dumpsysWindowDisplays.isBlank()) return emptyMap()
        val result = LinkedHashMap<Int, ParsedWorkArea>()

        var currentDisplayId = -1
        var curW = 0
        var curH = 0
        var appW = 0
        var appH = 0
        var insetLeft = 0
        var insetTop = 0
        var insetRight = 0
        var insetBottom = 0
        var insetCount = 0

        fun flush() {
            if (currentDisplayId < 0 || curW <= 0 || curH <= 0) return
            val workRect: PixelRect
            val source: String
            if (insetCount > 0) {
                val l = insetLeft.coerceIn(0, curW / 3)
                val t = insetTop.coerceIn(0, curH / 3)
                val r = (curW - insetRight.coerceIn(0, curW / 3)).coerceAtLeast(l + 100)
                val b = (curH - insetBottom.coerceIn(0, curH / 3)).coerceAtLeast(t + 100)
                workRect = PixelRect(l, t, r, b)
                source = "insets_source"
            } else if (appW in 1..curW && appH in 1..curH && (appW < curW || appH < curH)) {
                workRect = PixelRect(0, 0, appW, appH)
                source = "window_app_bounds"
            } else {
                workRect = PixelRect(0, 0, curW, curH)
                source = "display_full"
            }
            result[currentDisplayId] = ParsedWorkArea(
                displayId = currentDisplayId,
                fullWidth = curW,
                fullHeight = curH,
                workArea = workRect,
                source = source,
            )
        }

        for (raw in dumpsysWindowDisplays.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val header = WINDOW_DISPLAY_HEADER.matcher(line)
            if (header.find()) {
                val idGroup = header.group(1)
                if (idGroup != null) {
                    flush()
                    currentDisplayId = idGroup.toIntOrNull() ?: -1
                    curW = 0
                    curH = 0
                    appW = 0
                    appH = 0
                    insetLeft = 0
                    insetTop = 0
                    insetRight = 0
                    insetBottom = 0
                    insetCount = 0
                }
                continue
            }
            if (currentDisplayId < 0) continue

            if (curW <= 0 || curH <= 0) {
                val curM = DISPLAY_CUR_SIZE.matcher(line)
                if (curM.find()) {
                    curW = curM.group(1)?.toIntOrNull() ?: 0
                    curH = curM.group(2)?.toIntOrNull() ?: 0
                } else {
                    val dfM = DISPLAY_FRAMES_SIZE.matcher(line)
                    if (dfM.find()) {
                        curW = dfM.group(1)?.toIntOrNull() ?: 0
                        curH = dfM.group(2)?.toIntOrNull() ?: 0
                    }
                }
            }
            if (appW <= 0 || appH <= 0) {
                val appM = DISPLAY_APP_SIZE.matcher(line)
                if (appM.find()) {
                    appW = appM.group(1)?.toIntOrNull() ?: 0
                    appH = appM.group(2)?.toIntOrNull() ?: 0
                }
            }

            if (curW > 0 && curH > 0) {
                val insetM = INSET_SOURCE_FRAME.matcher(line)
                if (insetM.find() && insetM.group(6).equals("true", ignoreCase = true)) {
                    val l = insetM.group(2)?.toIntOrNull() ?: 0
                    val t = insetM.group(3)?.toIntOrNull() ?: 0
                    val r = insetM.group(4)?.toIntOrNull() ?: 0
                    val b = insetM.group(5)?.toIntOrNull() ?: 0
                    val fw = r - l
                    val fh = b - t
                    if (fw > 0 && fh > 0 && !(fw == curW && fh == curH)) {
                        when {
                            t == 0 && b < curH / 3 -> {
                                insetTop = maxOf(insetTop, b)
                                insetCount++
                            }
                            b == curH && t > curH * 2 / 3 -> {
                                insetBottom = maxOf(insetBottom, curH - t)
                                insetCount++
                            }
                            l == 0 && r < curW / 3 -> {
                                insetLeft = maxOf(insetLeft, r)
                                insetCount++
                            }
                            r == curW && l > curW * 2 / 3 -> {
                                insetRight = maxOf(insetRight, curW - l)
                                insetCount++
                            }
                        }
                    }
                }
            }
        }
        flush()
        return result
    }

    /**
     * Honestly classifies the verified post-launch task state against requested display,
     * windowing mode, and target pixel bounds, separating launch failure from unverified tasks,
     * wrong display, system size constraints, and layout mismatch.
     */
    fun classifyPlacementOutcome(
        started: Boolean,
        targetDisplayId: Int,
        requestedWindowingMode: Int,
        requestedBounds: PixelRect?,
        verifiedTask: ParsedTask?,
        tolerancePx: Int = BOUNDS_TOLERANCE_PX,
        dumpsysReadable: Boolean = true,
        resizeAttempted: Boolean = false,
        workArea: PixelRect? = null,
        repeatedUnchangedResizeBounds: Boolean = false,
    ): AppLaunchOutcome = classifyPlacementOutcomeDetailed(
        started = started,
        targetDisplayId = targetDisplayId,
        requestedWindowingMode = requestedWindowingMode,
        requestedBounds = requestedBounds,
        verifiedTask = verifiedTask,
        tolerancePx = tolerancePx,
        dumpsysReadable = dumpsysReadable,
        resizeAttempted = resizeAttempted,
        workArea = workArea,
        repeatedUnchangedResizeBounds = repeatedUnchangedResizeBounds,
    ).outcome

    fun classifyPlacementOutcomeDetailed(
        started: Boolean,
        targetDisplayId: Int,
        requestedWindowingMode: Int,
        requestedBounds: PixelRect?,
        verifiedTask: ParsedTask?,
        tolerancePx: Int = BOUNDS_TOLERANCE_PX,
        dumpsysReadable: Boolean = true,
        resizeAttempted: Boolean = false,
        workArea: PixelRect? = null,
        repeatedUnchangedResizeBounds: Boolean = false,
    ): PlacementClassification {
        if (!dumpsysReadable && verifiedTask == null) {
            return if (started) {
                PlacementClassification(AppLaunchOutcome.LAUNCHED_UNVERIFIED, "final_dumpsys_unreadable")
            } else {
                PlacementClassification(AppLaunchOutcome.LAUNCH_FAILED, "start_command_failed")
            }
        }
        if (verifiedTask == null) {
            return if (!started) {
                PlacementClassification(AppLaunchOutcome.LAUNCH_FAILED, "start_command_failed")
            } else {
                val reason = if (dumpsysReadable) "task_not_found_after_start" else "final_dumpsys_unreadable"
                PlacementClassification(AppLaunchOutcome.LAUNCHED_UNVERIFIED, reason)
            }
        }
        if (verifiedTask.displayId != targetDisplayId) {
            return PlacementClassification(
                AppLaunchOutcome.LAUNCHED_WRONG_DISPLAY,
                "actual_d${verifiedTask.displayId}_expected_d$targetDisplayId",
            )
        }
        if (verifiedTask.isMinimizedDesk) {
            return PlacementClassification(AppLaunchOutcome.LAUNCHED_MISPLACED, "task_in_minimized_desk")
        }

        if (requestedWindowingMode == WorkspaceLayoutEngine.WINDOWING_MODE_FULLSCREEN) {
            val isFullscreen = verifiedTask.windowingMode.equals("fullscreen", ignoreCase = true)
            return if (isFullscreen) {
                PlacementClassification(AppLaunchOutcome.LAUNCHED_AND_PLACED, "ok_fullscreen")
            } else {
                PlacementClassification(
                    AppLaunchOutcome.LAUNCHED_MISPLACED,
                    "mode_${verifiedTask.windowingMode}_expected_fullscreen",
                )
            }
        }

        val isFreeform = verifiedTask.windowingMode.equals("freeform", ignoreCase = true)
        if (!isFreeform) {
            return PlacementClassification(
                AppLaunchOutcome.LAUNCHED_MISPLACED,
                "mode_${verifiedTask.windowingMode}_expected_freeform",
            )
        }
        if (requestedBounds == null) {
            return PlacementClassification(AppLaunchOutcome.LAUNCHED_AND_PLACED, "ok_freeform")
        }
        val actualBounds = verifiedTask.bounds
            ?: return PlacementClassification(AppLaunchOutcome.LAUNCHED_MISPLACED, "actual_bounds_missing")

        if (rectWithinTolerance(requestedBounds, actualBounds, tolerancePx)) {
            return PlacementClassification(AppLaunchOutcome.LAUNCHED_AND_PLACED, "ok")
        }

        if (isFirmwareSizeConstrained(
                task = verifiedTask,
                requested = requestedBounds,
                actual = actualBounds,
                tolerancePx = tolerancePx,
                resizeAttempted = resizeAttempted,
                workArea = workArea,
                repeatedUnchangedResizeBounds = repeatedUnchangedResizeBounds,
            )
        ) {
            return PlacementClassification(AppLaunchOutcome.LAUNCHED_SIZE_CONSTRAINED, "system_min_size_clamp")
        }

        return PlacementClassification(AppLaunchOutcome.LAUNCHED_MISPLACED, "bounds_mismatch")
    }

    /**
     * Detects when One UI / Android genuinely clamped a resized freeform window to a minimum window size
     * while honoring the target region as closely as the firmware allows.
     * Never assumes arbitrary size mismatches are firmware-clamped without concrete evidence.
     */
    fun isFirmwareSizeConstrained(
        task: ParsedTask,
        requested: PixelRect,
        actual: PixelRect,
        tolerancePx: Int = BOUNDS_TOLERANCE_PX,
        resizeAttempted: Boolean = false,
        workArea: PixelRect? = null,
        repeatedUnchangedResizeBounds: Boolean = false,
    ): Boolean {
        val tol = tolerancePx.coerceAtLeast(16)
        val widthExpanded = actual.width > requested.width + tol
        val heightExpanded = actual.height > requested.height + tol
        if (!widthExpanded && !heightExpanded) return false

        // Explicit minWidth/minHeight reported by ActivityTaskManager exceeds requested dimension.
        val hitExplicitMinW = task.minWidth > 0 && requested.width < task.minWidth && actual.width >= task.minWidth - tol
        val hitExplicitMinH = task.minHeight > 0 && requested.height < task.minHeight && actual.height >= task.minHeight - tol

        // Check whether the window origin (or clamped right/bottom edge) matches the target slot cleanly.
        val leftAligned = kotlin.math.abs(actual.left - requested.left) <= tol ||
            (workArea != null && widthExpanded && kotlin.math.abs(actual.right - workArea.right) <= tol)
        val topAligned = kotlin.math.abs(actual.top - requested.top) <= tol ||
            (workArea != null && heightExpanded && kotlin.math.abs(actual.bottom - workArea.bottom) <= tol)

        val widthConsistent = kotlin.math.abs(actual.width - requested.width) <= tol || widthExpanded
        val heightConsistent = kotlin.math.abs(actual.height - requested.height) <= tol || heightExpanded
        if (!widthConsistent || !heightConsistent) return false

        if ((hitExplicitMinW || hitExplicitMinH) && leftAligned && topAligned) {
            return true
        }

        // Without explicit minWidth/minHeight metadata, only classify as size-constrained when
        // repeated resize strategies converged on the exact same anchored, strictly-expanded bounds
        // (proving a firmware floor rather than a missed or reverted resize).
        if (resizeAttempted && repeatedUnchangedResizeBounds && leftAligned && topAligned) {
            return true
        }
        return false
    }

    /**
     * Selects the best live leaf standard task matching [packageName] (and optionally [className]).
     * Never blindly sticks to a stale [preferredTaskId] when a healthier/newer task for the same
     * app is already active on [preferredDisplayId] / [targetDeskId], and never treats occluded
     * windows on DeX as missing.
     */
    fun selectBestTask(
        tasks: List<ParsedTask>,
        packageName: String,
        className: String = "",
        preferredDisplayId: Int,
        preferredTaskId: Int = -1,
        preLaunchTaskIds: Set<Int> = emptySet(),
        targetDeskId: Int = -1,
    ): ParsedTask? {
        val matches = tasks.filter { it.isLeafStandardTask && it.matchesApp(packageName) }
        if (matches.isEmpty()) return null

        fun score(task: ParsedTask): Int {
            var s = 0
            val onTarget = task.displayId == preferredDisplayId
            val activeOnTarget = onTarget && !task.isMinimizedDesk
            if (activeOnTarget) s += 1000
            else if (onTarget) s += 120

            if (activeOnTarget && targetDeskId > 0 && task.rootTaskId == targetDeskId) {
                s += 180
            }

            val isNewPostLaunch = preLaunchTaskIds.isNotEmpty() && task.taskId !in preLaunchTaskIds
            if (isNewPostLaunch && activeOnTarget) s += 260
            else if (isNewPostLaunch && !task.isMinimizedDesk) s += 70

            if (preferredTaskId > 0 && task.taskId == preferredTaskId) {
                val isStalePreLaunch = preferredTaskId in preLaunchTaskIds
                s += when {
                    activeOnTarget && !isStalePreLaunch -> 160
                    activeOnTarget -> 90
                    else -> 25
                }
            }

            if (className.isNotBlank() && task.matchesComponent(packageName, className)) {
                s += 110
            }
            if (task.visible || task.visibleRequested) s += 45
            if (task.bounds != null) s += 25
            if (!task.isMinimizedDesk) s += 20
            if (task.packageName == packageName) s += 15
            return s
        }

        return matches.maxWithOrNull(compareBy<ParsedTask> { score(it) }.thenBy { it.taskId })
    }

    /**
     * Finds the best existing running leaf standard task for [packageName] to reuse without duplication.
     * Includes minimized tasks (at lower priority) so minimized apps on DeX can be restored & resized
     * instead of launching duplicate tasks. Never returns a Desk container or non-leaf task.
     */
    fun findReusableTask(
        tasks: List<ParsedTask>,
        packageName: String,
        preferredDisplayId: Int,
        className: String = "",
        targetDeskId: Int = -1,
    ): ParsedTask? = selectBestTask(
        tasks = tasks,
        packageName = packageName,
        className = className,
        preferredDisplayId = preferredDisplayId,
        targetDeskId = targetDeskId,
    )

    /** Finds a specific leaf standard task by exact [taskId], never matching a Desk container. */
    fun findLeafTaskById(tasks: List<ParsedTask>, taskId: Int): ParsedTask? =
        tasks.firstOrNull { it.taskId == taskId && it.isLeafStandardTask }

    fun boundsMatches(
        requested: PixelRect,
        actual: PixelRect?,
        tolerancePx: Int = BOUNDS_TOLERANCE_PX,
    ): Boolean = actual != null && rectWithinTolerance(requested, actual, tolerancePx)

    fun boundsChanged(before: PixelRect?, after: PixelRect?): Boolean {
        if (after == null) return false
        if (before == null) return true
        return before != after
    }

    fun splitComponent(component: String): Pair<String, String> {
        if (component.isBlank()) return "" to ""
        val clean = component.substringAfter(':')
        val slash = clean.indexOf('/')
        if (slash <= 0) return clean to ""
        val pkg = clean.substring(0, slash)
        val rawCls = clean.substring(slash + 1)
        val cls = if (rawCls.startsWith(".")) pkg + rawCls else rawCls
        return pkg to cls
    }

    private fun extractActivityRecordComponent(line: String): String? {
        val m = ACTIVITY_RECORD_COMP_PATTERN.matcher(line)
        return if (m.find()) m.group(1)?.takeIf { it.contains('/') } else null
    }

    private fun extractString(pattern: Pattern, input: String): String {
        val m = pattern.matcher(input)
        return if (m.find()) m.group(1).orEmpty() else ""
    }

    private fun extractInt(pattern: Pattern, input: String, fallback: Int): Int {
        val m = pattern.matcher(input)
        return if (m.find()) m.group(1)?.toIntOrNull() ?: fallback else fallback
    }

    private fun extractBounds(input: String): PixelRect? {
        val m = BOUNDS_PATTERN.matcher(input)
        if (!m.find()) return null
        val l = m.group(1)?.toIntOrNull() ?: return null
        val t = m.group(2)?.toIntOrNull() ?: return null
        val r = m.group(3)?.toIntOrNull() ?: return null
        val b = m.group(4)?.toIntOrNull() ?: return null
        return PixelRect(l, t, r, b).takeIf { it.isValid }
    }

    private fun extractResizeMode(input: String): String {
        val m = RESIZE_MODE_PATTERN.matcher(input)
        if (!m.find()) return ""
        return m.group(1) ?: m.group(2).orEmpty()
    }
}
