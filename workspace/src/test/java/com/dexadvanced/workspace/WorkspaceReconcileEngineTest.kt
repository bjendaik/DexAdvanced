package com.dexadvanced.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DEV6 regression unit tests covering stabilization resets, late-appearing tasks,
 * trampoline transitions, bounds reversion, reconciliation stop conditions, unreadable
 * final snapshots, strict fullscreen verification, firmware min-size clamping, and Desk-aware selection.
 */
class WorkspaceReconcileEngineTest {

    private fun task(
        taskId: Int = 100,
        displayId: Int = 4,
        rootTaskId: Int = 54421,
        pkg: String = "com.example.app",
        cls: String = "com.example.app.MainActivity",
        mode: String = "freeform",
        bounds: PixelRect? = PixelRect(0, 0, 960, 1024),
        visible: Boolean = true,
        minimized: Boolean = false,
        minWidth: Int = -1,
        minHeight: Int = -1,
    ) = WorkspaceTaskParser.ParsedTask(
        taskId = taskId,
        displayId = displayId,
        rootTaskId = rootTaskId,
        packageName = pkg,
        className = cls,
        component = "$pkg/$cls",
        type = "standard",
        windowingMode = mode,
        bounds = bounds,
        visible = visible,
        resizeMode = "",
        isDeskOrContainer = false,
        isMinimizedDesk = minimized,
        isLeafTask = true,
        minWidth = minWidth,
        minHeight = minHeight,
    )

    @Test
    fun stabilityResetsWhenTaskIdChangesAfterAlreadyStabilized() {
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        val t1 = task(taskId = 100)
        assertFalse(tracker.observe(t1, targetDisplayId = 4, dumpReadable = true, elapsedMs = 140L).stabilized)
        assertTrue(tracker.observe(t1, targetDisplayId = 4, dumpReadable = true, elapsedMs = 280L).stabilized)

        // Task ID changes (e.g., trampoline spawned a replacement task) -> MUST reset stabilized to false!
        val t2 = task(taskId = 205)
        val obs = tracker.observe(t2, targetDisplayId = 4, dumpReadable = true, elapsedMs = 420L)
        assertFalse(obs.stabilized)
        assertEquals("task_id_changed", obs.resetReason)
        assertEquals(1, tracker.taskIdChanges)

        // Re-stabilizes only after a consecutive matching snapshot of the new task
        val obs2 = tracker.observe(t2, targetDisplayId = 4, dumpReadable = true, elapsedMs = 560L)
        assertTrue(obs2.stabilized)
        assertEquals(560L, tracker.stabilizeWaitMs)
    }

    @Test
    fun stabilityResetsWhenTaskDisappearsAndReappears() {
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        val t1 = task(taskId = 100)
        tracker.observe(t1, 4, true, 140L)
        assertTrue(tracker.observe(t1, 4, true, 280L).stabilized)

        // Task disappears from dumpsys -> stabilized cleared and stale lastTask cleared
        val disappeared = tracker.observe(null, 4, true, 420L)
        assertFalse(disappeared.stabilized)
        assertEquals(0, disappeared.stableStreak)
        assertEquals("task_disappeared", disappeared.resetReason)
        assertEquals(null, tracker.lastTask)

        // Reappears -> needs 2 consecutive matching snapshots again
        assertFalse(tracker.observe(t1, 4, true, 560L).stabilized)
        assertTrue(tracker.observe(t1, 4, true, 700L).stabilized)
    }

    @Test
    fun stabilityResetsAcrossTrampolineComponentDeskModeBoundsAndMinimizedTransitions() {
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        val splash = task(taskId = 300, cls = "com.example.app.SplashActivity")
        tracker.observe(splash, 4, true, 100L)
        assertTrue(tracker.observe(splash, 4, true, 240L).stabilized)

        // Splash -> MainActivity transition resets stability and increments componentChanges
        val main = splash.copy(className = "com.example.app.HomeActivity", component = "com.example.app/com.example.app.HomeActivity")
        val compObs = tracker.observe(main, 4, true, 380L)
        assertFalse(compObs.stabilized)
        assertEquals("component_changed", compObs.resetReason)
        assertEquals(1, tracker.componentChanges)

        // Desk change resets stability
        val otherDesk = main.copy(rootTaskId = 54999)
        assertEquals("desk_changed", tracker.observe(otherDesk, 4, true, 520L).resetReason)

        // Bounds change during stabilization resets stability
        val shiftedBounds = otherDesk.copy(bounds = PixelRect(120, 80, 1200, 960))
        assertEquals("bounds_changed", tracker.observe(shiftedBounds, 4, true, 660L).resetReason)

        // Windowing mode change resets stability
        val fullMode = shiftedBounds.copy(windowingMode = "fullscreen")
        assertEquals("mode_changed", tracker.observe(fullMode, 4, true, 800L).resetReason)

        // Minimized task cannot be marked stabilized
        val minimized = fullMode.copy(isMinimizedDesk = true)
        assertEquals("task_minimized", tracker.observe(minimized, 4, true, 940L).resetReason)
        assertFalse(tracker.stabilized)

        // Unreadable dumpsys also resets stability
        assertEquals("dumpsys_unreadable", tracker.observe(null, 4, false, 1080L).resetReason)
        assertFalse(tracker.stabilized)
    }

    @Test
    fun adaptiveStabilizationExitsFastWhenReadyAndExtendsForSlowApps() {
        // Fast apps all stabilized at 420ms -> exit immediately!
        assertFalse(
            WorkspaceReconcilePolicy.shouldContinueStabilizing(
                elapsedMs = 420L,
                allTrackedStabilized = true,
                anyMissingOrTransitioning = false,
                anyAppStillUnseen = false,
            ),
        )

        // Slow app still unseen at 3,200ms (past base 2,400ms, under max 5,200ms) -> keep waiting adaptively!
        assertTrue(
            WorkspaceReconcilePolicy.shouldContinueStabilizing(
                elapsedMs = 3_200L,
                allTrackedStabilized = false,
                anyMissingOrTransitioning = true,
                anyAppStillUnseen = true,
            ),
        )

        // Exceeded max adaptive cap -> stop waiting and move on to Stage 4/5
        assertFalse(
            WorkspaceReconcilePolicy.shouldContinueStabilizing(
                elapsedMs = 5_300L,
                allTrackedStabilized = false,
                anyMissingOrTransitioning = true,
                anyAppStillUnseen = true,
            ),
        )
    }

    @Test
    fun reconciliationDoesNotStopEarlyWhenAdjustedIsZeroButLateTaskIsPending() {
        val action = WorkspaceReconcilePolicy.decideNextReconcileAction(
            passNumber = 1,
            maxPasses = 4,
            remainingBudgetMs = 4_000L,
            adjustedInPass = 0,
            passStates = listOf(
                WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK,
                WorkspaceReconcilePolicy.AppPassState.WAITING_LATE_TASK,
            ),
        )
        assertEquals(WorkspaceReconcilePolicy.LoopAction.WAIT_FOR_LATE_TASKS, action)
    }

    @Test
    fun reconciliationContinuesToVerifyAfterBoundsAdjustmentAndStopsWhenAllVerified() {
        val afterAdjust = WorkspaceReconcilePolicy.decideNextReconcileAction(
            passNumber = 1,
            maxPasses = 4,
            remainingBudgetMs = 3_500L,
            adjustedInPass = 1,
            passStates = listOf(
                WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK,
                WorkspaceReconcilePolicy.AppPassState.NEEDS_ADJUSTMENT,
            ),
        )
        assertEquals(WorkspaceReconcilePolicy.LoopAction.CONTINUE_AFTER_ADJUSTMENTS, afterAdjust)

        // On pass 2, all apps verified OK and 0 adjustments -> stop cleanly!
        val allGood = WorkspaceReconcilePolicy.decideNextReconcileAction(
            passNumber = 2,
            maxPasses = 4,
            remainingBudgetMs = 3_000L,
            adjustedInPass = 0,
            passStates = listOf(
                WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK,
                WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK,
            ),
        )
        assertEquals(WorkspaceReconcilePolicy.LoopAction.STOP_ALL_VERIFIED_STABLE, allGood)

        // Budget exhausted stops safely without infinite looping
        val outOfBudget = WorkspaceReconcilePolicy.decideNextReconcileAction(
            passNumber = 2,
            maxPasses = 4,
            remainingBudgetMs = 200L,
            adjustedInPass = 1,
            passStates = listOf(WorkspaceReconcilePolicy.AppPassState.NEEDS_ADJUSTMENT),
        )
        assertEquals(WorkspaceReconcilePolicy.LoopAction.STOP_BUDGET_EXHAUSTED, outOfBudget)
    }

    @Test
    fun finalSnapshotUnreadableNeverReportsSuccessAndReportsUnverified() {
        val res = WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
            started = true,
            targetDisplayId = 4,
            requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
            requestedBounds = PixelRect(0, 0, 960, 1024),
            verifiedTask = null,
            dumpsysReadable = false,
            resizeAttempted = true,
        )
        assertEquals(AppLaunchOutcome.LAUNCHED_UNVERIFIED, res.outcome)
        assertEquals("final_dumpsys_unreadable", res.reason)
    }

    @Test
    fun fullscreenRequestVerifiesActualWindowingModeAndRejectsFreeform() {
        val freeformTask = task(displayId = 0, mode = "freeform", bounds = PixelRect(100, 100, 900, 1600))
        val wrongMode = WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
            started = true,
            targetDisplayId = 0,
            requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FULLSCREEN,
            requestedBounds = null,
            verifiedTask = freeformTask,
        )
        assertEquals(AppLaunchOutcome.LAUNCHED_MISPLACED, wrongMode.outcome)
        assertEquals("mode_freeform_expected_fullscreen", wrongMode.reason)

        val trueFullscreen = freeformTask.copy(windowingMode = "fullscreen")
        val ok = WorkspaceTaskParser.classifyPlacementOutcomeDetailed(
            started = true,
            targetDisplayId = 0,
            requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FULLSCREEN,
            requestedBounds = null,
            verifiedTask = trueFullscreen,
        )
        assertEquals(AppLaunchOutcome.LAUNCHED_AND_PLACED, ok.outcome)
        assertEquals("ok_fullscreen", ok.reason)
    }

    @Test
    fun distinguishesTrueFirmwareMinSizeClampFromUnappliedResizeMismatch() {
        val requested = PixelRect(0, 0, 640, 1024)
        val workArea = PixelRect(0, 0, 1920, 1024)

        // Larger window anchored at (0,0) WITHOUT explicit minWidth and WITHOUT repeated unchanged convergence -> MISPLACED (not assumed firmware clamp!)
        val unconfirmedWide = task(bounds = PixelRect(0, 0, 1000, 1024), minWidth = -1)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_MISPLACED,
            WorkspaceTaskParser.classifyPlacementOutcome(
                started = true,
                targetDisplayId = 4,
                requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = requested,
                verifiedTask = unconfirmedWide,
                resizeAttempted = true,
                workArea = workArea,
                repeatedUnchangedResizeBounds = false,
            ),
        )

        // Confirmed repeated convergence on exact same anchored wider bounds -> SIZE_CONSTRAINED
        assertEquals(
            AppLaunchOutcome.LAUNCHED_SIZE_CONSTRAINED,
            WorkspaceTaskParser.classifyPlacementOutcome(
                started = true,
                targetDisplayId = 4,
                requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = requested,
                verifiedTask = unconfirmedWide,
                resizeAttempted = true,
                workArea = workArea,
                repeatedUnchangedResizeBounds = true,
            ),
        )

        // Explicit minWidth reported by firmware -> SIZE_CONSTRAINED
        val explicitMin = unconfirmedWide.copy(minWidth = 980)
        assertEquals(
            AppLaunchOutcome.LAUNCHED_SIZE_CONSTRAINED,
            WorkspaceTaskParser.classifyPlacementOutcome(
                started = true,
                targetDisplayId = 4,
                requestedWindowingMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = requested,
                verifiedTask = explicitMin,
                resizeAttempted = true,
                workArea = workArea,
                repeatedUnchangedResizeBounds = false,
            ),
        )
    }

    @Test
    fun selectBestTaskPrefersActiveDeskAndMatchingComponentOverOtherWindowsOfSamePackage() {
        val wrongDeskTask = task(
            taskId = 500,
            displayId = 4,
            rootTaskId = 54000,
            pkg = "com.example.browser",
            cls = "com.example.browser.PopupActivity",
        )
        val activeDeskMatchingTask = task(
            taskId = 501,
            displayId = 4,
            rootTaskId = 54421,
            pkg = "com.example.browser",
            cls = "com.example.browser.MainActivity",
            visible = false, // occluded by another window on DeX — must still be selected!
        )
        val chosen = WorkspaceTaskParser.selectBestTask(
            tasks = listOf(wrongDeskTask, activeDeskMatchingTask),
            packageName = "com.example.browser",
            className = "com.example.browser.MainActivity",
            preferredDisplayId = 4,
            preferredTaskId = 500,
            preLaunchTaskIds = setOf(500),
            targetDeskId = 54421,
        )
        assertNotNull(chosen)
        assertEquals(501, chosen!!.taskId)
    }
}
