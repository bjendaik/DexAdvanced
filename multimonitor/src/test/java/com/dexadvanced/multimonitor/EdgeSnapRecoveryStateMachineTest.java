package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeSnapRecoveryStateMachineTest {

    private static DisplayTopologyRegistry twoExternalTopology() {
        var reg = new DisplayTopologyRegistry();
        reg.setDefaultDisplayDesktopEligible(false);
        reg.update(List.of(
                new MiracastPlatform.Screen(0, "local:0", "Phone", 1, 0, 1080, 2340, 450, 120f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(131, "hdmi:w", "Wired", MiracastPlatform.TYPE_WIRED, 131, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(132, "wifi:x", "Wifi", MiracastPlatform.TYPE_WIFI, 132, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        ));
        return reg;
    }

    @Test public void defaultsToObserveOnlyWithFiveSeparateCapabilitiesAndFailClosedExperimentalMode() {
        var fsm = new EdgeSnapRecoveryStateMachine();
        assertEquals(EdgeSnapRecoveryStateMachine.Mode.OBSERVE_ONLY, fsm.mode());
        assertEquals(EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED, fsm.nativeTransferCapability());
        assertEquals(EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED, fsm.nativeContinuityCapability());
        assertEquals(EdgeSnapRecoveryStateMachine.CapabilityState.UNRESOLVED, fsm.slowFirstEdgeCapability());
        assertEquals(EdgeSnapRecoveryStateMachine.CapabilityState.SUPPORTED_VERIFIED, fsm.explicitShellTransferCapability());
        assertEquals(EdgeSnapRecoveryStateMachine.CapabilityState.UNSUPPORTED_CONFIRMED, fsm.antiSnapCapability());

        // Experimental mode remains strictly fail-closed when no verified non-root anti-snap API exists.
        fsm.setMode(EdgeSnapRecoveryStateMachine.Mode.FIRST_EDGE_STABILIZATION_EXPERIMENTAL);
        assertFalse(fsm.canExecuteExperimentalStabilization());
    }

    @Test public void survivesPointerLockReleaseAndBenignTopologyChangeUntilNativeCommit() {
        var topo = twoExternalTopology();
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54409, 131, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 1000L, 1000L));
        fsm.onDragSessionStart(1L, 1200L, topo.generation());
        fsm.onSharedEdgeApproach(1L, 131, 132);
        fsm.onDev2ResetObserved(1L, 131, 132, 1250L);
        fsm.onPointerLockReleased(1L);
        assertEquals(EdgeSnapRecoveryStateMachine.State.POINTER_LOCK_RELEASED, fsm.state());
        assertTrue(fsm.hasActiveNativeDrag());

        // Multiple crossings keep session alive in NATIVE_DRAG_CONTINUING!
        fsm.onPointerDisplayChanged(1L, 131, 132, 1260L);
        fsm.onPointerDisplayChanged(1L, 132, 131, 2200L);
        fsm.onPointerDisplayChanged(1L, 131, 132, 3200L);
        assertEquals(EdgeSnapRecoveryStateMachine.State.NATIVE_DRAG_CONTINUING, fsm.state());
        assertEquals(3, fsm.snapshot().totalPointerCrossings());

        // Benign callback MUST NOT cancel active native drag!
        var benign = topo.updateWithDiff(List.of(
                new MiracastPlatform.Screen(0, "local:0", "Phone", 1, 0, 1080, 2340, 450, 120f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(131, "hdmi:w", "Wired", MiracastPlatform.TYPE_WIRED, 131, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(132, "wifi:x", "Wifi", MiracastPlatform.TYPE_WIFI, 132, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(199, "virtual:v", "Virtual", MiracastPlatform.TYPE_VIRTUAL, 199, 1280, 720, 160, 60f, Display.STATE_ON, 0, 0)
        ), fsm.sourceDisplayId(), fsm.intendedTargetDisplayId());
        assertFalse(fsm.onSemanticTopologyChanged(benign));
        assertEquals(EdgeSnapRecoveryStateMachine.State.NATIVE_DRAG_CONTINUING, fsm.state());

        // Native transfer committed on drop!
        fsm.onNativeTransferCommitted(1L, 54409, 131, 132, 54473);
        assertEquals(EdgeSnapRecoveryStateMachine.State.NATIVE_TRANSFER_COMMITTED, fsm.state());
        assertEquals("NATIVE_TRANSFER_CONFIRMED", fsm.snapshot().recoveryVerdict());
    }

    @Test public void invalidatesActiveDragOnlyWhenParticipantRemoved() {
        var topo = twoExternalTopology();
        var fsm = new EdgeSnapRecoveryStateMachine();
        fsm.onDragCandidate(new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                54409, 131, 0, "Rect(10,10-800,600)", "freeform", "ResizeTaskPositioner", 1000L, 1000L));
        fsm.onDragSessionStart(2L, 1100L, topo.generation());
        fsm.onSharedEdgeApproach(2L, 131, 132);
        var removed = topo.updateWithDiff(List.of(
                new MiracastPlatform.Screen(0, "local:0", "Phone", 1, 0, 1080, 2340, 450, 120f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(131, "hdmi:w", "Wired", MiracastPlatform.TYPE_WIRED, 131, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        ), fsm.sourceDisplayId(), fsm.intendedTargetDisplayId());
        assertTrue(fsm.onSemanticTopologyChanged(removed));
        assertEquals(EdgeSnapRecoveryStateMachine.State.UNVERIFIABLE, fsm.state());
        assertEquals("TOPOLOGY_INVALIDATED", fsm.snapshot().recoveryVerdict());
    }
}
