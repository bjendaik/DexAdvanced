package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void separatesFourOutcomesAndRecordsPostResetObservationWithoutConflating() {
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragCycle(1000L, 1002L, "delayMs=0");
        diag.observePointerDisplay(1020L, 2, 1800f, 500f, 1800f, 500f, false);
        diag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, 1040L, 1040L, 2, 3,
                1919f, 500f, 1919f, 500f, -1, "edge=2->3:RIGHT delayMs=0");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1042L, 1042L, 2, 3,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.record(EdgeSnapDiagnostics.EventType.POINTER_CHOREOGRAPHER_DRAG_END, 1050L, 1055L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "Window drag finished");
        // Post-reset observer observes pointer moving to display 3, WITHOUT task display evidence.
        diag.observePointerDisplay(1080L, 3, 25f, 500f, 1945f, 500f, true);
        diag.finishPostResetObservation(3050L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);

        var outcome = diag.outcomeSummary();
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.resetCommandSent());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.dragLockReleased());
        assertEquals(8L, outcome.resetToDragEndMs());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.pointerDisplayChanged());
        assertEquals("d2->d3", outcome.pointerMoveDetail());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, outcome.taskDisplayChanged());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, outcome.physicalButtonRelease());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, outcome.snapActivated());
        // Must NOT claim TRANSFER_SUCCESS without TASK_DISPLAY_CHANGED evidence!
        assertEquals("UNKNOWN", outcome.transferVerdict());

        var events = diag.snapshotEvents();
        assertEquals(EdgeSnapDiagnostics.EventType.DRAG_START, events.get(0).type());
        assertEquals(EdgeSnapDiagnostics.EventType.SHARED_EDGE_APPROACH, events.get(1).type());
        assertEquals(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, events.get(2).type());
        assertEquals(EdgeSnapDiagnostics.EventType.POINTER_CHOREOGRAPHER_DRAG_END, events.get(3).type());
        assertEquals(EdgeSnapDiagnostics.EventType.POINTER_DISPLAY_CHANGED, events.get(4).type());
        assertEquals(EdgeSnapDiagnostics.EventType.POST_RESET_OBSERVATION_END, events.get(5).type());
        // Distinguishes source timestamp vs read timestamp.
        assertTrue(events.get(3).format().contains("src=1050ms read=1055ms (skew=5ms)"));
    }

    @Test public void marksTransferSuccessOnlyWhenPointerAndTaskDisplayBothChanged() {
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragCycle(2000L, 2000L, "delayMs=0");
        diag.observePointerDisplay(2010L, 2, 1800f, 500f, 1800f, 500f, false);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 2020L, 2020L, 2, 3,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok");
        diag.observePointerDisplay(2040L, 3, 40f, 500f, 1960f, 500f, true);
        diag.ingestLogLine("2.055  2000  2000 I ShellTaskOrganizer: onTaskMovedToDisplay task #77 displayId -> 3", 2055L, 2060L);
        diag.finishPostResetObservation(4020L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);

        var outcome = diag.outcomeSummary();
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.taskDisplayChanged());
        assertEquals(77, outcome.observedTaskId());
        assertEquals("SUCCESS", outcome.transferVerdict());
        assertTrue(diag.snapshotEvents().stream().anyMatch(e -> e.type() == EdgeSnapDiagnostics.EventType.TRANSFER_SUCCESS));
    }

    @Test public void parsesMonotonicLogcatTimestampsAndSnapEvidenceAndReportsFailedWhenSnappedWithoutMove() {
        assertEquals(123456L, EdgeSnapDiagnostics.parseMonotonicMs("  123.456  2000  2000 D Tag: msg"));
        assertEquals(-1L, EdgeSnapDiagnostics.parseMonotonicMs("not-a-timestamp line"));

        var diag = new EdgeSnapDiagnostics();
        diag.beginDragCycle(1000L, 1000L, "delayMs=0");
        diag.ingestLogLine("1.100  2000  2000 D DexSnappingGuide: show mLastSnapType=1 taskId=42", 1100L, 1112L);
        diag.finishPostResetObservation(3100L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);

        var outcome = diag.outcomeSummary();
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.snapActivated());
        assertEquals(42, outcome.observedTaskId());
        assertEquals("FAILED", outcome.transferVerdict());

        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T02:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2 minApproachDp=0.5 pollMs=20",
                "phoneInTopology=true\n",
                "ACTIVE", 100, 12,
                outcome, diag.snapshotEvents(), diag.snapshotLogs(),
                "-- WMSHELL --\n(test)\n"
        );
        assertTrue(report.contains("SEPARATED OUTCOMES"));
        assertTrue(report.contains("postResetObserver=INDEPENDENT_READ_ONLY window=2000ms"));
        assertTrue(report.contains("resetCommandSent=UNKNOWN"));
        assertTrue(report.contains("physicalButtonRelease=UNKNOWN"));
        assertTrue(report.contains("snapActivated=TRUE"));
        assertTrue(report.contains("transferVerdict=FAILED"));
        assertTrue(report.contains("src=1100ms read=1112ms (skew=12ms)"));
        assertTrue(report.contains("CONTINUOUS LOGCAT RING BUFFER"));
        assertTrue(report.contains("ONE UI 9 WMSHELL / SETTINGS / DEVICE_CONFIG / TASKS"));
    }

    @Test public void boundsTimelineAndLogRingBuffers() {
        var diag = new EdgeSnapDiagnostics();
        for (int i = 0; i < EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS + 30; i++) {
            diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, i, i, 2, 3,
                    0f, 0f, 0f, 0f, -1, "i=" + i);
        }
        assertEquals(EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS, diag.snapshotEvents().size());
        assertEquals(30L, diag.snapshotEvents().get(0).sourceMs());

        for (int i = 0; i < EdgeSnapDiagnostics.MAX_LOG_LINES + 50; i++) {
            diag.ingestLogLine(i + ".000 1000 1000 D WindowManager: line " + i, i * 1000L, i * 1000L + 2L);
        }
        assertEquals(EdgeSnapDiagnostics.MAX_LOG_LINES, diag.snapshotLogs().size());
    }
}
