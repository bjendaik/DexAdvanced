package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void rejectsMoveHomeTaskToTopAndStackTraceLines() {
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.000  1000  1000 I ActivityTaskManager: moveHomeTaskToTop displayId=0"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.010  1000  1000 I ActivityTaskManager: moveTaskToFront taskId=42"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.020  1000  1000 I ActivityTaskManager: moveTaskToBack taskId=42"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.030  1000  1000 I ActivityTaskManager: moveToTop task #42"));
        // DEV7: stack traces containing moveRootTaskToDisplay must NEVER be TASK_DISPLAY_CHANGED!
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.035  2000  2000 E System: at android.app.IActivityTaskManager$Stub$Proxy.moveRootTaskToDisplay(IActivityTaskManager.java:1234)"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.036  2000  2000 E System: Caused by: java.lang.SecurityException: moveRootTaskToDisplay denied"));
    }

    @Test public void parsesDisplayMovePairAndAddMoveToDisplayChanges() {
        var dm = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "11.100  1000  1000 I ChangeTransitionController: display_move(tid=54215, 113->114)");
        assertNotNull(dm);
        assertEquals(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, dm.type());
        assertEquals(54215, dm.taskId());
        assertEquals(113, dm.sourceDisplayId());
        assertEquals(114, dm.targetDisplayId());

        var add = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "11.120  1000  1000 I DesktopTasksController: addMoveToDisplayChanges: taskId=54215 displayId=114");
        assertNotNull(add);
        assertEquals(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, add.type());
        assertEquals(54215, add.taskId());
    }

    @Test public void parsesResizeTaskPositionerAndSeparatesSnapIndicatorEvents() {
        var start = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.000  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54323, ctrlType=0, displayId=113 bounds=Rect(100, 100 - 900, 700)");
        assertNotNull(start);
        assertEquals(EdgeSnapDiagnostics.EventType.WM_DRAG_START, start.type());
        assertEquals(54323, start.taskId());
        assertEquals(0, start.ctrlType());
        assertEquals(113, start.sourceDisplayId());
        assertEquals("Rect(100,100-900,700)", start.bounds());

        var end = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "13.270  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd: taskId=54323, displayId=113");
        assertNotNull(end);
        assertEquals(EdgeSnapDiagnostics.EventType.WM_DRAG_END, end.type());
        assertEquals(54323, end.taskId());

        // DEV7: setVisualIndicator must NOT be classified as SNAP_INDICATOR_RELEASED!
        var setInd = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.300  1000  1000 D DesktopModeVisualIndicator: setVisualIndicator type=TO_SPLIT_RIGHT_INDICATOR");
        assertNotNull(setInd);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_ACTIVATED, setInd.type());

        var released = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.400  1000  1000 D DesktopModeVisualIndicator: releaseVisualIndicator taskId=54323");
        assertNotNull(released);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_RELEASED, released.type());

        var handler = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.450  1000  1000 D DesktopTasksController.handleSnapResizingTaskOnDrag taskId=54323 Rect(964, 0 - 1920, 1024)");
        assertNotNull(handler);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_HANDLER_EXECUTED, handler.type());
        assertEquals(54323, handler.taskId());
        assertEquals("Rect(964,0-1920,1024)", handler.bounds());

        var created = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.250  1000  1000 D DesktopModeVisualIndicator: createVisualIndicator taskId=54323");
        assertNotNull(created);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_CREATED, created.type());

        var committed = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.500  1000  1000 D DesktopTasksController: commitSnap TO_SPLIT_RIGHT taskId=54323");
        assertNotNull(committed);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_COMMITTED, committed.type());
    }

    @Test public void bindsEarlyPendingCandidateAndIsolatesSessionsAndManualTransfers() {
        var diag = new EdgeSnapDiagnostics();
        // Low-lag sample sets clock offset = 5000ms.
        diag.ingestLogLine("1.000  2000  2000 D DesktopTasksController: init", 1000L, 6000L);
        // ResizeTaskPositioner fires 300ms BEFORE notifyWindowDragStarted!
        diag.ingestLogLine(
                "1.700  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=54323, ctrlType=0, displayId=113 Rect(10, 20 - 810, 620)",
                1700L, 6705L);
        long s1 = diag.beginDragSession(7000L, "delayMs=0");

        var o1 = diag.outcomeSummary();
        assertEquals(s1, o1.dragSessionId());
        assertEquals(54323, o1.identifiedTaskId());
        assertEquals("ResizeTaskPositioner", o1.taskIdentificationSource());
        assertEquals(113, o1.sourceDisplayId());
        assertEquals("Rect(10,20-810,620)", o1.originalTaskBounds());

        // Manual transfer MUST be isolated under session 0L (s#manual), NEVER touching s1!
        diag.recordManualOrTransferEvent(true, EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED,
                7100L, 113, 114, 54323, "verified_by_dumpsys method=wmshell_move_to_next");
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, diag.outcomeSummary().taskDisplayChanged());

        // Session 1 ends; a NEW WM_DRAG_START for a different task must NOT attach to s1!
        diag.record(EdgeSnapDiagnostics.EventType.POINTER_CHOREOGRAPHER_DRAG_END, 7200L, 7200L, 113, 114,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "DRAG_END");
        diag.finishPostResetObservation(9200L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);
        diag.ingestLogLine(
                "4.500  1000  1000 D ResizeTaskPositioner: onDragPositioningStart: taskId=99999, ctrlType=0, displayId=114",
                4500L, 9502L);
        long s2 = diag.beginDragSession(9750L, "delayMs=0");
        assertTrue(s2 > s1);
        assertEquals(99999, diag.outcomeSummary().identifiedTaskId());
        assertEquals(114, diag.outcomeSummary().sourceDisplayId());
    }

    @Test public void normalizesMonotonicLogcatClockOntoElapsedRealtime() {
        var norm = new EdgeSnapDiagnostics.ClockNormalizer();
        long n1 = norm.normalize(1000L, 6015L);
        long n2 = norm.normalize(1020L, 6022L);
        long n3 = norm.normalize(1050L, 6080L);
        assertEquals(6015L, n1);
        assertEquals(6022L, n2);
        assertEquals(5002L, norm.offsetMs());
        assertEquals(6052L, n3);

        var diag = new EdgeSnapDiagnostics();
        diag.ingestLogLine("1.000  2000  2000 D DesktopTasksController: init", 1000L, 6000L);
        diag.beginDragSession(6000L, "delayMs=0");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 6042L, 6042L, 113, 114,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok");
        diag.ingestLogLine("1.050  2000  2000 I PointerChoreographer: Window drag finished", 1050L, 6070L);
        assertEquals(8L, diag.outcomeSummary().resetToDragEndMs());
    }

    @Test public void rendersAll21Dev7Fields() {
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragSession(1000L, 1000L, 113, 114, "delayMs=0");
        diag.identifyDraggedTask(1005L, 54323, 113, "test");
        diag.recordManualTransferSummary("taskId=54215 d113->d114 actual=d114 method=wmshell_move_to_next verdict=MOVED_TO_TARGET latencyMs=240");
        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T03:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2 minApproachDp=0.5 pollMs=20",
                "phoneInTopology=true\n",
                "ACTIVE", 100, 12,
                diag.clockOffsetMs(), diag.clockSamples(),
                diag.latestManualTransferSummary(),
                "d113->d114 (wmshell_move_to_next)",
                diag.outcomeSummary(), diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs(),
                "-- WMSHELL --\n"
        );
        String[] requiredFields = {
                "DragSessionId=", "IdentifiedTaskId=", "TaskIdentificationSource=",
                "SourceDisplayId=", "IntendedTargetDisplayId=", "ActualTaskDisplayId=",
                "OriginalTaskBounds=", "SnappedTaskBounds=", "FinalTaskBounds=",
                "PhysicalButtonState=", "PointerLockReleased=", "PointerCrossed=",
                "SnapHandlerExecuted=", "SnapCommitted=", "NativeTransferMethod=",
                "NativeTransferLatencyMs=", "TaskTransferVerified=",
                "NativeDragContinuationSupported=FALSE", "ContinuousDragVerified=",
                "RecoveryVerdict=", "AbortReason="
        };
        for (String field : requiredFields) {
            assertTrue("Missing report field: " + field, report.contains(field));
        }
    }
}
