package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void distinguishesEdgeTilingMaximizeMoverDeferredAndActionCancel() {
        var tiled = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.100  1000  1000 I DesktopTasksController: onAppTiled taskId=54323 Transition 6219 Rect(964, 0 - 1920, 1024)");
        assertNotNull(tiled);
        assertEquals(EdgeSnapDiagnostics.EventType.EDGE_TILING_COMMITTED, tiled.type());
        assertEquals(54323, tiled.taskId());
        assertEquals(6219, tiled.transitionId());
        assertEquals("Rect(964,0-1920,1024)", tiled.bounds());

        var max = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.200  1000  1000 I DesktopTasksController: toggle_desktop_task_size(maximize=true) taskId=54323 Rect(0, 0 - 1920, 1024)");
        assertNotNull(max);
        assertEquals(EdgeSnapDiagnostics.EventType.MAXIMIZE_COMMITTED, max.type());

        var mover = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.300  1000  1000 D MultiDisplayTaskMover: onMoveEnd: displayId=125 sameDisplay=true");
        assertNotNull(mover);
        assertEquals(EdgeSnapDiagnostics.EventType.MULTI_DISPLAY_MOVER_EVENT, mover.type());
        assertEquals(125, mover.sourceDisplayId());

        var deferred = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.350  1000  1000 D MultiDisplayTaskMover: deferring move due to ongoing bounds restore transition");
        assertNotNull(deferred);
        assertEquals(EdgeSnapDiagnostics.EventType.BOUNDS_RESTORE_DEFERRED, deferred.type());

        var cancel = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.400  1000  1000 D CaptionController: ACTION_CANCEL taskId=54323");
        assertNotNull(cancel);
        assertEquals(EdgeSnapDiagnostics.EventType.ACTION_CANCEL_OBSERVED, cancel.type());
    }

    @Test public void rejectsStackTracesAndMoveHomeTaskToTopAndParsesDisplayMove() {
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.000  1000  1000 I ActivityTaskManager: moveHomeTaskToTop displayId=0"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.035  2000  2000 E System: at android.app.IActivityTaskManager$Stub$Proxy.moveRootTaskToDisplay(IActivityTaskManager.java:1234)"));

        var dm = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "11.100  1000  1000 I ChangeTransitionController: display_move(tid=54215, 126->0)");
        assertNotNull(dm);
        assertEquals(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, dm.type());
        assertEquals(54215, dm.taskId());
        assertEquals(126, dm.sourceDisplayId());
        assertEquals(0, dm.targetDisplayId());
    }

    @Test public void correlatesCandidateDespiteSevenSecondMonotonicJumpAndPreservesFirstCrossingDirection() {
        var diag = new EdgeSnapDiagnostics();
        // Pre-suspend offset 8_326_712ms
        diag.ingestLogLine("1.000  2000  2000 D DesktopTasksController: init", 68_548_000L, 76_874_712L);
        // Post-suspend jump (~7.8s): receipt lead time before DRAG_SESSION_START is only 168ms!
        diag.ingestLogLine(
                "68548.082  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54323, ctrlType=0, displayId=125 Rect(100, 100 - 900, 700)",
                68_548_082L, 76_882_575L);
        long sid = diag.beginDragSession(76_882_743L, "delayMs=0");

        var o = diag.outcomeSummary();
        assertEquals(sid, o.dragSessionId());
        assertEquals(54323, o.identifiedTaskId());
        assertEquals(125, o.sourceDisplayId());

        // Pointer crosses d125 -> d126, then returns to d125! FirstCrossingDirection must stay immutable.
        diag.observePointerDisplay(76_882_800L, 125, 1800f, 500f, 1800f, 500f, false);
        diag.observePointerDisplay(76_882_850L, 126, 20f, 500f, 1940f, 500f, true);
        diag.observePointerDisplay(76_883_100L, 125, 1850f, 500f, 1850f, 500f, true);

        var after = diag.outcomeSummary();
        assertEquals("d125->d126", after.firstCrossingDirection());
        assertEquals(125, after.lastPointerDisplay());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, after.pointerReturnedToSource());
    }

    @Test public void rendersDev8DiagnosticHeaderAndRequiredFields() {
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragSession(1000L, 1000L, 125, 126, "delayMs=0");
        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T04:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2 minApproachDp=0.5 pollMs=20",
                "state=CALIBRATED_LOG_WINDOW", 2L, "- d125", "none",
                "EXACT_TARGET_TRANSFER_UNSUPPORTED", "UNSUPPORTED_CONFIRMED",
                "avail=PERMISSION_DENIED btnLeft=UNKNOWN", "NONE",
                diag.outcomeSummary(), diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs(), ""
        );
        assertTrue(report.contains("DexAdvanced MultiMonitor 1.2.1-dev.8 — Exact Task Transfer & Native Drag Handoff Diagnostic"));
        assertTrue(report.contains("FirstCrossingDirection="));
        assertTrue(report.contains("LastPointerDisplay="));
        assertTrue(report.contains("PointerReturnedToSource="));
        assertTrue(report.contains("DEV2RegressionStatus=UNCHANGED"));
        assertTrue(report.contains("exactTargetTransferCapability=EXACT_TARGET_TRANSFER_UNSUPPORTED"));
        assertTrue(report.contains("nativeDragHandoffCapability=UNSUPPORTED_CONFIRMED"));
    }
}
