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

    private val _resetReasons = mutableListOf<String>()
    val resetReasons: List<String> get() = _resetReasons

    fun observe(
        task: WorkspaceTaskParser.ParsedTask?,
        targetDisplayId: Int,
        dumpReadable: Boolean,
        elapsedMs: Long,
    ): Observation {
        val wasStabilized = stabilized
        val prev = lastTask

        if (!dumpReadable) {
            return resetStability(
                newTask = null,
                newStreak = 0,
                reason = "dumpsys_unreadable",
                recordReason = wasStabilized || prev != null,
            )
        }

        if (task == null) {
            return resetStability(
                newTask = null,
                newStreak = 0,
                reason = "task_disappeared",
                recordReason = wasStabilized || prev != null,
            )
        }

        if (task.isMinimizedDesk) {
            if (prev != null && prev.taskId != task.taskId) taskIdChanges++
            if (prev != null && prev.component.isNotEmpty() && task.component.isNotEmpty() && prev.component != task.component) {
                componentChanges++
            }
            return resetStability(
                newTask = task,
                newStreak = 0,
                reason = "task_minimized",
                recordReason = wasStabilized || (prev != null && !prev.isMinimizedDesk),
            )
        }

        if (prev == null) {
            lastTask = task
            stableStreak = 1
            stabilized = false
            return Observation(stabilized = false, stableStreak = 1, resetReason = null)
        }

        val changeReason = detectChangeReason(prev, task)
        if (changeReason != null) {
            if (prev.taskId != task.taskId) taskIdChanges++
            if (prev.component.isNotEmpty() && task.component.isNotEmpty() && prev.component != task.component) {
                componentChanges++
            }
            return resetStability(
                newTask = task,
                newStreak = 1,
                reason = changeReason,
                recordReason = true,
            )
        }

        // Snapshot matches previous snapshot across all tracked dimensions.
        lastTask = task
        val hasRequiredBounds = task.bounds != null || task.displayId != targetDisplayId
        if (!hasRequiredBounds) {
            return resetStability(
                newTask = task,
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

    private fun detectChangeReason(
        prev: WorkspaceTaskParser.ParsedTask,
        cur: WorkspaceTaskParser.ParsedTask,
    ): String? = when {
        prev.taskId != cur.taskId -> "task_id_changed"
        prev.component != cur.component -> "component_changed"
        prev.displayId != cur.displayId -> "display_changed"
        prev.rootTaskId != cur.rootTaskId -> "desk_changed"
        !prev.windowingMode.equals(cur.windowingMode, ignoreCase = true) -> "mode_changed"
        prev.isMinimizedDesk != cur.isMinimizedDesk -> "minimized_changed"
        prev.bounds != cur.bounds -> "bounds_changed"
        else -> null
    }

    private fun resetStability(
        newTask: WorkspaceTaskParser.ParsedTask?,
        newStreak: Int,
        reason: String,
        recordReason: Boolean,
    ): Observation {
        lastTask = newTask
        stableStreak = newStreak
        stabilized = false
        if (recordReason && _resetReasons.size < 8) {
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
 * Pure decision helper for adaptive stabilization timeout and group reconciliation termination.
 */
internal object WorkspaceReconcilePolicy {
    const val BASE_STABILIZE_MS = 2_400L
    const val MAX_ADAPTIVE_STABILIZE_MS = 5_200L
    const val TOTAL_RECONCILE_BUDGET_MS = 9_500L
    const val MAX_RECONCILE_PASSES = 4
    const val MAX_ADJUSTMENTS_PER_APP = 3

    enum class AppPassState {
        VERIFIED_OK,
        WAITING_LATE_TASK,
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
     * Decides the next group reconciliation action after inspecting all apps in [passStates].
     * Never stops early simply because `adjustedInPass == 0` when late tasks are still pending,
     * and requires a clean verification pass after any adjustments to catch post-resize bounds reversion.
     */
    fun decideNextReconcileAction(
        passNumber: Int,
        maxPasses: Int = MAX_RECONCILE_PASSES,
        remainingBudgetMs: Long,
        adjustedInPass: Int,
        passStates: List<AppPassState>,
    ): LoopAction {
        val hasWaitingLate = passStates.any { it == AppPassState.WAITING_LATE_TASK }
        val hasNeedsAdjust = passStates.any { it == AppPassState.NEEDS_ADJUSTMENT }
        val allVerifiedOk = passStates.isNotEmpty() && passStates.all { it == AppPassState.VERIFIED_OK }

        if (adjustedInPass == 0 && !hasWaitingLate && !hasNeedsAdjust) {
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
            hasNeedsAdjust -> LoopAction.VERIFY_ONCE_MORE_AFTER_ADJUSTMENTS
            else -> LoopAction.STOP_ALL_SETTLED_OR_TERMINAL
        }
    }
}
