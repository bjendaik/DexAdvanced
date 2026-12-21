package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class AdaptivePacingControllerTest {
    @Test public void transitionsThroughActiveWaitingAndPowerSavingOnThreeSecondIdle() {
        var controller = new AdaptivePacingController();
        var start = controller.configure(true, true, 144, 60, 1_000L);
        assertEquals(AdaptivePacingController.State.ACTIVE, start.state());
        assertEquals(AdaptivePacingController.Action.APPLY_TARGET, start.action());
        assertEquals(144, start.targetHz());
        controller.onApplyResult(144, true, 1_000L);

        var early = controller.onTick(1_500L);
        assertEquals(AdaptivePacingController.State.ACTIVE, early.state());
        assertEquals(AdaptivePacingController.Action.NONE, early.action());

        var waiting = controller.onTick(2_000L);
        assertEquals(AdaptivePacingController.State.WAITING_IDLE, waiting.state());
        assertEquals(AdaptivePacingController.Action.NONE, waiting.action());

        // Still under 3000ms -> do not drop yet.
        assertEquals(AdaptivePacingController.State.WAITING_IDLE, controller.onTick(3_999L).state());

        // At 3000ms idle -> drop to 60Hz.
        var drop = controller.onTick(4_000L);
        assertEquals(AdaptivePacingController.State.POWER_SAVING, drop.state());
        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, drop.action());
        assertEquals(60, drop.targetHz());
        controller.onApplyResult(60, true, 4_000L);

        // User moves mouse or touches screen -> immediately boosts back to 144Hz.
        var wake = controller.onUserActivity(4_200L);
        assertEquals(AdaptivePacingController.State.ACTIVE, wake.state());
        assertEquals(AdaptivePacingController.Action.APPLY_TARGET, wake.action());
        assertEquals(144, wake.targetHz());
    }

    @Test public void doesNotDropDuringGamingOrContinuousMotion() {
        var controller = new AdaptivePacingController();
        controller.configure(true, true, 144, 60, 1_000L);
        controller.onMotionState(true, 1_500L);

        // Even 10 seconds without mouse/keyboard input, active game/video holds 144Hz.
        var tick = controller.onTick(11_500L);
        assertEquals(AdaptivePacingController.State.ACTIVE, tick.state());
        assertEquals(AdaptivePacingController.Action.NONE, tick.action());

        // Once motion stops, waits a full 3 seconds before dropping.
        controller.onMotionState(false, 12_000L);
        assertEquals(AdaptivePacingController.State.ACTIVE, controller.onTick(12_100L).state());
        var drop = controller.onTick(15_000L);
        assertEquals(AdaptivePacingController.State.POWER_SAVING, drop.state());
        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, drop.action());
    }

    @Test public void backsOffToPreventOscillationWhenDropIsRejected() {
        var controller = new AdaptivePacingController();
        controller.configure(true, true, 144, 60, 0L);

        var drop = controller.onTick(3_000L);
        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, drop.action());

        // Backend refuses 60Hz (e.g. phone screen off): reverts to ACTIVE with 15s backoff.
        var failed = controller.onApplyResult(60, false, 3_050L);
        assertEquals(AdaptivePacingController.State.ACTIVE, failed.state());
        assertEquals(144, failed.targetHz());

        // Must not keep retrying drop every tick during backoff window.
        assertEquals(AdaptivePacingController.Action.NONE, controller.onTick(7_000L).action());
        assertEquals(AdaptivePacingController.Action.NONE, controller.onTick(17_000L).action());

        // After backoff expires, idle drop may be attempted again.
        var retryDrop = controller.onTick(18_100L);
        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, retryDrop.action());
    }

    @Test public void unverifiedBackendStaysUnavailableAndStopResetsState() {
        var controller = new AdaptivePacingController();
        var unavail = controller.configure(true, false, 144, 60, 0L);
        assertEquals(AdaptivePacingController.State.UNAVAILABLE, unavail.state());
        assertEquals(AdaptivePacingController.Action.NONE, unavail.action());
        assertEquals(AdaptivePacingController.Action.NONE, controller.onUserActivity(500L).action());

        var stopped = controller.stop();
        assertEquals(AdaptivePacingController.State.INACTIVE, stopped.state());
        assertFalse(controller.isEnabled());
    }

    @Test public void clearFailureBackoffAllowsImmediateResumeAfterPhoneScreenWakes() {
        var controller = new AdaptivePacingController();
        controller.configure(true, true, 120, 60, 0L);

        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, controller.onTick(3_000L).action());
        controller.onApplyResult(60, false, 3_050L);
        assertEquals(AdaptivePacingController.Action.NONE, controller.onTick(6_500L).action());

        controller.clearFailureBackoff();
        var resumed = controller.onTick(6_500L);
        assertEquals(AdaptivePacingController.State.POWER_SAVING, resumed.state());
        assertEquals(AdaptivePacingController.Action.APPLY_IDLE_60, resumed.action());
    }

    @Test public void verifiesPhysicalRangeLockWhenDecouplingExternalRenderRate() {
        var extMode = new AppPacingController.PanelMode(7, new ModeSpec(1920, 1080, 100f));
        var decoupled = AppPacingController.forPanelModeAndRenderRate(extMode, 60f, false);
        assertTrue(AppPacingController.matchesPhysicalRange(decoupled, 100f));
        assertTrue(AppPacingController.matchesPolicyOrRenderRate(decoupled, decoupled, 60));
        assertFalse(AppPacingController.matchesPhysicalRange(decoupled, 60f));

        var legacy = AppPacingController.forPanelModeAndRenderRate(extMode, 60f, true);
        assertFalse(AppPacingController.matchesPhysicalRange(legacy, 100f));

        var upperBound = AppPacingController.forPanelModeAndRenderRange(extMode, 0f, 60f, false);
        assertTrue(AppPacingController.matchesPhysicalRange(upperBound, 100f));
        assertTrue(AppPacingController.matchesPolicyOrRenderRate(upperBound, upperBound, 60));
        assertTrue(AppPacingController.formatSummary(upperBound).contains("r=0.0..60.0"));
    }
}
