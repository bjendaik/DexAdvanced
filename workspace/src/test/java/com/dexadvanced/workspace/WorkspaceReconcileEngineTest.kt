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

    @Test
    fun postPlacementStabilityResetsOnActionRootTaskChangeAndWindowFrameMismatch() {
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        val preResize = task(taskId = 500, rootTaskId = 500, mode = "fullscreen", bounds = PixelRect(0, 0, 1920, 1080))
        tracker.observe(preResize, targetDisplayId = 4, dumpReadable = true, elapsedMs = 150L)
        assertTrue(tracker.observe(preResize, targetDisplayId = 4, dumpReadable = true, elapsedMs = 300L).stabilized)

        // Explicit placement reset: pre-resize stability must NEVER carry over!
        tracker.resetForAction("stage4_place")
        assertFalse(tracker.stabilized)
        assertEquals(0, tracker.stableStreak)

        // Post-placement snapshot 1: freeform bounds match, rootTaskId still standalone -> not stabilized yet
        val freeform1 = task(taskId = 500, rootTaskId = 500, mode = "freeform", bounds = PixelRect(1043, 104, 1693, 502))
        val obs1 = tracker.observe(
            task = freeform1,
            targetDisplayId = 4,
            dumpReadable = true,
            elapsedMs = 600L,
            targetDeskId = -1,
            windowFrame = PixelRect(1043, 144, 1693, 502),
            windowFrameStatus = "matched",
        )
        assertFalse(obs1.stabilized)

        // Root task ID changes while taskId stays identical (even with targetDeskId = -1!) -> resets stability!
        val reparented = freeform1.copy(rootTaskId = 59001, bounds = PixelRect(1270, 146, 1920, 544))
        val obs2 = tracker.observe(
            task = reparented,
            targetDisplayId = 4,
            dumpReadable = true,
            elapsedMs = 850L,
            targetDeskId = -1,
            windowFrame = PixelRect(1270, 186, 1920, 544),
            windowFrameStatus = "matched",
        )
        assertFalse(obs2.stabilized)
        assertEquals(1, tracker.rootTaskChanges)
        assertEquals("desk_changed", obs2.resetReason)

        // Even when task bounds match, a window frame offset mismatch blocks stabilization!
        val corrected = reparented.copy(bounds = PixelRect(1043, 104, 1693, 502))
        val obsMismatch = tracker.observe(
            task = corrected,
            targetDisplayId = 4,
            dumpReadable = true,
            elapsedMs = 1100L,
            targetDeskId = -1,
            windowFrame = PixelRect(1270, 186, 1920, 544),
            windowFrameStatus = "frame_offset_mismatch",
        )
        assertFalse(obsMismatch.stabilized)
        assertEquals("window_frame_mismatch", obsMismatch.resetReason)

        // Once frame aligns (e.g. after activation), two consecutive matching snapshots stabilize cleanly
        assertFalse(
            tracker.observe(
                corrected,
                targetDisplayId = 4,
                dumpReadable = true,
                elapsedMs = 1350L,
                targetDeskId = -1,
                windowFrame = PixelRect(1043, 144, 1693, 502),
                windowFrameStatus = "matched",
            ).stabilized,
        )
        assertTrue(
            tracker.observe(
                corrected,
                targetDisplayId = 4,
                dumpReadable = true,
                elapsedMs = 1600L,
                targetDeskId = -1,
                windowFrame = PixelRect(1043, 144, 1693, 502),
                windowFrameStatus = "matched",
            ).stabilized,
        )
    }

    @Test
    fun reconcilePolicyDoesNotStopEarlyWhileWaitingForPostPlacementStability() {
        val action = WorkspaceReconcilePolicy.decideNextReconcileAction(
            passNumber = 1,
            maxPasses = 5,
            remainingBudgetMs = 5_000L,
            adjustedInPass = 0,
            passStates = listOf(
                WorkspaceReconcilePolicy.AppPassState.VERIFIED_OK,
                WorkspaceReconcilePolicy.AppPassState.WAITING_STABILIZATION,
            ),
        )
        assertEquals(WorkspaceReconcilePolicy.LoopAction.VERIFY_ONCE_MORE_AFTER_ADJUSTMENTS, action)
    }

    @Test
    fun selectiveActivationTriggersForStandaloneRootTransitionAndFrameMismatchNotSettledApps() {
        val settled = task(taskId = 601, rootTaskId = 59001, mode = "freeform", visible = true)
        assertFalse(
            WorkspaceReconcilePolicy.shouldActivateForTransitionSync(
                task = settled,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                targetDeskId = -1,
                modeJustChanged = false,
                rootTaskChanged = false,
                frameStatus = "matched",
                windowFocused = true,
                siblingSharedRootTaskId = 59001,
            ),
        )

        // Standalone root task (rootTaskId == taskId) when siblings share another container and Desk ID is unknown
        val standalone = task(taskId = 602, rootTaskId = 602, mode = "freeform", visible = true)
        assertTrue(
            WorkspaceReconcilePolicy.shouldActivateForTransitionSync(
                task = standalone,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                targetDeskId = -1,
                modeJustChanged = false,
                rootTaskChanged = false,
                frameStatus = "matched",
                windowFocused = false,
                siblingSharedRootTaskId = 59001,
            ),
        )

        // Frame offset mismatch triggers selective activation
        assertTrue(
            WorkspaceReconcilePolicy.shouldActivateForTransitionSync(
                task = settled,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                targetDeskId = -1,
                modeJustChanged = false,
                rootTaskChanged = false,
                frameStatus = "frame_offset_mismatch",
                windowFocused = false,
                siblingSharedRootTaskId = 59001,
            ),
        )
    }

    @Test
    fun stage6RecoveryHandlesExistingMisplacedRootChangedFrameOffsetAndUnreadableFrame() {
        val targetBounds = PixelRect(1043, 104, 1693, 502)
        val misplacedExisting = task(taskId = 700, rootTaskId = 59001, mode = "freeform", bounds = PixelRect(1270, 146, 1920, 544))

        // Existing task whose bounds shifted (NOT null!) -> PLACE_AND_ACTIVATE
        assertEquals(
            WorkspaceReconcilePolicy.Stage6RecoveryAction.PLACE_AND_ACTIVATE,
            WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                started = true,
                freshTask = misplacedExisting,
                targetDisplayId = 4,
                targetDeskId = -1,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = targetBounds,
                frameStatus = "matched",
                rootTaskChangedSinceLastCheck = false,
                postPlacementStable = false,
                adjustmentCount = 1,
                activationCount = 0,
                remainingBudgetMs = 2_000L,
            ),
        )

        // Compliant task whose rootTaskId changed since last check -> PLACE_AND_ACTIVATE
        val compliant = misplacedExisting.copy(bounds = targetBounds)
        assertEquals(
            WorkspaceReconcilePolicy.Stage6RecoveryAction.PLACE_AND_ACTIVATE,
            WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                started = true,
                freshTask = compliant,
                targetDisplayId = 4,
                targetDeskId = -1,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = targetBounds,
                frameStatus = "matched",
                rootTaskChangedSinceLastCheck = true,
                postPlacementStable = true,
                adjustmentCount = 1,
                activationCount = 0,
                remainingBudgetMs = 2_000L,
            ),
        )

        // Compliant task bounds with window frame offset -> ACTIVATE_ONLY (no redundant resize!)
        assertEquals(
            WorkspaceReconcilePolicy.Stage6RecoveryAction.ACTIVATE_ONLY,
            WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                started = true,
                freshTask = compliant,
                targetDisplayId = 4,
                targetDeskId = -1,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = targetBounds,
                frameStatus = "frame_offset_mismatch",
                rootTaskChangedSinceLastCheck = false,
                postPlacementStable = false,
                adjustmentCount = 1,
                activationCount = 0,
                remainingBudgetMs = 2_000L,
            ),
        )

        // Compliant & post-placement stable task with unreadable window frame -> NONE (no fake loop!)
        assertEquals(
            WorkspaceReconcilePolicy.Stage6RecoveryAction.NONE,
            WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                started = true,
                freshTask = compliant,
                targetDisplayId = 4,
                targetDeskId = -1,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = targetBounds,
                frameStatus = "unreadable",
                rootTaskChangedSinceLastCheck = false,
                postPlacementStable = true,
                adjustmentCount = 1,
                activationCount = 0,
                remainingBudgetMs = 2_000L,
            ),
        )

        // Budget exhausted -> NONE (prevents infinite loops / excessive waits)
        assertEquals(
            WorkspaceReconcilePolicy.Stage6RecoveryAction.NONE,
            WorkspaceReconcilePolicy.evaluateStage6RecoveryAction(
                started = true,
                freshTask = misplacedExisting,
                targetDisplayId = 4,
                targetDeskId = -1,
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = targetBounds,
                frameStatus = "frame_offset_mismatch",
                rootTaskChangedSinceLastCheck = true,
                postPlacementStable = false,
                adjustmentCount = 1,
                activationCount = 0,
                remainingBudgetMs = 500L,
            ),
        )
    }

    @Test
    fun stabilityTrackerStabilizesHonestlyWhenWindowFrameIsUnreadable() {
        val tracker = WorkspaceStabilityTracker(requiredStableSnapshots = 2)
        val t = task(taskId = 800, rootTaskId = 800, mode = "freeform", bounds = PixelRect(1043, 104, 1693, 502))
        assertFalse(tracker.observe(t, 4, true, 200L, targetDeskId = -1, windowFrame = null, windowFrameStatus = "unreadable").stabilized)
        assertTrue(tracker.observe(t, 4, true, 450L, targetDeskId = -1, windowFrame = null, windowFrameStatus = "unreadable").stabilized)
        assertEquals("unreadable", tracker.lastWindowFrameStatus)
    }

    @Test
    fun dualPassAlwaysRunsWarmPassWhenPass1NotAbortedAndStopsOnDisconnect() {
        // Must run unconditionally even when all 5 apps passed Pass 1 cleanly
        assertTrue(WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason = "", eligibleAppCount = 5))
        assertTrue(WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason = "", eligibleAppCount = 1))

        // Must NOT run when DeX disconnected / Shizuku lost / no eligible apps
        assertFalse(WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason = "aborted_display_disconnected", eligibleAppCount = 5))
        assertFalse(WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason = "aborted_shizuku_lost", eligibleAppCount = 3))
        assertFalse(WorkspaceDualPassPolicy.shouldRunWarmPass(abortedReason = "", eligibleAppCount = 0))
    }

    @Test
    fun dualPassSettleWaitStaysWithin800To1500MsRangeAndExtendsOnlyWhenTransitionActive() {
        assertTrue(WorkspaceDualPassPolicy.WARM_PASS_INITIAL_SETTLE_MS in 800L..1_500L)
        assertTrue(WorkspaceDualPassPolicy.WARM_PASS_MAX_SETTLE_MS in 800L..1_500L)
        assertTrue(WorkspaceDualPassPolicy.shouldExtendWarmSettle(elapsedSettleMs = 600L, transitionActive = false))
        assertFalse(WorkspaceDualPassPolicy.shouldExtendWarmSettle(elapsedSettleMs = 1_000L, transitionActive = false))
        assertTrue(WorkspaceDualPassPolicy.shouldExtendWarmSettle(elapsedSettleMs = 1_100L, transitionActive = true))
        assertFalse(WorkspaceDualPassPolicy.shouldExtendWarmSettle(elapsedSettleMs = 1_500L, transitionActive = true))
    }

    @Test
    fun dualPassForcesReapplyForFreeformBoundsAndSummarizesFiveAppProfileAccurately() {
        val bounds = PixelRect(1043, 104, 1693, 502)
        assertTrue(
            WorkspaceDualPassPolicy.shouldForceReapplyInWarmPass(
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FREEFORM,
                requestedBounds = bounds,
            ),
        )
        assertFalse(
            WorkspaceDualPassPolicy.shouldForceReapplyInWarmPass(
                requestedMode = WorkspaceLayoutEngine.WINDOWING_MODE_FULLSCREEN,
                requestedBounds = null,
            ),
        )

        // 5-app profile: 4 placed cleanly, 1 unverified/failed, plus 1 ineligible entry ignored
        val summary = WorkspaceDualPassPolicy.summarizeWarmPass(
            listOf(
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = true, activated = true, placed = true, outcome = AppLaunchOutcome.LAUNCHED_AND_PLACED),
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = true, activated = true, placed = true, outcome = AppLaunchOutcome.LAUNCHED_AND_PLACED),
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = true, activated = true, placed = true, outcome = AppLaunchOutcome.LAUNCHED_AND_PLACED),
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = true, activated = true, placed = true, outcome = AppLaunchOutcome.LAUNCHED_AND_PLACED),
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = true, activated = false, placed = false, outcome = AppLaunchOutcome.LAUNCHED_UNVERIFIED),
                WorkspaceDualPassPolicy.WarmPassAppStatus(eligible = false, activated = false, placed = false, outcome = AppLaunchOutcome.NOT_INSTALLED),
            ),
        )
        assertEquals(4, summary.activatedTasks)
        assertEquals(4, summary.placedTasks)
        assertEquals(1, summary.failedTasks)
    }

    @Test
    fun minimizePolicyTargetsOnlyVisibleUserTasksOnDexDisplayAndProtectsSystemComponents() {
        val dexVisibleUser = task(taskId = 1, displayId = 4, pkg = "com.example.browser", visible = true)
        val dexHiddenUser = task(taskId = 2, displayId = 4, pkg = "com.example.notes", visible = false)
        val dexMinimizedUser = task(taskId = 3, displayId = 4, pkg = "com.example.music", visible = true, minimized = true)
        val phoneVisibleUser = task(taskId = 4, displayId = 0, pkg = "com.example.chat", visible = true)
        val otherDisplayUser = task(taskId = 5, displayId = 7, pkg = "com.example.maps", visible = true)
        val dexLauncher = task(taskId = 6, displayId = 4, pkg = "com.sec.android.app.desktoplauncher", visible = true)
        val systemUi = task(taskId = 7, displayId = 4, pkg = "com.android.systemui", visible = true)
        val deskModeService = task(taskId = 8, displayId = 4, pkg = "com.sec.android.desktopmode.uiservice", visible = true)

        val all = listOf(
            dexVisibleUser, dexHiddenUser, dexMinimizedUser,
            phoneVisibleUser, otherDisplayUser,
            dexLauncher, systemUi, deskModeService,
        )

        // Display 0 (phone) MUST NEVER return any tasks to minimize
        assertTrue(WorkspaceMinimizePolicy.selectTasksToMinimize(all, targetDisplayId = 0).isEmpty())
        assertTrue(WorkspaceMinimizePolicy.selectTasksToMinimize(all, targetDisplayId = -1).isEmpty())

        // On target DeX display 4, only the visible standard user task is selected
        val selected = WorkspaceMinimizePolicy.selectTasksToMinimize(all, targetDisplayId = 4)
        assertEquals(listOf(1), selected.map { it.taskId })
    }

    @Test
    fun minimizePolicyVerifiesTaskRemainedAliveAndDetectsWmShellCommand() {
        // Closed/missing task (null) MUST NOT count as minimized!
        assertFalse(WorkspaceMinimizePolicy.isTaskConfirmedMinimized(null))
        // Still visible task is NOT minimized
        assertFalse(WorkspaceMinimizePolicy.isTaskConfirmedMinimized(task(taskId = 10, displayId = 4, visible = true, minimized = false)))
        // Task moved to MinimizedDesk is confirmed minimized
        assertTrue(WorkspaceMinimizePolicy.isTaskConfirmedMinimized(task(taskId = 10, displayId = 4, visible = true, minimized = true)))
        // Task still alive and no longer visible/visibleRequested is confirmed minimized
        assertTrue(WorkspaceMinimizePolicy.isTaskConfirmedMinimized(task(taskId = 10, displayId = 4, visible = false, minimized = false)))

        // WMShell help detection
        assertEquals("minimizeTask", WorkspaceMinimizePolicy.detectSupportedWmShellMinimizeCommand("  minimizeTask <taskId>"))
        assertEquals(null, WorkspaceMinimizePolicy.detectSupportedWmShellMinimizeCommand("  moveTaskToDesk <taskId> <deskId>"))
    }

    @Test
    fun minimizePolicyParsesExactWmShellTokensWithoutSubstringFalsePositives() {
        val help = """
            Desktop mode commands:
              Usage: desktopmode <command>
              Note: cannot minimizeTask when locked
              unminimizeTask <taskId> - restores minimized task
              restoreTask <taskId>
              minimizeTasks <deskId> - minimize all tasks in desk
              minimizeAllTasks <displayId>
              moveTaskToDesk <taskId> <deskId>
        """.trimIndent()
        val probe = WorkspaceMinimizePolicy.parseWmShellMinimizeCommands(help)
        // Must NOT falsely report single-task "minimizeTask" from "minimizeTasks" or prose lines!
        assertEquals(null, probe.singleTaskCommand)
        assertEquals(null, WorkspaceMinimizePolicy.detectSupportedWmShellMinimizeCommand(help))
        // Must recognize batch command "minimizeTasks" with DESK_ID arg kind
        assertEquals("minimizeTasks", probe.batchCommand?.name)
        assertEquals(WorkspaceMinimizePolicy.WmShellArgKind.DESK_ID, probe.batchCommand?.argKind)
        assertTrue(probe.discoveredCommandNames.contains("moveTaskToDesk"))
        assertTrue(probe.discoveredCommandNames.contains("minimizeTasks"))
        assertTrue(probe.discoveredCommandNames.contains("minimizeAllTasks"))

        val singleHelp = """
            minimizeTask <taskId> <deskId>
            unminimizeAllTasks <deskId>
        """.trimIndent()
        val singleProbe = WorkspaceMinimizePolicy.parseWmShellMinimizeCommands(singleHelp)
        assertEquals("minimizeTask", singleProbe.singleTaskCommand?.name)
        assertEquals(WorkspaceMinimizePolicy.WmShellArgKind.TASK_AND_DESK, singleProbe.singleTaskCommand?.argKind)
        assertEquals(null, singleProbe.batchCommand)

        val displayBatchHelp = "  minimizeAllTasks <displayId>"
        val displayBatchProbe = WorkspaceMinimizePolicy.parseWmShellMinimizeCommands(displayBatchHelp)
        assertEquals("minimizeAllTasks", displayBatchProbe.batchCommand?.name)
        assertEquals(WorkspaceMinimizePolicy.WmShellArgKind.DISPLAY_ID, displayBatchProbe.batchCommand?.argKind)
    }

    @Test
    fun minimizePolicyStrictlyValidatesShellOutputAndBinderReturnValues() {
        assertTrue(WorkspaceMinimizePolicy.isShellCommandAccepted(0, ""))
        assertTrue(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Minimized task 57255"))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(1, ""))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Unknown command: minimizeTask"))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Usage: dumpsys activity service ..."))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Error: permission denial"))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "No task found for 57255"))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Cannot minimize pinned task"))
        assertFalse(WorkspaceMinimizePolicy.isShellCommandAccepted(0, "Failed to minimize"))

        assertTrue(WorkspaceMinimizePolicy.isBinderReturnAccepted(Void.TYPE, null))
        assertTrue(WorkspaceMinimizePolicy.isBinderReturnAccepted(Boolean::class.javaPrimitiveType!!, true))
        assertFalse(WorkspaceMinimizePolicy.isBinderReturnAccepted(Boolean::class.javaPrimitiveType!!, false))
        assertTrue(WorkspaceMinimizePolicy.isBinderReturnAccepted(Int::class.javaPrimitiveType!!, 0))
        assertFalse(WorkspaceMinimizePolicy.isBinderReturnAccepted(Int::class.javaPrimitiveType!!, -1))
        assertTrue(WorkspaceMinimizePolicy.isBinderReturnAccepted(Long::class.javaPrimitiveType!!, 1L))
        assertFalse(WorkspaceMinimizePolicy.isBinderReturnAccepted(Long::class.javaPrimitiveType!!, -2L))
        assertFalse(WorkspaceMinimizePolicy.isBinderReturnAccepted(String::class.java, "ok"))
    }

    @Test
    fun minimizePolicySharedLaunchGatePreventsDoubleMinimizeAndPhoneMinimize() {
        // Fresh secondary DeX display launch with installable app -> minimizes once
        assertTrue(
            WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                existingMinimizeReport = null,
                targetDisplayId = 410,
                hasInstallableApp = true,
            ),
        )
        // Already has a MinimizeAllReport -> MUST NOT minimize a second time in the same session
        assertFalse(
            WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                existingMinimizeReport = MinimizeAllReport(displayId = 410, status = "completed"),
                targetDisplayId = 410,
                hasInstallableApp = true,
            ),
        )
        // Phone display (0) or invalid display (-1) -> MUST NEVER minimize
        assertFalse(
            WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                existingMinimizeReport = null,
                targetDisplayId = 0,
                hasInstallableApp = true,
            ),
        )
        assertFalse(
            WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                existingMinimizeReport = null,
                targetDisplayId = -1,
                hasInstallableApp = true,
            ),
        )
        // No installable app in profile -> don't minimize user's open windows for nothing
        assertFalse(
            WorkspaceMinimizePolicy.shouldMinimizeBeforeLaunch(
                existingMinimizeReport = null,
                targetDisplayId = 410,
                hasInstallableApp = false,
            ),
        )
    }
}
