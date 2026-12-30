package com.dexadvanced.workspace

/**
 * Pure, deterministic state machines for DEV6 workspace stabilization and group reconciliation.
 * Kept free of Android framework dependencies so every edge case is directly unit-testable.
 */
internal class WorkspaceStabilityTracker(
    val requiredStableSnapshots: Int = 2,
) {
    data class Observation(
        val stabilized: Boolean,
        val stableStreak: Int,
        val resetReason: String?,
    )

    var lastTask: WorkspaceTaskParser.ParsedTask? = null
        private set
    var stableStreak: Int = 0
        private set
    var stabilized: Boolean = false
        private set
    var stabilizeWaitMs: Long = 0L
        private set
    var taskIdChanges: Int = 0
        private set
    var componentChanges: Int = 0
        private set
    var rootTaskChanges: Int = 0
        private set
    var deskChanges: Int = 0
        private set
    var windowFrameChanges: Int = 0
        private set
    var lastDeskId: Int = -1
        private set
    var lastWindowFrame: PixelRect? = null
        private set
    var lastWindowFrameStatus: String = "unreadable"
        private set

    private val _resetReasons = mutableListOf<String>()
    val resetReasons: List<String> get() = _resetReasons

    /**
     * Explicitly invalidates stability after a placement or task activation command so
     * pre-resize / pre-activation snapshots can never be reused as post-placement stability.
     */
    fun resetForAction(reason: String) {
        lastTask = null
        lastDeskId = -1
        lastWindowFrame = null
        lastWindowFrameStatus = "unreadable"
        stableStreak = 0
        stabilized = false
        if (_resetReasons.size < 12) {
            _resetReasons.add(reason)
        }
    }

    fun observe(
        task: WorkspaceTaskParser.ParsedTask?,
        targetDisplayId: Int,
        dumpReadable: Boolean,
        elapsedMs: Long,
        targetDeskId: Int = -1,
        windowFrame: PixelRect? = null,
        windowFrameStatus: String = "unreadable",
        transitionActive: Boolean = false,
    ): Observation {
        val wasStabilized = stabilized
        val prev = lastTask
        val prevDesk = lastDeskId
        val prevFrame = lastWindowFrame

        if (!dumpReadable) {
            return resetStability(
                newTask = null,
                newDeskId = -1,
                newWindowFrame = null,
                newWindowFrameStatus = "unreadable",
                newStreak = 0,
                reason = "dumpsys_unreadable",
                recordReason = wasStabilized || prev != null,
            )
        }

        if (task == null) {
            return resetStability(
                newTask = null,
                newDeskId = -1,
                newWindowFrame = null,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 0,
                reason = "task_disappeared",
                recordReason = wasStabilized || prev != null,
            )
        }

        if (task.isMinimizedDesk) {
            recordTransitionCounters(prev, task, prevDesk, targetDeskId, prevFrame, windowFrame)
            return resetStability(
                newTask = task,
                newDeskId = targetDeskId,
                newWindowFrame = windowFrame,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 0,
                reason = "task_minimized",
                recordReason = wasStabilized || (prev != null && !prev.isMinimizedDesk),
            )
        }

        if (transitionActive || windowFrameStatus == "transitioning") {
            recordTransitionCounters(prev, task, prevDesk, targetDeskId, prevFrame, windowFrame)
            val reason = if (windowFrameStatus == "transitioning") "window_transitioning" else "display_transition_active"
            return resetStability(
                newTask = task,
                newDeskId = targetDeskId,
                newWindowFrame = windowFrame,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 0,
                reason = reason,
                recordReason = wasStabilized || prev != null,
            )
        }

        if (windowFrameStatus == "frame_offset_mismatch") {
            recordTransitionCounters(prev, task, prevDesk, targetDeskId, prevFrame, windowFrame)
            return resetStability(
                newTask = task,
                newDeskId = targetDeskId,
                newWindowFrame = windowFrame,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 0,
                reason = "window_frame_mismatch",
                recordReason = true,
            )
        }

        if (prev == null) {
            lastTask = task
            lastDeskId = targetDeskId
            lastWindowFrame = windowFrame
            lastWindowFrameStatus = windowFrameStatus
            stableStreak = 1
            stabilized = false
            return Observation(stabilized = false, stableStreak = 1, resetReason = null)
        }

        val changeReason = detectChangeReason(prev, task, prevDesk, targetDeskId, prevFrame, windowFrame)
        if (changeReason != null) {
            recordTransitionCounters(prev, task, prevDesk, targetDeskId, prevFrame, windowFrame)
            return resetStability(
                newTask = task,
                newDeskId = targetDeskId,
                newWindowFrame = windowFrame,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 1,
                reason = changeReason,
                recordReason = true,
            )
        }

        // Snapshot matches previous snapshot across all tracked dimensions.
        lastTask = task
        lastDeskId = targetDeskId
        if (windowFrame != null) lastWindowFrame = windowFrame
        lastWindowFrameStatus = windowFrameStatus
        val hasRequiredBounds = task.bounds != null || task.displayId != targetDisplayId
        if (!hasRequiredBounds) {
            return resetStability(
                newTask = task,
                newDeskId = targetDeskId,
                newWindowFrame = windowFrame,
                newWindowFrameStatus = windowFrameStatus,
                newStreak = 0,
                reason = "bounds_unavailable",
                recordReason = wasStabilized,
            )
        }

        stableStreak += 1
        if (stableStreak >= requiredStableSnapshots) {
            if (!stabilized) {
                stabilized = true
                stabilizeWaitMs = elapsedMs.coerceAtLeast(0L)
            }
        }
        return Observation(stabilized = stabilized, stableStreak = stableStreak, resetReason = null)
    }

    fun markWaitCompletedIfUnstabilized(elapsedMs: Long) {
        if (!stabilized && stabilizeWaitMs == 0L) {
            stabilizeWaitMs = elapsedMs.coerceAtLeast(0L)
        }
    }

    private fun recordTransitionCounters(
        prev: WorkspaceTaskParser.ParsedTask?,
        cur: WorkspaceTaskParser.ParsedTask,
        prevDeskId: Int,
        curDeskId: Int,
        prevFrame: PixelRect?,
        curFrame: PixelRect?,
    ) {
        if (prev != null && prev.taskId != cur.taskId) taskIdChanges++
        if (prev != null && prev.component.isNotEmpty() && cur.component.isNotEmpty() && prev.component != cur.component) {
            componentChanges++
        }
        if (prev != null && prev.rootTaskId > 0 && cur.rootTaskId > 0 && prev.rootTaskId != cur.rootTaskId) {
            rootTaskChanges++
        }
        if (prevDeskId > 0 && curDeskId > 0 && prevDeskId != curDeskId) {
            deskChanges++
        }
        if (prevFrame != null && curFrame != null && prevFrame != curFrame) {
            windowFrameChanges++
        }
    }

    private fun detectChangeReason(
        prev: WorkspaceTaskParser.ParsedTask,
        cur: WorkspaceTaskParser.ParsedTask,
        prevDeskId: Int,
        curDeskId: Int,
        prevFrame: PixelRect?,
        curFrame: PixelRect?,
    ): String? = when {
        prev.taskId != cur.taskId -> "task_id_changed"
        prev.component != cur.component -> "component_changed"
        prev.displayId != cur.displayId -> "display_changed"
        prevDeskId > 0 && curDeskId > 0 && prevDeskId != curDeskId -> "desk_changed"
        prev.rootTaskId != cur.rootTaskId -> "desk_changed"
        !prev.windowingMode.equals(cur.windowingMode, ignoreCase = true) -> "mode_changed"
        prev.isMinimizedDesk != cur.isMinimizedDesk -> "minimized_changed"
        prev.bounds != cur.bounds -> "bounds_changed"
        prevFrame != null && curFrame != null && prevFrame != curFrame -> "window_frame_changed"
        else -> null
    }

    private fun resetStability(
        newTask: WorkspaceTaskParser.ParsedTask?,
        newDeskId: Int,
        newWindowFrame: PixelRect?,
        newWindowFrameStatus: String,
        newStreak: Int,
        reason: String,
        recordReason: Boolean,
    ): Observation {
        lastTask = newTask
        lastDeskId = newDeskId
        lastWindowFrame = newWindowFrame
        lastWindowFrameStatus = newWindowFrameStatus
        stableStreak = newStreak
        stabilized = false
        if (recordReason && _resetReasons.size < 12) {
            _resetReasons.add(reason)
        }
        return Observation(
            stabilized = false,
            stableStreak = newStreak,
            resetReason = if (recordReason) reason else null,
        )
    }
}

/**
 * Pure decision helper for adaptive stabilization timeout, selective task activation,
 * group reconciliation termination, and Stage 6 recovery.
 */
internal object WorkspaceReconcilePolicy {
    const val BASE_STABILIZE_MS = 2_400L
    const val MAX_ADAPTIVE_STABILIZE_MS = 5_200L
    const val TOTAL_RECONCILE_BUDGET_MS = 9_500L
    const val MAX_RECONCILE_PASSES = 5
    const val MAX_ADJUSTMENTS_PER_APP = 3
    const val MAX_ACTIVATIONS_PER_APP = 2

    enum class AppPassState {
        VERIFIED_OK,
        WAITING_LATE_TASK,
        WAITING_STABILIZATION,
        NEEDS_ADJUSTMENT,
        TERMINAL_UNRESOLVED,
    }

    enum class LoopAction {
        CONTINUE_AFTER_ADJUSTMENTS,
        WAIT_FOR_LATE_TASKS,
        VERIFY_ONCE_MORE_AFTER_ADJUSTMENTS,
        STOP_ALL_VERIFIED_STABLE,
        STOP_ALL_SETTLED_OR_TERMINAL,
        STOP_BUDGET_EXHAUSTED,
        STOP_MAX_PASSES,
    }

    enum class Stage6RecoveryAction {
        NONE,
        ACTIVATE_ONLY,
        PLACE_AND_ACTIVATE,
    }

    /**
     * Decides whether Stage 3 stabilization should keep waiting, extend adaptively for slow apps,
     * or proceed to Stage 4 placement.
     */
    fun shouldContinueStabilizing(
        elapsedMs: Long,
        allTrackedStabilized: Boolean,
        anyMissingOrTransitioning: Boolean,
        anyAppStillUnseen: Boolean,
        baseWaitMs: Long = BASE_STABILIZE_MS,
        maxAdaptiveWaitMs: Long = MAX_ADAPTIVE_STABILIZE_MS,
    ): Boolean {
        if (allTrackedStabilized) return false
        if (elapsedMs < baseWaitMs) return true
        // Extend adaptively only while at least one app is still appearing or actively transitioning.
        if (elapsedMs < maxAdaptiveWaitMs && (anyMissingOrTransitioning || anyAppStillUnseen)) {
            return true
        }
        return false
    }

    /**
     * Determines whether a single app task currently satisfies its requested target display,
     * active Desk, windowing mode, and pixel bounds.
     */
    fun isTaskCompliant(
        task: WorkspaceTaskParser.ParsedTask,
        targetDisplayId: Int,
        targetDeskId: Int,
        requestedMode: Int,
        requestedBounds: PixelRect?,
        tolerancePx: Int = WorkspaceTaskParser.BOUNDS_TOLERANCE_PX,
    ): Boolean {
        if (task.displayId != targetDisplayId || task.isMinimizedDesk) return false
        val wantsFreeform = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
        val expectedModeName = if (wantsFreeform) "freeform" else "fullscreen"
        if (!task.windowingMode.equals(expectedModeName, ignoreCase = true)) return false
        if (wantsFreeform && targetDeskId > 0 && task.rootTaskId > 0 && task.rootTaskId != targetDeskId) {
            return false
        }
        if (wantsFreeform && requestedBounds != null) {
            return WorkspaceTaskParser.boundsMatches(requestedBounds, task.bounds, tolerancePx)
        }
        return true
    }

    /**
     * Decides whether a task should receive a legitimate system activation (moveTaskToFront /
     * WCT reorder) to finish a pending freeform/Desk/focus transition without touching already
     * settled windows unnecessarily.
     */
    fun shouldActivateForTransitionSync(
        task: WorkspaceTaskParser.ParsedTask,
        requestedMode: Int,
        targetDeskId: Int,
        modeJustChanged: Boolean,
        rootTaskChanged: Boolean,
        frameStatus: String,
        windowFocused: Boolean?,
        siblingSharedRootTaskId: Int = -1,
    ): Boolean {
        val wantsFreeform = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM
        if (task.isMinimizedDesk || !task.visible) return true
        if (modeJustChanged || rootTaskChanged) return true
        if (frameStatus == "frame_offset_mismatch" || frameStatus == "transitioning") return true
        if (wantsFreeform && targetDeskId > 0 && task.rootTaskId > 0 && task.rootTaskId != targetDeskId) {
            return true
        }
        // When Desk ID could not be parsed (targetDeskId == -1), detect a standalone rootTask
        // (e.g. rootTaskId == taskId while sibling freeform tasks share another rootTask container)
        // without assuming that sibling rootTaskId is the Desk ID.
        if (wantsFreeform && targetDeskId <= 0 &&
            siblingSharedRootTaskId > 0 &&
            task.rootTaskId == task.taskId &&
            task.rootTaskId != siblingSharedRootTaskId
        ) {
            return true
        }
        // Unfocused task transitioning from non-freeform mode needs activation to commit frame.
        if (wantsFreeform && !task.windowingMode.equals("freeform", ignoreCase = true) && windowFocused == false) {
            return true
        }
        return false
    }

    /**
     * Decides the next group reconciliation action after inspecting all apps in [passStates].
     * Never stops early while late tasks are pending OR while compliant windows still need a
     * consecutive post-placement stability confirmation snapshot.
     */
    fun decideNextReconcileAction(
        passNumber: Int,
        maxPasses: Int = MAX_RECONCILE_PASSES,
        remainingBudgetMs: Long,
        adjustedInPass: Int,
        passStates: List<AppPassState>,
    ): LoopAction {
        val hasWaitingLate = passStates.any { it == AppPassState.WAITING_LATE_TASK }
        val hasWaitingStable = passStates.any { it == AppPassState.WAITING_STABILIZATION }
        val hasNeedsAdjust = passStates.any { it == AppPassState.NEEDS_ADJUSTMENT }
        val allVerifiedOk = passStates.isNotEmpty() && passStates.all { it == AppPassState.VERIFIED_OK }

        if (adjustedInPass == 0 && !hasWaitingLate && !hasWaitingStable && !hasNeedsAdjust) {
            return if (allVerifiedOk) {
                LoopAction.STOP_ALL_VERIFIED_STABLE
            } else {
                LoopAction.STOP_ALL_SETTLED_OR_TERMINAL
            }
        }
        if (passNumber >= maxPasses) {
            return LoopAction.STOP_MAX_PASSES
        }
        if (remainingBudgetMs < 450L) {
            return LoopAction.STOP_BUDGET_EXHAUSTED
        }
        return when {
            adjustedInPass > 0 -> LoopAction.CONTINUE_AFTER_ADJUSTMENTS
            hasWaitingLate -> LoopAction.WAIT_FOR_LATE_TASKS
            hasWaitingStable || hasNeedsAdjust -> LoopAction.VERIFY_ONCE_MORE_AFTER_ADJUSTMENTS
            else -> LoopAction.STOP_ALL_SETTLED_OR_TERMINAL
        }
    }

    /**
     * Expanded Stage 6 recovery policy covering late tasks, misplaced existing tasks,
     * rootTaskId changes, reverted bounds, frame-offset desync after focus, and unstabilized tasks.
     */
    fun evaluateStage6RecoveryAction(
        started: Boolean,
        freshTask: WorkspaceTaskParser.ParsedTask?,
        targetDisplayId: Int,
        targetDeskId: Int,
        requestedMode: Int,
        requestedBounds: PixelRect?,
        frameStatus: String,
        rootTaskChangedSinceLastCheck: Boolean,
        postPlacementStable: Boolean,
        adjustmentCount: Int,
        activationCount: Int,
        remainingBudgetMs: Long,
        isFirmwareClamped: Boolean = false,
    ): Stage6RecoveryAction {
        if (!started || freshTask == null || remainingBudgetMs < 700L) return Stage6RecoveryAction.NONE
        val compliant = isTaskCompliant(
            task = freshTask,
            targetDisplayId = targetDisplayId,
            targetDeskId = targetDeskId,
            requestedMode = requestedMode,
            requestedBounds = requestedBounds,
        )
        if (!compliant || rootTaskChangedSinceLastCheck) {
            if (isFirmwareClamped && !rootTaskChangedSinceLastCheck) return Stage6RecoveryAction.NONE
            return if (adjustmentCount < MAX_ADJUSTMENTS_PER_APP) {
                Stage6RecoveryAction.PLACE_AND_ACTIVATE
            } else {
                Stage6RecoveryAction.NONE
            }
        }
        if (frameStatus == "frame_offset_mismatch" || frameStatus == "transitioning") {
            return if (activationCount < MAX_ACTIVATIONS_PER_APP) {
                Stage6RecoveryAction.ACTIVATE_ONLY
            } else if (adjustmentCount < MAX_ADJUSTMENTS_PER_APP) {
                Stage6RecoveryAction.PLACE_AND_ACTIVATE
            } else {
                Stage6RecoveryAction.NONE
            }
        }
        if (!postPlacementStable && activationCount < MAX_ACTIVATIONS_PER_APP && frameStatus == "not_found") {
            return Stage6RecoveryAction.ACTIVATE_ONLY
        }
        return Stage6RecoveryAction.NONE
    }
}

/**
 * Pure policy helpers for DEV8 Dual-pass Workspace Launch:
 * - Pass 1: Cold/Warm Launch (launch/reuse all profile apps, place, and reconcile).
 * - Settle Wait: non-blocking 1,000–1,500 ms transition settle between passes.
 * - Pass 2: Mandatory Warm Placement (runs unconditionally even when Pass 1 reported all windows
 *   placed, using its own independent budget; activates each existing task and re-applies bounds
 *   without skipping even when task bounds appear to match).
 */
internal object WorkspaceDualPassPolicy {
    const val WARM_PASS_INITIAL_SETTLE_MS = 1_000L
    const val WARM_PASS_MAX_SETTLE_MS = 1_500L
    const val WARM_PASS_SETTLE_POLL_MS = 180L
    const val WARM_PASS_BUDGET_MS = 10_000L
    const val WARM_PASS_POST_ACTIVATE_DELAY_MS = 120L
    const val WARM_PASS_POST_GROUP_DELAY_MS = 280L
    const val WARM_PASS_PER_APP_RESIZE_WAIT_MS = 380L

    data class WarmPassAppStatus(
        val eligible: Boolean,
        val activated: Boolean,
        val placed: Boolean,
        val outcome: AppLaunchOutcome,
    )

    data class WarmPassSummary(
        val activatedTasks: Int,
        val placedTasks: Int,
        val failedTasks: Int,
    )

    /**
     * Mandatory warm pass executes whenever Pass 1 was not aborted (e.g. DeX disconnect /
     * Shizuku loss) and at least one app is eligible — NEVER skipped just because Pass 1
     * reported all windows as LAUNCHED_AND_PLACED.
     */
    fun shouldRunWarmPass(
        abortedReason: String,
        eligibleAppCount: Int,
    ): Boolean = abortedReason.isEmpty() && eligibleAppCount > 0

    /**
     * Keeps the transition settle wait inside [minWaitMs]..[maxWaitMs]: finishes at [minWaitMs]
     * when idle, and extends only while the display still reports an active window transition.
     */
    fun shouldExtendWarmSettle(
        elapsedSettleMs: Long,
        transitionActive: Boolean,
        minWaitMs: Long = WARM_PASS_INITIAL_SETTLE_MS,
        maxWaitMs: Long = WARM_PASS_MAX_SETTLE_MS,
    ): Boolean {
        if (elapsedSettleMs < minWaitMs) return true
        return elapsedSettleMs < maxWaitMs && transitionActive
    }

    /**
     * In Pass 2 (Mandatory Warm Placement), always re-apply freeform bounds even when
     * ActivityTaskManager already reports matching bounds, to force WMShell/One UI commit.
     */
    fun shouldForceReapplyInWarmPass(
        requestedMode: Int,
        requestedBounds: PixelRect?,
    ): Boolean = requestedMode == WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM && requestedBounds != null

    /** Computes honest aggregate Pass 2 counters across all profile apps. */
    fun summarizeWarmPass(statuses: List<WarmPassAppStatus>): WarmPassSummary {
        var activated = 0
        var placed = 0
        var failed = 0
        for (s in statuses) {
            if (!s.eligible) continue
            if (s.activated) activated++
            if (s.placed) placed++
            if (s.outcome != AppLaunchOutcome.LAUNCHED_AND_PLACED) failed++
        }
        return WarmPassSummary(
            activatedTasks = activated,
            placedTasks = placed,
            failedTasks = failed,
        )
    }
}

/**
 * Pure policy for DEV10 DeX Minimize-All before automatic workspace launch.
 * Never targets phone display (0), other displays, Desk containers, already-minimized tasks,
 * DeX Launcher, System UI, or core Android/Samsung system components.
 */
internal object WorkspaceMinimizePolicy {
    const val MINIMIZE_WAIT_BUDGET_MS = 2_000L
    const val MINIMIZE_TOTAL_BUDGET_MS = 4_500L
    const val MINIMIZE_SETTLE_DELAY_MS = 250L
    const val MAX_MINIMIZE_VERIFY_READS = 2

    enum class WmShellArgKind {
        NONE,
        TASK_ID,
        DESK_ID,
        DISPLAY_ID,
        TASK_AND_DESK,
        UNKNOWN,
    }

    data class WmShellCommandSpec(
        val name: String,
        val argKind: WmShellArgKind,
    )

    data class WmShellCommandProbe(
        val batchCommand: WmShellCommandSpec?,
        val singleTaskCommand: WmShellCommandSpec?,
        val discoveredCommandNames: List<String>,
    )

    private val COMMAND_LINE_PATTERN = Regex("""^([a-zA-Z][a-zA-Z0-9_-]*)(?:\s+(.*))?$""")
    private val PROSE_FIRST_TOKENS = setOf(
        "usage", "note", "notes", "example", "examples", "warning", "error",
        "available", "options", "commands", "command", "service", "help",
        "desktopmode", "wmshell", "syntax", "arguments", "args", "description",
    )
    private val SHELL_REJECTION_TOKENS = listOf(
        "invalid", "unknown", "not implemented", "not supported", "unsupported",
        "permission denial", "securityexception", "exception", "error:", "failed",
        "usage:", "no task", "no desk", "cannot ", "could not", "unable to",
        "missing ", "expected ", "help:",
    )

    private val PROTECTED_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.sec.android.app.launcher",
        "com.sec.android.app.desktoplauncher",
        "com.sec.android.desktopmode.uiservice",
        "com.samsung.android.desktopmode",
        "com.samsung.android.app.cocktailbarservice",
        "com.samsung.android.app.taskedge",
        "com.samsung.android.honeyboard",
        "com.samsung.android.app.spage",
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher",
        "com.android.launcher2",
        "com.android.launcher3",
    )

    fun isProtectedSystemPackage(packageName: String): Boolean {
        val pkg = packageName.trim().lowercase(java.util.Locale.ROOT)
        if (pkg.isEmpty()) return true
        if (pkg in PROTECTED_PACKAGES) return true
        if (pkg.startsWith("com.sec.android.app.desktoplauncher")) return true
        if (pkg.startsWith("com.sec.android.desktopmode.")) return true
        if (pkg.startsWith("com.android.systemui")) return true
        return false
    }

    /**
     * Selects visible leaf standard user app tasks strictly on [targetDisplayId] (must be > 0,
     * never the phone screen or another display).
     */
    fun selectTasksToMinimize(
        tasks: List<WorkspaceTaskParser.ParsedTask>,
        targetDisplayId: Int,
    ): List<WorkspaceTaskParser.ParsedTask> {
        if (targetDisplayId <= 0) return emptyList()
        return tasks.filter { task ->
            task.displayId == targetDisplayId &&
                task.isStandardUserTask &&
                !task.isMinimizedDesk &&
                (task.visible || task.visibleRequested) &&
                !isProtectedSystemPackage(task.packageName)
        }
    }

    /**
     * Independently verifies that a task was minimized (NOT closed/removed) on the target display.
     * Requires the task to still exist in `dumpsys activity activities` and be inside MinimizedDesk
     * or no longer visible/visibleRequested.
     */
    fun isTaskConfirmedMinimized(taskAfter: WorkspaceTaskParser.ParsedTask?): Boolean {
        if (taskAfter == null) return false
        return taskAfter.isMinimizedDesk || (!taskAfter.visible && !taskAfter.visibleRequested)
    }

    /**
     * Strictly parses WMShell `desktopmode` help output by matching ONLY the exact leading
     * command token of each line (never substring `.contains()`!). Distinguishes batch commands
     * (`minimizeAll`, `minimizeAllTasks`, `minimizeTasks`, `minimizeDesk`) from single-task
     * `minimizeTask`, rejects `unminimize*` / prose lines, and captures expected arg kind.
     */
    fun parseWmShellMinimizeCommands(helpOutput: String): WmShellCommandProbe {
        if (helpOutput.isBlank()) {
            return WmShellCommandProbe(batchCommand = null, singleTaskCommand = null, discoveredCommandNames = emptyList())
        }
        var batchCmd: WmShellCommandSpec? = null
        var singleCmd: WmShellCommandSpec? = null
        val discovered = LinkedHashSet<String>()

        for (rawLine in helpOutput.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val match = COMMAND_LINE_PATTERN.matchEntire(line) ?: continue
            val token = match.groupValues[1]
            val lowerToken = token.lowercase(java.util.Locale.ROOT)
            if (lowerToken in PROSE_FIRST_TOKENS) continue
            // Reject headers/labels where token is followed immediately by ':' (e.g. "Note: ...").
            if (line.length > token.length && line[token.length] == ':') continue

            val rest = match.groupValues.getOrNull(2).orEmpty()
            // Ignore description tail after " - " or " : " when determining parameter syntax.
            val argsPart = rest.substringBefore(" - ").substringBefore("\t").trim().lowercase(java.util.Locale.ROOT)

            if (discovered.size < 16 && lowerToken != "service" && !lowerToken.startsWith("com")) {
                discovered.add(token)
            }

            if (lowerToken.contains("unminimize") || lowerToken.contains("restore")) continue

            when (lowerToken) {
                "minimizetask" -> {
                    val argKind = classifyWmShellArgKind(argsPart, defaultKind = WmShellArgKind.TASK_ID)
                    if (argKind == WmShellArgKind.TASK_ID || argKind == WmShellArgKind.TASK_AND_DESK) {
                        singleCmd = WmShellCommandSpec(name = token, argKind = argKind)
                    }
                }
                "minimizealltasks", "minimizeall", "minimizetasks", "minimizedesk" -> {
                    val argKind = classifyWmShellArgKind(
                        argsPart,
                        defaultKind = if (lowerToken == "minimizedesk") WmShellArgKind.DESK_ID else WmShellArgKind.UNKNOWN,
                    )
                    if (argKind != WmShellArgKind.UNKNOWN && batchCmd == null) {
                        batchCmd = WmShellCommandSpec(name = token, argKind = argKind)
                    }
                }
            }
        }
        return WmShellCommandProbe(
            batchCommand = batchCmd,
            singleTaskCommand = singleCmd,
            discoveredCommandNames = discovered.toList(),
        )
    }

    private fun classifyWmShellArgKind(argsPart: String, defaultKind: WmShellArgKind): WmShellArgKind {
        if (argsPart.isEmpty()) return if (defaultKind == WmShellArgKind.UNKNOWN) WmShellArgKind.NONE else defaultKind
        val hasTask = argsPart.contains("taskid") || argsPart.contains("<task>") || argsPart.contains("[taskid]")
        val hasDesk = argsPart.contains("deskid") || argsPart.contains("<desk>") || argsPart.contains("[deskid]")
        val hasDisplay = argsPart.contains("displayid") || argsPart.contains("<display>") || argsPart.contains("[displayid]")
        return when {
            hasTask && hasDesk -> WmShellArgKind.TASK_AND_DESK
            hasTask -> WmShellArgKind.TASK_ID
            hasDisplay && !hasDesk -> WmShellArgKind.DISPLAY_ID
            hasDesk && !hasDisplay -> WmShellArgKind.DESK_ID
            argsPart.startsWith("-") -> defaultKind
            else -> WmShellArgKind.UNKNOWN
        }
    }

    /** Backwards-compatible exact single-task command lookup (never substring-matches!). */
    fun detectSupportedWmShellMinimizeCommand(helpOutput: String): String? =
        parseWmShellMinimizeCommands(helpOutput).singleTaskCommand?.name

    /** Strictly validates shell command exit code and output (rejects usage/help/error text even on exit 0). */
    fun isShellCommandAccepted(exitCode: Int, output: String): Boolean {
        if (exitCode != 0) return false
        val lower = output.lowercase(java.util.Locale.ROOT)
        return SHELL_REJECTION_TOKENS.none { lower.contains(it) }
    }

    /** Strictly validates reflective Binder return values (never ignores false or negative status codes). */
    fun isBinderReturnAccepted(returnType: Class<*>, returnValue: Any?): Boolean = when (returnType) {
        Void.TYPE, Void::class.java -> true
        Boolean::class.javaPrimitiveType, java.lang.Boolean::class.java -> returnValue == true
        Int::class.javaPrimitiveType, java.lang.Integer::class.java -> (returnValue as? Int ?: -1) >= 0
        Long::class.javaPrimitiveType, java.lang.Long::class.java -> (returnValue as? Long ?: -1L) >= 0L
        else -> false
    }

    /**
     * DEV12 shared gate for manual and automatic workspace launches:
     * runs Minimize-All once per launch session on secondary DeX displays only (never phone display 0,
     * never twice when a report is already supplied, and never when no installable app exists).
     */
    fun shouldMinimizeBeforeLaunch(
        existingMinimizeReport: MinimizeAllReport?,
        targetDisplayId: Int,
        hasInstallableApp: Boolean,
    ): Boolean = existingMinimizeReport == null && targetDisplayId > 0 && hasInstallableApp
}
