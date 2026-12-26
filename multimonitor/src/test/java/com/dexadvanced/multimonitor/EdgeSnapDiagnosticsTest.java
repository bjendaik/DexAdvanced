package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void checksActionUpAndCancelBeforeWmDragStartAndRejectsMoveHomeTaskToTop() {
        var up = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "74548.988  1000  1000 D DesktopModeTouchEventListener: ACTION_UP taskId=54409");
        assertNotNull(up);
        assertEquals(EdgeSnapDiagnostics.EventType.ACTION_UP_OBSERVED, up.type());

        var cancel = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "74559.660  1000  1000 D DesktopModeTouchEventListener: ACTION_CANCEL taskId=54409");
        assertNotNull(cancel);
        assertEquals(EdgeSnapDiagnostics.EventType.ACTION_CANCEL_OBSERVED, cancel.type());

        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.000  1000  1000 I ActivityTaskManager: moveHomeTaskToTop displayId=0"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.035  2000  2000 E System: at android.app.IActivityTaskManager$Stub$Proxy.moveRootTaskToDisplay(IActivityTaskManager.java:1234)"));
    }

    @Test public void replaysSession21BidirectionalTransferAndKeepsLongDragOpenPastTwoSeconds() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "74539.040  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54409, ctrlType=0, displayId=131 Rect(100, 100 - 900, 700)",
                74_539_040L, 74_539_100L);
        long sid = diag.beginDragSession(74_539_290L, "delayMs=0", "d131(wired 1920x1080@160), d132(wifi 1920x1080@160)");
        diag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, 74_540_050L, 74_540_050L, 131, 132, 1919f, 500f, 1919f, 500f, 54409, "edge=right");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 74_540_093L, 74_540_093L, 131, 132, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("74540.094  1000  1000 I PointerChoreographer: Window drag finished", 74_540_094L, 74_540_110L);
        diag.ingestLogLine("74540.094  1000  1000 I PointerChoreographer: Moving cursor display 131->132", 74_540_094L, 74_540_112L);

        // Calling finishPostResetObservation after 2s MUST NOT close an active native drag!
        diag.finishPostResetObservation(74_542_200L, 2_000L);
        assertTrue(diag.hasActiveSession());

        // Same crossing within 250ms from polling is deduplicated; later crossings accumulate.
        diag.observePointerDisplay(74_540_150L, 131, 1919f, 500f, 1919f, 500f, true);
        diag.observePointerDisplay(74_540_160L, 132, 5f, 500f, 1925f, 500f, true);
        diag.ingestLogLine("74543.063  1000  1000 I PointerChoreographer: Moving cursor display 132->131", 74_543_063L, 74_543_080L);
        diag.ingestLogLine("74544.145  1000  1000 I PointerChoreographer: Moving cursor display 131->132", 74_544_145L, 74_544_160L);

        // addMoveToDisplayChanges is request-only — NOT proof of reparent!
        diag.ingestLogLine("74548.944  1000  1000 I DesktopTasksController: addMoveToDisplayChanges: taskId=54409 displayId=132", 74_548_944L, 74_548_960L);
        assertFalse(diag.outcomeSummary().nativeReparentObserved());
        assertTrue(diag.outcomeSummary().nativeMoveRequested());

        diag.ingestLogLine("74548.944  1000  1000 I DesktopTasksController: addDeskActivationChanges: deskId=54473 displayId=132", 74_548_944L, 74_548_961L);
        diag.ingestLogLine("74548.956  1000  1000 I ChangeTransitionController: handleMoveTaskToDisplay display_move(tid=54409, 131->132) Transition 6796", 74_548_956L, 74_548_970L);
        diag.ingestLogLine("74548.988  1000  1000 D DesktopModeVisualIndicator: releaseVisualIndicator: NO_INDICATOR", 74_548_988L, 74_549_000L);
        diag.ingestLogLine("74549.168  1000  1000 I ChangeTransitionController: Transition 6796 finished", 74_549_168L, 74_549_180L);

        var o = diag.outcomeSummary();
        assertEquals(sid, o.dragSessionId());
        assertEquals(54409, o.identifiedTaskId());
        assertEquals(3, o.totalPointerCrossings());
        assertEquals("d131->d132,d132->d131,d131->d132", o.crossingHistory());
        assertTrue(o.nativeReparentObserved());
        assertEquals(6796, o.nativeTransferTransitionId());
        assertTrue(o.nativeTransitionFinished());
        assertEquals("NATIVE_TRANSFER_CONFIRMED", o.finalVerdict());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, o.nativeDragSurvivedFirstReset());
    }

    @Test public void replaysSession23LeftwardAnomalyPreservingRawCoordsAndAggregatesBoundsDeferred() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "74558.500  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54409, ctrlType=0, displayId=132 shouldRestoreBoundsOnMove=true",
                74_558_500L, 74_558_520L);
        diag.beginDragSession(74_558_700L, "delayMs=0", "d131(wired), d132(wifi)");
        diag.ingestLogLine("74558.800  1000  1000 D MultiDisplayTaskMover: deferring move due to ongoing bounds restore transition", 74_558_800L, 74_558_820L);
        diag.ingestLogLine("74558.820  1000  1000 D MultiDisplayTaskMover: deferring move due to ongoing bounds restore transition", 74_558_820L, 74_558_840L);
        diag.ingestLogLine("74558.840  1000  1000 D MultiDisplayTaskMover: deferring move due to ongoing bounds restore transition", 74_558_840L, 74_558_860L);
        diag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, 74_559_600L, 74_559_600L, 132, 131, 1f, 500f, 1f, 500f, 54409, "edge=left");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 74_559_631L, 74_559_631L, 132, 131, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("74559.633  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54409, displayId=132, x=1927.0, y=1094.486328", 74_559_633L, 74_559_633L);
        diag.ingestLogLine("74559.633  1000  1000 D MultiDisplayTaskMover: Falling back to single-display move sameDisplay=true Rect(1536, 1080 - 2356, 1898)", 74_559_633L, 74_559_633L);
        diag.ingestLogLine("74559.633  1000  1000 D DesktopModeVisualIndicator: releaseVisualIndicator: TO_SPLIT_RIGHT_INDICATOR", 74_559_633L, 74_559_633L);
        diag.ingestLogLine("74559.637  1000  1000 I PointerChoreographer: Moving cursor display 132->131", 74_559_637L, 74_559_637L);
        diag.ingestLogLine("74559.640  1000  1000 I DesktopTasksController: onAppTiled taskId=54409", 74_559_640L, 74_559_640L);
        diag.ingestLogLine("74559.660  1000  1000 D DesktopModeTouchEventListener: ACTION_CANCEL taskId=54409", 74_559_660L, 74_559_660L);

        var o = diag.outcomeSummary();
        assertEquals(3, o.boundsRestoreDeferredCount());
        assertEquals("x=1927.0, y=1094.486328", o.rawNativeDragEndCoordinates());
        assertEquals("RAW_WMSHELL_LOG", o.nativeDragEndCoordinateSpace());
        assertEquals(132, o.nativeDragEndDisplayId());
        assertTrue(o.sameDisplayFallbackObserved());
        assertEquals("TO_SPLIT_RIGHT_INDICATOR", o.finalSnapIndicator());
        assertEquals("SOURCE_EDGE_SNAP_COMMITTED", o.finalVerdict());
        assertEquals("HYP_D_SNAP_DECISION_RACE_OR_HYP_C_COORD_MISMATCH", o.failureClassification());
        assertEquals(EdgeSnapDiagnostics.TriState.FALSE, o.nativeDragSurvivedFirstReset());

        var assistMeta = new EdgeSnapDiagnostics.Dev12AssistanceMeta(true, true, "NONE");
        String report = EdgeSnapDiagnostics.renderReport(
                "samsung SM-S928B", "17 (API 37)", "180000", 2000,
                "state=CALIBRATED_LOG_WINDOW epoch=1 offsetMs=0 uncertaintyMs=10", 1L, "d131->desk#1",
                "SUPPORTED_VERIFIED", "SUPPORTED_VERIFIED", "UNRESOLVED", "SUPPORTED_VERIFIED",
                "d132(wifi)->d131(wired)x1", "none",
                "SIGMACHIP USB Keyboard Mouse", "avail=DEVICE_FOUND_EVENTS_DENIED btnLeft=UNKNOWN",
                "OBSERVE_ONLY", "NONE",
                new EdgeSnapDiagnostics.Dev10Meta(
                        true, ResetRoutePolicy.RESET_TRIGGER_MODE, ResetRoutePolicy.RESET_TRIGGER_MODE,
                        ResetRoutePolicy.RESET_TARGET, ResetRoutePolicy.RESET_TARGET,
                        0, "local:4619827677550801152",
                        "OFF", "FALSE", "ON", false, true, "", 19, 7,
                        "dev/multimonitor-1.2.1", true, true,
                        "ON", "ON", false, -1L, "NONE", "NONE", "none", assistMeta),
                o, diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs());
        assertTrue(report.contains("=== DEV12 NATIVE DRAG DIAGNOSTIC REPORT ==="));
        assertTrue(report.contains("ModuleVersion=1.2.1-dev.14"));
        assertTrue(report.contains("PhonePointerEnabled=OFF"));
        assertTrue(report.contains("PhoneInPointerTopology=FALSE"));
        assertTrue(report.contains("WindowDragAssistanceRequested=TRUE"));
        assertTrue(report.contains("WindowDragAssistanceEffective=TRUE"));
        assertTrue(report.contains("WindowDragAssistanceBlockedReason=NONE"));
        assertTrue(report.contains("ResetTriggerMode=edge_triggered"));
        assertTrue(report.contains("ResetTarget=display0_legacy_phone"));
        assertTrue(report.contains("ResetDeviceDisplayId=0"));
        assertTrue(report.contains("ResetRouteVerified=TRUE"));
        assertTrue(report.contains("VirtualMouseDeviceId=19"));
        assertTrue(report.contains("PhysicalMouseDeviceId=7"));
        assertTrue(report.contains("ResetCountPerGesture=1"));
        assertTrue(report.contains("NativeDragSurvivedFirstCrossing=FALSE"));
        assertTrue(report.contains("SourceSnapCommitted=TRUE"));
        assertTrue(report.contains("RawNativeDragEndCoordinates=x=1927.0, y=1094.486328"));
        assertTrue(report.contains("PhysicalButtonContinuityVerified=UNKNOWN"));

        // Verify blocked state when Phone Pointer is ON is reported cleanly.
        var blockedMeta = new EdgeSnapDiagnostics.Dev12AssistanceMeta(false, false, "PHONE_POINTER_ENABLED");
        String blockedReport = EdgeSnapDiagnostics.renderReport(
                "samsung SM-S928B", "17 (API 37)", "180000", 2000,
                "state=CALIBRATED_LOG_WINDOW epoch=1 offsetMs=0 uncertaintyMs=10", 1L, "d131->desk#1",
                "SUPPORTED_VERIFIED", "SUPPORTED_VERIFIED", "UNRESOLVED", "SUPPORTED_VERIFIED",
                "none", "none",
                "SIGMACHIP USB Keyboard Mouse", "avail=DEVICE_FOUND_EVENTS_DENIED btnLeft=UNKNOWN",
                "OBSERVE_ONLY", "NONE",
                new EdgeSnapDiagnostics.Dev10Meta(
                        false, ResetRoutePolicy.RESET_TRIGGER_MODE, ResetRoutePolicy.RESET_TRIGGER_MODE,
                        ResetRoutePolicy.RESET_TARGET, ResetRoutePolicy.RESET_TARGET,
                        -1, "UNKNOWN",
                        "ON", "TRUE", "ON", false, false, "phone_pointer_enabled", -1, 7,
                        "dev/multimonitor-1.2.1", false, false,
                        "ON", "ON", false, -1L, "NONE", "NONE", "none", blockedMeta),
                o, diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs());
        assertTrue(blockedReport.contains("WindowDragAssistanceRequested=FALSE"));
        assertTrue(blockedReport.contains("WindowDragAssistanceEffective=FALSE"));
        assertTrue(blockedReport.contains("WindowDragAssistanceBlockedReason=PHONE_POINTER_ENABLED"));
        assertTrue(blockedReport.contains("ResetDeviceDisplayId=NONE"));
        assertTrue(blockedReport.contains("ResetRouteVerified=FALSE"));
    }

    @Test public void ignoresPostDragEndCrossingsAndDoesNotDuplicateSessionHistory() {
        var diag = new EdgeSnapDiagnostics();
        long sid = diag.beginDragSession(1000L, "legacy_immediate delayMs=0", "d131, d132");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1005L, 1005L, 131, 132, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("1.010  1000  1000 I PointerChoreographer: Window drag finished", 1010L, 1010L);
        diag.ingestLogLine("1.050  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54409, displayId=131, x=4656, y=1107", 1050L, 1050L);
        // Crossings AFTER WM_DRAG_END MUST NOT count as continuous dragging!
        diag.ingestLogLine("1.500  1000  1000 I PointerChoreographer: Moving cursor display 131->132", 1500L, 1500L);
        diag.ingestLogLine("2.000  1000  1000 I PointerChoreographer: Moving cursor display 132->131", 2000L, 2000L);
        assertEquals(0, diag.outcomeSummary().totalPointerCrossings());
        assertEquals(2, diag.outcomeSummary().postDragEndCrossingsIgnored());
        assertEquals(EdgeSnapDiagnostics.TriState.FALSE, diag.outcomeSummary().nativeDragSurvivedFirstReset());

        // Calling finishPostResetObservation twice + starting a new session must archive s#1 EXACTLY once!
        diag.finishPostResetObservation(3000L, 2000L);
        diag.finishPostResetObservation(4000L, 2000L);
        diag.beginDragSession(5000L, "delayMs=0", "d131, d132");
        assertEquals(1, diag.snapshotSessionHistory().size());
        assertEquals(sid, diag.snapshotSessionHistory().get(0).dragSessionId());
    }

    @Test public void immediateResetTransferConfirmsWithoutEdgeApproachAndDefersMidDragChanges() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "1.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54409, ctrlType=0, displayId=131 Rect(100, 100 - 900, 700)",
                1_000L, 1_000L);
        diag.beginDragSession(1_010L, "legacy_immediate delayMs=0", "d131(wired), d132(wifi)");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1_012L, 1_012L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("1.015  1000  1000 I PointerChoreographer: Window drag finished", 1_015L, 1_015L);

        // Even past 2s post-reset window, actual native WM drag is still active -> defer config changes & suppress duplicate reset!
        diag.finishPostResetObservation(4_000L, 2_000L);
        assertTrue(diag.hasActiveNativeDrag(4_000L));
        assertTrue(diag.shouldSuppressDuplicateImmediateReset(4_000L));

        diag.ingestLogLine("4.100  1000  1000 I PointerChoreographer: Moving cursor display 131->132", 4_100L, 4_100L);
        diag.ingestLogLine("4.500  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54409, displayId=132, x=400, y=300", 4_500L, 4_500L);
        // Once WM_DRAG_END arrives, active native drag ends so deferred config switches & next gesture can proceed!
        assertFalse(diag.hasActiveNativeDrag(4_501L));
        assertFalse(diag.shouldSuppressDuplicateImmediateReset(4_501L));

        diag.ingestLogLine("4.510  1000  1000 I ChangeTransitionController: handleMoveTaskToDisplay display_move(tid=54409, 131->132) Transition 9001", 4_510L, 4_510L);
        diag.ingestLogLine("4.600  1000  1000 I ChangeTransitionController: Transition 9001 finished", 4_600L, 4_600L);

        var o = diag.outcomeSummary();
        assertEquals(1, o.resetCountPerGesture());
        assertEquals(2L, o.dragStartToResetMs());
        assertEquals("NATIVE_TRANSFER_CONFIRMED", o.finalVerdict());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, o.nativeDragSurvivedFirstReset());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, o.nativeDragSurvivedFirstCrossing());

        // Subsequent valid gesture MUST NOT be suppressed!
        diag.ingestLogLine(
                "6.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54409, ctrlType=0, displayId=132 Rect(100, 100 - 900, 700)",
                6_000L, 6_000L);
        assertFalse(diag.shouldSuppressDuplicateImmediateReset(6_005L));
        long sid2 = diag.beginDragSession(6_010L, "legacy_immediate delayMs=0", "d131(wired), d132(wifi)");
        assertTrue(sid2 > o.dragSessionId());
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 6_012L, 6_012L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        assertEquals(1, diag.outcomeSummary().resetCountPerGesture());
    }

    @Test public void pointerCrossingAloneAndSameDisplayDragAreClassifiedHonestly() {
        // 1. Single pointer crossing alone (no transfer, no drag-end continuity) -> NOT successful native drag!
        var diag1 = new EdgeSnapDiagnostics();
        diag1.beginDragSession(1_000L, "legacy_immediate delayMs=0", "d131, d132");
        diag1.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1_005L, 1_005L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag1.ingestLogLine("1.100  1000  1000 I PointerChoreographer: Moving cursor display 131->132", 1_100L, 1_100L);
        var o1 = diag1.outcomeSummary();
        assertEquals("UNVERIFIABLE", o1.finalVerdict());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o1.nativeDragSurvivedFirstCrossing());

        // 2. Zero-crossing same-display drag -> survived reset, crossing is NOT_APPLICABLE, verdict NATIVE_SAME_DISPLAY_DROP!
        var diag2 = new EdgeSnapDiagnostics();
        diag2.beginDragSession(1_000L, "legacy_immediate delayMs=0", "d131, d132");
        diag2.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1_005L, 1_005L, 131, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag2.ingestLogLine("4.000  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54409, displayId=131, x=500, y=300", 4_000L, 4_000L);
        var o2 = diag2.outcomeSummary();
        assertEquals(0, o2.totalPointerCrossings());
        assertEquals("NATIVE_SAME_DISPLAY_DROP", o2.finalVerdict());
        assertEquals("NONE", o2.failureClassification());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, o2.nativeDragSurvivedFirstReset());
        assertEquals(EdgeSnapDiagnostics.TriState.NOT_APPLICABLE, o2.nativeDragSurvivedFirstCrossing());
    }

    @Test public void replaysBugASession20FreezingTerminalEventAgainstLaterCaptionInteraction() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "90544.600  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140",
                90_544_600L, 90_544_600L);
        long s20 = diag.beginDragSession(90_544_670L, "legacy_immediate delayMs=0", "d140, d141");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 90_544_678L, 90_544_678L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine(
                "90551.795  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=800.0, y=200.0",
                90_551_795L, 90_551_805L);
        // Later title-bar tap/drag MUST NOT overwrite s#20's frozen 7117ms terminal timestamp!
        diag.ingestLogLine(
                "90552.827  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140",
                90_552_827L, 90_552_835L);
        diag.ingestLogLine(
                "90552.977  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=900.0, y=220.0",
                90_552_977L, 90_552_989L);

        var archived = diag.snapshotSessionHistory();
        assertEquals(1, archived.size());
        assertEquals(s20, archived.get(0).dragSessionId());
        assertEquals(7_117L, archived.get(0).resetToNativeDragEndMs());
        assertEquals("x=800.0, y=200.0", archived.get(0).rawNativeDragEndCoordinates());
    }

    @Test public void replaysBugBSession40RejectingUnrelatedResizeCtrlType10AndOtherTask() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "91510.300  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140",
                91_510_300L, 91_510_300L);
        diag.beginDragSession(91_510_360L, "legacy_immediate delayMs=0", "d140, d141");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_510_366L, 91_510_366L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine(
                "91513.792  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=410.5, y=300.25",
                91_513_792L, 91_513_800L);
        // Unrelated task 54428 resize (ctrlType=10) MUST NOT overwrite s#40 duration (3426ms vs buggy 8939ms)!
        diag.ingestLogLine(
                "91515.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54428, ctrlType=10, displayId=141",
                91_515_000L, 91_515_010L);
        diag.ingestLogLine(
                "91519.295  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54428, displayId=141, x=1200.0, y=900.0",
                91_519_295L, 91_519_305L);

        var o = diag.outcomeSummary();
        assertEquals(54562, o.identifiedTaskId());
        assertEquals(3_426L, o.resetToNativeDragEndMs());
        assertEquals(140, o.displayAtNativeDragEnd());
    }

    @Test public void replaysBugCSession39RejectingPhoneTouchscreenAndLateUnrelatedLogs() {
        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine(
                "91220.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140",
                91_220_000L, 91_220_010L);
        long s39 = diag.beginDragSession(91_220_050L, "legacy_immediate delayMs=0", "d140, d141");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_220_055L, 91_220_055L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine(
                "91222.617  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=500.0, y=400.0",
                91_222_617L, 91_222_625L);
        // Phone touchscreen finger ACTION_UP right after end MUST NOT be treated as physical mouse release!
        diag.ingestLogLine(
                "91222.900  1000  1000 D DesktopModeTouchEventListener: ACTION_UP TOOL_TYPE_FINGER displayId=0",
                91_222_900L, 91_222_910L);
        // 98 seconds later: Launcher, QuickSettings, Recents, WAKE, OPEN transitions MUST NOT attach to s#39!
        diag.ingestLogLine("91320.617  1000  1000 I WindowOrganizer: startNewTransition TRANSIT_WAKE Launcher", 91_320_617L, 91_320_625L);
        diag.ingestLogLine("91321.000  1000  1000 D QuickSettings: ACTION_UP displayId=0", 91_321_000L, 91_321_010L);
        diag.ingestLogLine("91322.000  1000  1000 I WindowOrganizer: startNewTransition TRANSIT_OPEN Recents", 91_322_000L, 91_322_010L);

        var o = diag.outcomeSummary();
        assertFalse(o.actionUpObserved());
        for (var log : diag.snapshotLogs()) {
            if (log.text().contains("Launcher") || log.text().contains("QuickSettings") || log.text().contains("Recents")) {
                assertNotEquals("Late unrelated shell event leaked into s#39", s39, log.dragSessionId());
            }
        }
    }

    @Test public void preservesConfirmedNativeTransferDespiteLaterAppOpenAndReplaysS37S38S35S45() {
        var diag = new EdgeSnapDiagnostics();
        var display0Cfg = new EdgeSnapDiagnostics.SessionConfigSnapshot(
                true, true, "immediate_on_drag_start", "immediate_on_drag_start",
                "display0_legacy_phone", "display0_legacy_phone",
                0, "local:phone0", true, "", 19, 7, "OFF", "FALSE", "OFF",
                3L, 140, "hdmi:wired", 1L, "1.2.1-dev.11", "dev/multimonitor-1.2.1", true, true, 0);

        // s#37: Wired d140 -> Wireless d141 (3 crossings, tr=7423, desk=54557) + later app OPEN moving task back to d140!
        diag.ingestLogLine("91400.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140", 91_400_000L, 91_400_005L);
        diag.beginDragSession(91_400_020L, "legacy_immediate delayMs=0", "d140, d141", display0Cfg);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_400_022L, 91_400_022L, -1, -1, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("91401.000  1000  1000 I PointerChoreographer: Moving cursor display 140->141", 91_401_000L, 91_401_010L);
        diag.ingestLogLine("91402.000  1000  1000 I PointerChoreographer: Moving cursor display 141->140", 91_402_000L, 91_402_010L);
        diag.ingestLogLine("91403.000  1000  1000 I PointerChoreographer: Moving cursor display 140->141", 91_403_000L, 91_403_010L);
        diag.ingestLogLine("91404.000  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=141, x=300.5, y=200.25", 91_404_000L, 91_404_010L);
        diag.ingestLogLine("91404.010  1000  1000 I DesktopTasksController: addMoveToDisplayChanges: taskId=54562 displayId=141", 91_404_010L, 91_404_020L);
        diag.ingestLogLine("91404.015  1000  1000 I DesktopTasksController: addDeskActivationChanges: deskId=54557 displayId=141", 91_404_015L, 91_404_025L);
        diag.ingestLogLine("91404.020  1000  1000 I ChangeTransitionController: handleMoveTaskToDisplay display_move(tid=54562, 140->141) Transition 7423", 91_404_020L, 91_404_030L);
        diag.ingestLogLine("91404.120  1000  1000 I ChangeTransitionController: Transition 7423 finished", 91_404_120L, 91_404_130L);
        // Later app OPEN moves same task back to d140 -> MUST NOT overwrite DisplayAfterTransferCommit=141 or verdict!
        diag.ingestLogLine("91405.500  1000  1000 I ChangeTransitionController: TRANSIT_OPEN display_move(tid=54562, 141->140) Transition 7429", 91_405_500L, 91_405_510L);
        var s37 = diag.outcomeSummary();
        assertEquals(3, s37.totalPointerCrossings());
        assertEquals(141, s37.displayAtNativeDragEnd());
        assertEquals(141, s37.displayAfterTransferCommit());
        assertEquals(140, s37.laterTaskDisplay());
        assertEquals(7423, s37.nativeTransferTransitionId());
        assertEquals(54557, s37.actualTaskDeskId());
        assertEquals("NATIVE_TRANSFER_CONFIRMED", s37.finalVerdict());

        // s#38: Reverse Wireless d141 -> Wired d140 (1 crossing, tr=7424, desk=54551)
        diag.ingestLogLine("91410.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=141", 91_410_000L, 91_410_005L);
        diag.beginDragSession(91_410_020L, "legacy_immediate delayMs=0", "d140, d141", display0Cfg);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_410_022L, 91_410_022L, -1, -1, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.ingestLogLine("91411.000  1000  1000 I PointerChoreographer: Moving cursor display 141->140", 91_411_000L, 91_411_010L);
        diag.ingestLogLine("91412.000  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=0.154, y=1094,25", 91_412_000L, 91_412_010L);
        diag.ingestLogLine("91412.015  1000  1000 I DesktopTasksController: addDeskActivationChanges: deskId=54551 displayId=140", 91_412_015L, 91_412_025L);
        diag.ingestLogLine("91412.020  1000  1000 I ChangeTransitionController: handleMoveTaskToDisplay display_move(tid=54562, 141->140) Transition 7424", 91_412_020L, 91_412_030L);
        diag.ingestLogLine("91412.120  1000  1000 I ChangeTransitionController: Transition 7424 finished", 91_412_120L, 91_412_130L);
        var s38 = diag.outcomeSummary();
        assertEquals(1, s38.totalPointerCrossings());
        assertEquals("x=0.154, y=1094,25", s38.rawNativeDragEndCoordinates());
        assertEquals(140, s38.displayAfterTransferCommit());
        assertEquals(54551, s38.actualTaskDeskId());
        assertEquals("NATIVE_TRANSFER_CONFIRMED", s38.finalVerdict());

        // s#35: 10-crossing return-to-source gesture (DEV2 baseline config snapshot for grouped comparison!)
        var dev2Cfg = new EdgeSnapDiagnostics.SessionConfigSnapshot(
                true, false, "edge_triggered", "edge_triggered", "external", "external",
                140, "hdmi:wired", true, "", 19, 7, "OFF", "FALSE", "OFF",
                3L, 140, "hdmi:wired", 1L, "1.2.1-dev.11", "dev/multimonitor-1.2.1", true, true, 0);
        diag.ingestLogLine("91500.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54562, ctrlType=0, displayId=140", 91_500_000L, 91_500_005L);
        diag.beginDragSession(91_500_020L, "delayMs=0", "d140, d141", dev2Cfg);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_500_025L, 91_500_025L, 140, 141, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        for (int i = 0; i < 10; i++) {
            int from = (i % 2 == 0) ? 140 : 141;
            int to = (i % 2 == 0) ? 141 : 140;
            long t = 91_501_000L + (i * 400L);
            diag.ingestLogLine((t / 1000.0) + "  1000  1000 I PointerChoreographer: Moving cursor display " + from + "->" + to, t, t + 10L);
        }
        diag.ingestLogLine("91506.000  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54562, displayId=140, x=600.0, y=300.0", 91_506_000L, 91_506_015L);
        diag.ingestLogLine("91506.005  1000  1000 D DesktopModeTouchEventListener: ACTION_UP taskId=54562 displayId=140", 91_506_005L, 91_506_015L);
        var s35 = diag.outcomeSummary();
        assertEquals(10, s35.totalPointerCrossings());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, s35.pointerReturnedToSource());
        assertEquals("NATIVE_CONTINUITY_OBSERVED", s35.finalVerdict());
        assertTrue(s35.actionUpObserved());

        // s#45: Occurrence-based timestamps (receipt lag +20ms / +19ms MUST NOT inflate durations!)
        // Reset norm = 91673613; first crossing norm = 91675913 (recv = 91675933) -> 2300ms!
        // WM_DRAG_END norm = 91677768 (recv = 91677787) -> 4155ms!
        var diag45 = new EdgeSnapDiagnostics();
        diag45.ingestLogLine("91673.500  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54428, ctrlType=0, displayId=140", 91_673_500L, 91_673_500L);
        diag45.beginDragSession(91_673_600L, "legacy_immediate delayMs=0", "d140, d141", display0Cfg);
        diag45.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 91_673_613L, 91_673_613L, -1, -1, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag45.ingestLogLine("91675.913  1000  1000 I PointerChoreographer: Moving cursor display 140->141", 91_675_913L, 91_675_933L);
        diag45.ingestLogLine("91677.768  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54428, displayId=140, x=200.0, y=200.0", 91_677_768L, 91_677_787L);
        var s45 = diag45.outcomeSummary();
        assertEquals(2_300L, s45.resetToFirstCrossingMs());
        assertEquals(4_155L, s45.resetToNativeDragEndMs());
        assertEquals(113L, s45.wmDragStartToResetMs());
        assertEquals(13L, s45.pointerChoreographerStartToResetMs());
        assertEquals(0, s45.configuredResetDelayMs());

        // Epoch discontinuity safety: subtracting across epoch 1 and epoch 2 MUST return -1L (UNKNOWN)!
        assertEquals(-1L, EdgeSnapDiagnostics.safeOccurrenceDeltaMs(1000L, 1000L, 1L, 2000L, 2000L, 2L));
        assertEquals(1000L, EdgeSnapDiagnostics.safeOccurrenceDeltaMs(1000L, 1000L, 1L, 2000L, 2000L, 1L));

        // Add an UNKNOWN-config session and verify immutable snapshots + grouped stats exclude UNKNOWN from per-config rates!
        diag.beginDragSession(91_600_000L, "unknown_cfg_test", "d140, d141");
        var hist = diag.snapshotSessionHistory();
        assertEquals("immediate_on_drag_start+display0_legacy_phone", hist.get(0).configSnapshot().configGroupKey());
        assertEquals("dev2_baseline(edge_triggered+external)", hist.get(2).configSnapshot().configGroupKey());
        String report = EdgeSnapDiagnostics.renderReport(
                "samsung SM-S928B", "17 (API 37)", "180000", 2000,
                "state=CALIBRATED_DIRECT epoch=1 offsetMs=0 uncertaintyMs=5", 3L, "d140=[#54551(vis)]; d141=[#54557(vis)]",
                "SUPPORTED_VERIFIED", "SUPPORTED_VERIFIED", "UNRESOLVED", "SUPPORTED_VERIFIED",
                "d140(wired)->d141(wifi)x4", "none", "USB Mouse", "avail=DEVICE_FOUND_EVENTS_DENIED",
                "OBSERVE_ONLY", "NONE", EdgeSnapDiagnostics.Dev10Meta.DEV2_DEFAULT,
                diag.outcomeSummary(), hist, diag.snapshotEvents(), diag.snapshotLogs());
        assertTrue(report.contains("=== CONFIGURATION-GROUPED SESSION STATS ==="));
        assertTrue(report.contains("- immediate_on_drag_start+display0_legacy_phone: total=2 transfers=2"));
        assertTrue(report.contains("- dev2_baseline(edge_triggered+external): total=1 transfers=0 continuity=1"));
        assertTrue(report.contains("- UNKNOWN_CONFIG: total=1 (excluded from configuration-specific rates)"));
        assertTrue(report.contains("NativeTransferConfirmedCount=2"));
    }
}
