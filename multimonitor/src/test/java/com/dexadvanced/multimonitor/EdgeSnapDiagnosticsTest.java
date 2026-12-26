package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeSnapDiagnosticsTest {

    @Test public void recordsMonotonicTimelineAndDetectsPointerDisplayChanges() {
        var diag = new EdgeSnapDiagnostics();
        diag.record(EdgeSnapDiagnostics.EventType.DRAG_DETECTED, 1000L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "delayMs=0");
        diag.observePointerDisplay(1020L, 2, 1800f, 500f, 1800f, 500f);
        diag.observePointerDisplay(1040L, 2, 1919f, 500f, 1919f, 500f); // same display, no change event
        diag.record(EdgeSnapDiagnostics.EventType.SHARED_EDGE_ENTER, 1040L, 2, 3,
                1919f, 500f, 1919f, 500f, -1, "edge=2->3:RIGHT delayMs=0");
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 1045L, 2, 3,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=0");
        diag.observePointerDisplay(1060L, 3, 20f, 500f, 1940f, 500f);
        diag.record(EdgeSnapDiagnostics.EventType.DRAG_END, 1200L, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "END");

        var events = diag.snapshotEvents();
        assertEquals(5, events.size());
        assertEquals(EdgeSnapDiagnostics.EventType.DRAG_DETECTED, events.get(0).type());
        assertEquals(EdgeSnapDiagnostics.EventType.SHARED_EDGE_ENTER, events.get(1).type());
        assertEquals(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, events.get(2).type());
        assertEquals(EdgeSnapDiagnostics.EventType.POINTER_DISPLAY_CHANGED, events.get(3).type());
        assertEquals(2, events.get(3).displayId());
        assertEquals(3, events.get(3).targetDisplayId());
        assertEquals(EdgeSnapDiagnostics.EventType.DRAG_END, events.get(4).type());
        assertFalse(diag.snapEvidenceSeen());
        assertFalse(diag.taskDisplayChangeSeen());
    }

    @Test public void marksUnobservedSnapAndTaskDisplayChangedAsUnknown() {
        String rawLog = """
                100.000 1000 1000 I UnrelatedTag: hello
                101.000 1000 1000 I PointerChoreographer: Window drag started
                """;
        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T01:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2 minApproachDp=0.5 pollMs=20 triggerDelayMs=0",
                "phoneInTopology=true\n",
                List.of(),
                false,
                false,
                rawLog
        );
        assertTrue(report.contains("edgeSnapGuardStatus=NOT_IMPLEMENTED"));
        assertTrue(report.contains("SNAP_DETECTED:UNKNOWN"));
        assertTrue(report.contains("TASK_DISPLAY_CHANGED:UNKNOWN"));
        assertTrue(report.contains("taskId:UNKNOWN"));
        assertTrue(report.contains("PointerChoreographer: Window drag started"));
        assertFalse(report.contains("UnrelatedTag"));
    }

    @Test public void parsesRealSnapAndTaskDisplayEvidenceAndTaskIdFromLogcat() {
        String snapLine = "102.500 2000 2000 D DexSnappingGuide: show mLastSnapType=1 taskId=42";
        var snap = EdgeSnapDiagnostics.parseLogLineForEvidence(snapLine);
        assertNotNull(snap);
        assertEquals(EdgeSnapDiagnostics.EventType.SNAP_DETECTED, snap.type());
        assertEquals(42, snap.taskId());

        String moveLine = "103.000 2000 2000 I ShellTaskOrganizer: onTaskMovedToDisplay task #77 displayId -> 3";
        var move = EdgeSnapDiagnostics.parseLogLineForEvidence(moveLine);
        assertNotNull(move);
        assertEquals(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, move.type());
        assertEquals(77, move.taskId());

        assertNull(EdgeSnapDiagnostics.parseLogLineForEvidence("104.000 100 100 I AudioFlinger: muted"));

        String report = EdgeSnapDiagnostics.renderReport(
                "2026-12-26T01:00:00Z", "samsung", "SM-S928B", "17", 37, "180000", 2000,
                "edgeDp=2", "phoneInTopology=true\n",
                List.of(), false, false, snapLine + "\n" + moveLine
        );
        assertTrue(report.contains("SNAP_DETECTED:OBSERVED"));
        assertTrue(report.contains("TASK_DISPLAY_CHANGED:OBSERVED"));
        assertTrue(report.contains("taskId:42"));
    }

    @Test public void boundsRingBufferToMaxEvents() {
        var diag = new EdgeSnapDiagnostics();
        for (int i = 0; i < EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS + 30; i++) {
            diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, i, 2, 3,
                    0f, 0f, 0f, 0f, -1, "i=" + i);
        }
        var events = diag.snapshotEvents();
        assertEquals(EdgeSnapDiagnostics.MAX_TIMELINE_EVENTS, events.size());
        assertEquals(30L, events.get(0).monotonicMs());
    }
}
