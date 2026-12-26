package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeSnapRecoveryStateMachineTest {

    private static DisplayTopologyRegistry twoDisplayTopology() {
        var reg = new DisplayTopologyRegistry();
        reg.setDefaultDisplayDesktopEligible(false);
        reg.update(List.of(
                new MiracastPlatform.Screen(0, "local:0", "Phone", 1, 0, 1440, 3120, 480, 120f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(125, "hdmi:w", "Wired", MiracastPlatform.TYPE_WIRED, 125, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(126, "wifi:x", "Wifi", MiracastPlatform.TYPE_WIFI, 126, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        ));
        return reg;
    }

    @Test public void rejectsMoveToNextDisplayAsExactRouteAndRejectsPhoneTarget() {
        var topo = twoDisplayTopology();
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.setMode(EdgeSnapRecoveryStateMachine.Mode.EXACT_TASK_TRANSFER);
        // moveToNextDisplay MUST NEVER unlock an exact route!
        fsm.markExactRouteVerified(125, 126, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT);
        assertNull(fsm.verifiedExactMethod(125, 126));

        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 125, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 1000L, 1000L));
        fsm.onDragSessionStart(1L, 1200L, topo.generation());
        fsm.onSharedEdgeApproach(1L, 125, 0); // Phone d0 target!
        fsm.onDev2ResetObserved(1L, 125, 0, 1250L);
        fsm.onPointerLockReleased(1L);
        fsm.onPointerDisplayChanged(1L, 125, 0, 1270L);
        assertNull(fsm.evaluateExactTransferTrigger(1L, topo, 1300L, PhysicalButtonStateObserver.ButtonState.UNKNOWN));
        assertTrue(fsm.snapshot().abortReason().contains("not_desktop_eligible"));
    }

    @Test public void preservesFirstCrossingDirectionAndCancelsTokenOnReturnToSource() {
        var topo = twoDisplayTopology();
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.setMode(EdgeSnapRecoveryStateMachine.Mode.EXACT_TASK_TRANSFER);
        fsm.markExactRouteVerified(125, 126, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_DISPLAY);
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 125, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 1000L, 1000L));
        fsm.onDragSessionStart(1L, 1200L, topo.generation());
        long tok1 = fsm.executionToken();
        fsm.onSharedEdgeApproach(1L, 125, 126);
        fsm.onDev2ResetObserved(1L, 125, 126, 1250L);
        fsm.onPointerLockReleased(1L);
        fsm.onPointerDisplayChanged(1L, 125, 126, 1270L);
        // Pointer returns to source 125 -> immutable firstCrossingDirection stays d125->d126!
        fsm.onPointerDisplayChanged(1L, 126, 125, 1400L);
        var snap = fsm.snapshot();
        assertEquals("d125->d126", snap.firstCrossingDirection());
        assertEquals(125, snap.lastPointerDisplay());
        assertEquals(EdgeSnapRecoveryStateMachine.TriState.TRUE, snap.pointerReturnedToSource());
        assertEquals(EdgeSnapRecoveryStateMachine.State.CANCELLED, snap.state());
        assertFalse(fsm.isTokenCurrent(1L, tok1, topo.generation()));
    }

    @Test public void wrongDisplayInvalidatesRouteAndBlocksContinuousHandoffWithoutVerifiedButtonState() {
        var topo = twoDisplayTopology();
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.setMode(EdgeSnapRecoveryStateMachine.Mode.EXACT_TASK_TRANSFER);
        fsm.markExactRouteVerified(125, 126, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_DISPLAY);
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 125, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 1000L, 1000L));
        fsm.onDragSessionStart(1L, 1200L, topo.generation());
        fsm.onSharedEdgeApproach(1L, 125, 126);
        fsm.onDev2ResetObserved(1L, 125, 126, 1250L);
        fsm.onPointerLockReleased(1L);
        fsm.onPointerDisplayChanged(1L, 125, 126, 1270L);

        var req = fsm.evaluateExactTransferTrigger(1L, topo, 1300L, PhysicalButtonStateObserver.ButtonState.UNKNOWN);
        assertNotNull(req);
        // Simulate landing on d0 -> route invalidated!
        fsm.onTransferResult(1L, req.executionToken(),
                EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY, 0, 100L, 500L, "UNKNOWN", "landed_d0");
        assertNull(fsm.verifiedExactMethod(125, 126));

        // Continuous handoff requires SUPPORTED_VERIFIED + PRESSED button state.
        fsm.setMode(EdgeSnapRecoveryStateMachine.Mode.CONTINUOUS_NATIVE_HANDOFF);
        fsm.setHandoffCapability(EdgeSnapRecoveryStateMachine.HandoffCapability.UNSUPPORTED_CONFIRMED);
        fsm.markExactRouteVerified(125, 126, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_DISPLAY);
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 125, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 2000L, 2000L));
        fsm.onDragSessionStart(2L, 2100L, topo.generation());
        fsm.onSharedEdgeApproach(2L, 125, 126);
        fsm.onDev2ResetObserved(2L, 125, 126, 2150L);
        fsm.onPointerLockReleased(2L);
        fsm.onPointerDisplayChanged(2L, 125, 126, 2170L);
        assertNull(fsm.evaluateExactTransferTrigger(2L, topo, 2200L, PhysicalButtonStateObserver.ButtonState.UNKNOWN));
    }
}
