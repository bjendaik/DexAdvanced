package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.*;

public class EdgeSnapRecoveryStateMachineTest {

    @Test public void executesSingleShotRecoveryOnlyForVerifiedRouteAndMoveGesture() {
        var fsm = new EdgeSnapRecoveryStateMachine();
        // Resize gesture (ctrlType != 0) must be ignored as drag candidate.
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 113, 2, "Rect(100,100-900,700)", "freeform", "ResizeTaskPositioner", 1000L));
        assertNull(fsm.pendingCandidate());

        // Move gesture (ctrlType == 0) 300ms before session start binds cleanly.
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 113, 0, "Rect(100,100-900,700)", "freeform", "ResizeTaskPositioner", 1000L));
        fsm.onDragSessionStart(1L, 1300L);
        fsm.onSharedEdgeApproach(1L, 113, 114);
        fsm.onVirtualMouseResetOk(1L, 113, 114);
        fsm.onPointerLockReleased(1L);
        fsm.onPointerDisplayChanged(1L, 113, 114);
        fsm.onSnapEvidence(1L, 54323, true, false, "Rect(964,0-1920,1024)");

        // Unverified route -> UNSUPPORTED!
        assertNull(fsm.evaluateRecoveryTrigger(1L, true, 1400L));
        assertEquals(EdgeSnapRecoveryStateMachine.State.UNSUPPORTED, fsm.state());

        // Start a fresh session WITH verified route d113->d114.
        fsm.markRouteVerified(113, 114, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT);
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 113, 0, "Rect(100,100-900,700)", "freeform", "ResizeTaskPositioner", 2000L));
        fsm.onDragSessionStart(2L, 2250L);
        fsm.onSharedEdgeApproach(2L, 113, 114);
        fsm.onVirtualMouseResetOk(2L, 113, 114);
        fsm.onPointerLockReleased(2L);
        fsm.onPointerDisplayChanged(2L, 113, 114);
        fsm.onSnapEvidence(2L, 54323, true, false, "Rect(964,0-1920,1024)");

        var req = fsm.evaluateRecoveryTrigger(2L, true, 2350L);
        assertNotNull(req);
        assertEquals(54323, req.taskId());
        assertEquals(113, req.sourceDisplayId());
        assertEquals(114, req.targetDisplayId());
        assertEquals(NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT, req.methodKey());
        // Single-transfer-per-crossing invariant: second call returns null!
        assertNull(fsm.evaluateRecoveryTrigger(2L, true, 2360L));

        fsm.markTransferExecuting(2L);
        fsm.onTransferResult(2L, EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET, 114, 240L, "Rect(100,100-900,700)", "OK");
        var snap = fsm.snapshot();
        assertEquals(EdgeSnapRecoveryStateMachine.TriState.TRUE, snap.taskTransferVerified());
        assertEquals(EdgeSnapRecoveryStateMachine.TriState.FALSE, snap.nativeDragContinuationSupported());
        assertEquals(EdgeSnapRecoveryStateMachine.TriState.UNKNOWN, snap.continuousDragVerified());
        assertEquals(EdgeSnapRecoveryStateMachine.State.DRAG_CONTINUATION_PENDING, snap.state());
    }

    @Test public void cancelsOnPointerReturnToSourceAndClearsRoutesOnTopologyChange() {
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.markRouteVerified(113, 114, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT);
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 113, 0, "Rect(0,0-800,600)", "freeform", "ResizeTaskPositioner", 1000L));
        fsm.onDragSessionStart(1L, 1200L);
        fsm.onSharedEdgeApproach(1L, 113, 114);
        fsm.onVirtualMouseResetOk(1L, 113, 114);
        fsm.onPointerLockReleased(1L);
        fsm.onPointerDisplayChanged(1L, 113, 114);
        // User changed direction back to source display 113 before transfer ran.
        fsm.onPointerDisplayChanged(1L, 114, 113);
        assertEquals(EdgeSnapRecoveryStateMachine.State.CANCELLED, fsm.state());
        assertNull(fsm.evaluateRecoveryTrigger(1L, true, 1300L));

        fsm.onTopologyChanged("113,114->113");
        assertTrue(fsm.snapshotVerifiedRoutes().isEmpty());
    }

    @Test public void ignoresStalePendingCandidate() {
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54323, 113, 0, "Rect(0,0-800,600)", "freeform", "ResizeTaskPositioner", 1000L));
        // 1500ms later (> PENDING_CANDIDATE_MAX_AGE_MS = 1000ms) -> must NOT bind!
        fsm.onDragSessionStart(1L, 2500L);
        assertEquals(-1, fsm.snapshot().identifiedTaskId());
    }
}
