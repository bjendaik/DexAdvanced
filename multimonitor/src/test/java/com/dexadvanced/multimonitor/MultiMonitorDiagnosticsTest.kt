package com.dexadvanced.multimonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiMonitorDiagnosticsTest {
    @Test fun healthyEnabledDragProducesZeroErrorsAndClearDiagnosticSummary() {
        val snap = MultiMonitorDiagSnapshot(
            shizukuStatus = "READY",
            serviceAvailable = true,
            flowPointerState = 1,
            dragSupported = true,
            dragAvailable = true,
            dragEnabled = true,
            dragActive = true,
            dragEdgeThresholdDp = 2,
            dragResetDelayMs = 500,
            dragEffectiveTarget = "external",
            dragRouteTarget = "d2:wired:local:1234",
            dragDisplaySummary = "participating=3, wired=1, wifi=1, phoneInTopo=true",
            dragCursorApi = "ok:IInputManager.getCursorPositionInLogicalDisplay(int)",
            dragResets = 5L,
            dragResetFailures = 0L,
            dragLastEdgeFromId = 2,
            dragLastEdgeToId = 3,
            dragLastEdgeEnterAtMs = 1_700_000_100L,
            dragLastEdgeElapsedMs = 512L,
            dragLastEdgeCancelAtMs = 1_700_000_050L,
            dragLastEdgeCancelReason = "left_edge_zone",
            dragRecentEvents = "DRAG_START at=100 delayMs=500\nEDGE_CANCEL reason=left_edge_zone",
        )
        assertFalse(MultiMonitorDiagnostics.hasActiveDragError(snap))
        assertFalse(MultiMonitorDiagnostics.hasActiveEdgeTriggerError(snap))
        assertFalse(MultiMonitorDiagnostics.hasActiveFlowPointerError(snap))
        assertTrue(MultiMonitorDiagnostics.errorEntries(snap).isEmpty())
        assertTrue(MultiMonitorDiagnostics.recoveredErrorEntries(snap).isEmpty())

        val line = MultiMonitorDiagnostics.formatStatusObservation(snap)
        assertTrue(line.startsWith("[DIAGNOSTIC]"))
        assertTrue(line.contains("edgeDp=2"))
        assertTrue(line.contains("triggerDelayMs=500"))
        assertTrue(line.contains("target=external"))
        assertTrue(line.contains("resetsOk=5"))
        assertTrue(line.contains("resetsFail=0"))
        assertTrue(line.contains("from=d2, to=d3"))
        assertTrue(line.contains("enterAtMs=1700000100"))
        assertTrue(line.contains("actual=512ms"))
        assertTrue(line.contains("cancelAtMs=1700000050"))
        assertTrue(line.contains("cancelReason=left_edge_zone"))
        assertTrue(line.contains("include_default_display_in_topology)=on"))
        assertTrue(line.contains("shizuku=READY"))
        assertTrue(line.contains("participating=3, wired=1, wifi=1, phoneInTopo=true"))
        val trace = MultiMonitorDiagnostics.formatDragTraceObservation(snap)!!
        assertTrue(trace.startsWith("[DIAGNOSTIC] dragTrace:"))
        assertTrue(trace.contains("DRAG_START"))
        assertTrue(trace.contains("EDGE_CANCEL"))
    }

    @Test fun reportsDragResetEdgeTriggerFlowPointerAndShizukuErrors() {
        val snap = MultiMonitorDiagSnapshot(
            shizukuStatus = "READY",
            bindingError = "Shizuku MultiMonitor service binding died",
            serviceAvailable = true,
            flowPointerState = -1,
            flowPointerError = "SecurityException: denied",
            lastFlowPointerOperation = "write",
            dragSupported = true,
            dragAvailable = true,
            dragEnabled = true,
            dragActive = true,
            dragEdgeThresholdDp = 2,
            dragEffectiveTarget = "external",
            dragRouteTarget = "d2:wired:local:abcd",
            dragCursorApi = "unavailable:no_matching_method",
            dragApplied = 10,
            dragFailed = 2,
            dragResets = 4L,
            dragResetFailures = 1L,
            dragError = "IOException: helper exited",
            dragLastResetFailure = "IOException: broken pipe",
        )
        val features = MultiMonitorDiagnostics.errorEntries(snap).map { it.feature }.toSet()
        assertEquals(
            setOf("shizuku.binding", "window_drag", "window_drag.reset", "window_drag.compat", "edge_trigger", "flow_pointer"),
            features,
        )
        val flowDetail = MultiMonitorDiagnostics.errorEntries(snap).first { it.feature == "flow_pointer" }.detail
        assertTrue(flowDetail.contains("include_default_display_in_topology"))
        assertTrue(flowDetail.contains("op=write"))
    }

    @Test fun retainsRecoveredErrorsAfterActiveErrorsClear() {
        val snap = MultiMonitorDiagSnapshot(
            shizukuStatus = "READY",
            serviceAvailable = true,
            flowPointerState = 0,
            flowPointerError = "",
            lastFlowPointerError = "SecurityException: temp",
            lastFlowPointerErrorAtMs = 1_700_000_001L,
            lastFlowPointerOperation = "read",
            dragError = "",
            dragLastError = "IOException: temporary",
            dragLastErrorAtMs = 1_700_000_002L,
            dragResetFailures = 0L,
            dragLastResetFailure = "IOException: write failed once",
            dragLastResetFailureAtMs = 1_700_000_003L,
        )
        assertTrue(MultiMonitorDiagnostics.errorEntries(snap).isEmpty())
        val recovered = MultiMonitorDiagnostics.recoveredErrorEntries(snap)
        assertEquals(3, recovered.size)
        assertTrue(recovered.any { it.feature == "flow_pointer.recovered" && it.detail.contains("include_default_display_in_topology") })
        assertTrue(recovered.any { it.feature == "window_drag.recovered" && it.detail.contains("temporary") })
        assertTrue(recovered.any { it.feature == "window_drag.reset.recovered" && it.detail.contains("write failed once") })
        assertTrue(MultiMonitorDiagnostics.formatRecoveredObservation(recovered.first()).startsWith("[RECOVERED]"))
    }
}
