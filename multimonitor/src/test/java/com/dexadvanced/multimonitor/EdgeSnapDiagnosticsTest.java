package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void rejectsMoveHomeTaskToTopAndNonTransferStackOps() {
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.000  1000  1000 I ActivityTaskManager: moveHomeTaskToTop displayId=0"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.010  1000  1000 I ActivityTaskManager: moveTaskToFront taskId=42"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.020  1000  1000 I ActivityTaskManager: moveTaskToBack taskId=42"));
        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.030  1000  1000 I ActivityTaskManager: moveToTop task #42"));

        var valid = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "10.040  1000  1000 I ShellTaskOrganizer: onTaskMovedToDisplay task #77 displayId -> 3");
        assertNotNull(valid);
        assertEquals(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, valid.type());
        assertEquals(77, valid.taskId());
        assertEquals(3, valid.targetDisplayId());
    }

    @Test public void separatesIndicatorReleasedCommittedAndActivated() {
        var released = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.000  1000  1000 D DesktopModeVisualIndicator: releaseVisualIndicator taskId=42");
        assertNotNull(released);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_RELEASED, released.type());

        var releasedZero = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.050  1000  1000 D DexSnappingGuide: mLastSnapType=0 taskId=42");
        assertNotNull(releasedZero);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_RELEASED, releasedZero.type());

        var activated = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.100  1000  1000 D DesktopTasksController: TO_SPLIT_RIGHT_INDICATOR taskId=42");
        assertNotNull(activated);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_INDICATOR_ACTIVATED, activated.type());

        var committed = EdgeSnapDiagnostics.parseLogLineForEvidence(
                "12.200  1000  1000 D DesktopTasksController: commitSnap TO_SPLIT_RIGHT taskId=42");
        assertNotNull(committed);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_COMMITTED, committed.type());
    }

    @Test public void isolatesSessionsWithZeroEverLeakage() {
        var diag = new EdgeSnapDiagnostics();

        // Session 1: complete transfer with exact identified taskId=77
        long s1 = diag.beginDragSession(1000L, 1000L, 2, 3, "delayMs=0");
        diag.identifyDraggedTask(1005L, 77, 2, "test");
        diag.observePointerDisplay(1010L, 2, 1800f, 500f, 1800f, 500f, false);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1020L, 1020L, 2, 3,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, 77, "result=ok");
        diag.observePointerDisplay(1040L, 3, 40f, 500f, 1960f, 500f, true);
        diag.ingestLogLine("1.055  2000  2000 I ShellTaskOrganizer: onTaskMovedToDisplay task #77 displayId -> 3", 1055L, 1060L);
        diag.finishPostResetObservation(3020L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);

        var o1 = diag.outcomeSummary();
        assertEquals(s1, o1.dragSessionId());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, o1.taskDisplayChanged());
        assertEquals("EXACT_MATCH", o1.taskMatchStatus());
        assertEquals("SUCCESS", o1.transferVerdict());

        // Session 2: fresh drag with NO reset, NO task move, NO pointer move -> everything UNKNOWN!
        long s2 = diag.beginDragSession(5000L, 5000L, -1, -1, "delayMs=0");
        assertTrue(s2 > s1);
        var o2 = diag.outcomeSummary();
        assertEquals(s2, o2.dragSessionId());
        assertEquals(-1, o2.identifiedTaskId());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2.resetCommandSent());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2.dragLockReleased());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2.pointerDisplayChanged());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2.taskDisplayChanged());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2.snapIndicatorActivated());
        assertEquals("UNKNOWN", o2.transferVerdict());

        // Mismatched taskId inside session 2 must NOT confirm session 2 moved.
        diag.identifyDraggedTask(5010L, 99, 2, "test");
        diag.ingestLogLine("5.050  2000  2000 I ShellTaskOrganizer: onTaskMovedToDisplay task #77 displayId -> 3", 5050L, 5055L);
        var o2After = diag.outcomeSummary();
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, o2After.taskDisplayChanged());
        assertTrue(o2After.taskMatchStatus().startsWith("MISMATCH"));
    }

    @Test public void normalizesMonotonicLogcatClockOntoElapsedRealtime() {
        var norm = new EdgeSnapDiagnostics.ClockNormalizer();
        // Device slept 5000ms -> elapsedRealtime is monotonic + 5000.
        long n1 = norm.normalize(1000L, 6015L); // 15ms delivery lag -> candidate offset 5015
        long n2 = norm.normalize(1020L, 6022L); // 2ms delivery lag  -> candidate offset 5002 (wins min!)
        long n3 = norm.normalize(1050L, 6080L); // 30ms delivery lag -> keeps offset 5002
        assertEquals(6015L, n1);
        assertEquals(6022L, n2);
        assertEquals(5002L, norm.offsetMs());
        assertEquals(6052L, n3);

        var diag = new EdgeSnapDiagnostics();
        // Earlier low-lag sample establishes true boottime-monotonic offset (5000ms).
        diag.ingestLogLine("1.000  2000  2000 D DesktopTasksController: init", 1000L, 6000L);
        diag.beginDragSession(6000L, "delayMs=0");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 6042L, 6042L, 2, 3,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok");
        // Logcat line generated 8ms after reset (monotonic 1050 -> normalized 6050), read 20ms late.
        diag.ingestLogLine("1.050  2000  2000 I PointerChoreographer: Window drag finished", 1050L, 6070L);
        assertEquals(8L, diag.outcomeSummary().resetToDragEndMs());
    }

    @Test public void boundsTimelineAndLogRingBuffers() {
        var diag = new EdgeSnapDiagnostics();
        for (int i = 0; i < EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS + 30; i++) {
            diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, i, i, 2, 3,
                    0f, 0f, 0f, 0f, -1, "i=" + i);
        }
        assertEquals(EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS, diag.snapshotEvents().size());
        assertEquals(30L, diag.snapshotEvents().get(0).normMs());

        for (int i = 0; i < EdgeSnapDiagnostics.MAX_LOG_LINES + 50; i++) {
            diag.ingestLogLine(i + ".000 1000 1000 D DesktopTasksController: line " + i, i * 1000L, i * 1000L + 2L);
        }
        assertEquals(EdgeSnapDiagnostics.MAX_LOG_LINES, diag.snapshotLogs().size());
    }

    @Test public void rendersDev6ReportWithAllSectionsAndNoEverLeakage() {
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragSession(1000L, 1000L, 2, 3, "delayMs=0");
        diag.ingestLogLine("1.100  2000  2000 D DesktopTasksController: TO_SPLIT_RIGHT_INDICATOR taskId=42", 1100L, 1112L);
        diag.ingestLogLine("1.200  2000  2000 D DesktopModeVisualIndicator: releaseVisualIndicator taskId=42", 1200L, 1205L);
        diag.finishPostResetObservation(3100L, EdgeSnapDiagnostics.POST_RESET_OBSERVE_MS);

        var outcome = diag.outcomeSummary();
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.snapIndicatorActivated());
        assertEquals(EdgeSnapDiagnostics.TriState.TRUE, outcome.snapIndicatorReleased());
        assertEquals(EdgeSnapDiagnostics.TriState.UNKNOWN, outcome.snapCommitted());
        assertEquals("UNKNOWN", outcome.transferVerdict());

        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T02:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2 minApproachDp=0.5 pollMs=20",
                "phoneInTopology=true\n",
                "ACTIVE", 100, 12,
                diag.clockOffsetMs(), diag.clockSamples(),
                outcome, diag.snapshotSessionHistory(), diag.snapshotEvents(), diag.snapshotLogs(),
                "-- WMSHELL --\n(test)\n"
        );
        assertTrue(report.contains("1.2.1-dev.6"));
        assertTrue(report.contains("NO ever* LEAKAGE"));
        assertTrue(report.contains("dragSessionId=s#1"));
        assertTrue(report.contains("snapIndicatorActivated=TRUE"));
        assertTrue(report.contains("snapIndicatorReleased=TRUE"));
        assertTrue(report.contains("snapCommitted=UNKNOWN"));
        assertTrue(report.contains("SESSION HISTORY"));
        assertTrue(report.contains("MANUAL_TEST_ONLY"));
    }
}
