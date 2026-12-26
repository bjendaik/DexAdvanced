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

        String report = EdgeSnapDiagnostics.renderReport(
                "samsung SM-S928B", "17 (API 37)", "180000", 2000,
                "state=CALIBRATED_LOG_WINDOW epoch=1 offsetMs=0 uncertaintyMs=10", 1L, "d131->desk#1",
                "SUPPORTED_VERIFIED", "SUPPORTED_VERIFIED", "UNRESOLVED", "SUPPORTED_VERIFIED",
                "d132(wifi)->d131(wired)x1", "none",
                "SIGMACHIP USB Keyboard Mouse", "avail=DEVICE_FOUND_EVENTS_DENIED btnLeft=UNKNOWN",
                "OBSERVE_ONLY", "NONE",
                new EdgeSnapDiagnostics.Dev10Meta(
                        true, "immediate_on_drag_start", "immediate_on_drag_start",
                        "display0_legacy_phone", "display0_legacy_phone",
                        0, "local:1234", "OFF", "FALSE", "OFF", false, true, "", 19, 7),
                o, diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs());
        assertTrue(report.contains("=== DEV10 NATIVE DRAG CONTINUITY REPORT ==="));
        assertTrue(report.contains("LegacyExperimentEnabled=TRUE"));
        assertTrue(report.contains("RequestedResetTriggerMode=immediate_on_drag_start"));
        assertTrue(report.contains("EffectiveResetTarget=display0_legacy_phone"));
        assertTrue(report.contains("ResetDeviceDisplayId=0"));
        assertTrue(report.contains("ResetRouteVerified=TRUE"));
        assertTrue(report.contains("VirtualMouseDeviceId=19"));
        assertTrue(report.contains("PhysicalMouseDeviceId=7"));
        assertTrue(report.contains("ResetCountPerGesture=1"));
        assertTrue(report.contains("NativeDragSurvivedFirstCrossing=FALSE"));
        assertTrue(report.contains("SourceSnapCommitted=TRUE"));
        assertTrue(report.contains("RawNativeDragEndCoordinates=x=1927.0, y=1094.486328"));
        assertTrue(report.contains("PhysicalButtonContinuityVerified=UNKNOWN"));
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
}
