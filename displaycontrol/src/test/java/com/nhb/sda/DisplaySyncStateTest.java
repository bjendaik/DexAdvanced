package com.nhb.sda;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DisplaySyncStateTest {
    @Test
    public void stalePreCommandRefreshIsRejectedAfterCommandReadback() {
        var ordering = new ShizukuManager.SnapshotOrdering();
        long refreshSeq = ordering.nextRefreshSeq();
        long cmdSeq = ordering.markCommandCompleted();

        assertFalse(ordering.shouldAcceptRefresh(refreshSeq));
        assertTrue(ordering.shouldAcceptCommand(cmdSeq));

        long followUpSeq = ordering.nextRefreshSeq();
        assertTrue(ordering.shouldAcceptRefresh(followUpSeq));
    }

    @Test
    public void consecutiveCommandsRejectOlderOutOfOrderCommandSnapshot() {
        var ordering = new ShizukuManager.SnapshotOrdering();
        long firstCmd = ordering.markCommandCompleted();
        long secondCmd = ordering.markCommandCompleted();

        assertFalse(ordering.shouldAcceptCommand(firstCmd));
        assertTrue(ordering.shouldAcceptCommand(secondCmd));
    }

    @Test
    public void refreshCoalescerQueuesFollowUpWhenCommandCompletesInFlight() {
        var coalescer = new ShizukuManager.RefreshCoalescer();
        assertTrue(coalescer.begin());
        assertFalse(coalescer.begin());
        // Command finished while refresh was running -> must trigger follow-up refresh.
        assertFalse(coalescer.requestFollowUp());
        assertTrue(coalescer.finish());
        assertFalse(coalescer.inFlight);
        assertFalse(coalescer.pending);

        // No pending follow-up when idle.
        assertTrue(coalescer.requestFollowUp());
        coalescer.reset();
        assertFalse(coalescer.inFlight);
        assertFalse(coalescer.pending);
    }

    @Test
    public void orderingResetsOnServiceDisconnectAndReconnect() {
        var ordering = new ShizukuManager.SnapshotOrdering();
        ordering.markCommandCompleted();
        ordering.markCommandCompleted();
        ordering.reset();

        long fresh = ordering.nextRefreshSeq();
        assertTrue(ordering.shouldAcceptRefresh(fresh));
        assertFalse(ShizukuManager.shouldAcceptResult(1L, 2L, true));
        assertFalse(ShizukuManager.shouldAcceptResult(2L, 2L, false));
        assertTrue(ShizukuManager.shouldAcceptResult(2L, 2L, true));
    }

    @Test
    public void programmaticSpinnerEchoIsIgnoredWhileRealUserSelectionRuns() {
        assertTrue(DisplayPanel.isProgrammaticSpinnerEcho(2, 2));
        assertTrue(DisplayPanel.isProgrammaticSpinnerEcho(0, 0));
        assertFalse(DisplayPanel.isProgrammaticSpinnerEcho(2, 3));
        assertFalse(DisplayPanel.isProgrammaticSpinnerEcho(null, 0));
    }

    @Test
    public void explicitHighRefreshActionNeverInvertsWhenSnapshotChanges() {
        org.junit.Assert.assertEquals(DisplayModule.HighRefreshAction.ENABLE,
                DisplayModule.resolveHighRefreshAction(true, false));
        org.junit.Assert.assertEquals(DisplayModule.HighRefreshAction.DISABLE,
                DisplayModule.resolveHighRefreshAction(false, true));
        org.junit.Assert.assertEquals(DisplayModule.HighRefreshAction.NO_OP,
                DisplayModule.resolveHighRefreshAction(true, true));
        org.junit.Assert.assertEquals(DisplayModule.HighRefreshAction.NO_OP,
                DisplayModule.resolveHighRefreshAction(false, false));
    }

    @Test
    public void formatsEmbeddedVirtualFpsCleanly() {
        org.junit.Assert.assertEquals("", DisplayPanel.formatVirtualFps(""));
        org.junit.Assert.assertEquals("", DisplayPanel.formatVirtualFps(null));
        org.junit.Assert.assertEquals("", DisplayPanel.formatVirtualFps("--"));
        org.junit.Assert.assertEquals("", DisplayPanel.formatVirtualFps("— FPS"));
        org.junit.Assert.assertEquals("60 FPS", DisplayPanel.formatVirtualFps("60 fps"));
        org.junit.Assert.assertEquals("100 FPS", DisplayPanel.formatVirtualFps("100"));
        org.junit.Assert.assertEquals("120 FPS", DisplayPanel.formatVirtualFps("120 FPS"));
        org.junit.Assert.assertEquals("59 FPS", DisplayPanel.formatVirtualFps("59.60 fps"));
        org.junit.Assert.assertEquals("75 FPS", DisplayPanel.formatVirtualFps("74.65"));
        org.junit.Assert.assertEquals("120 FPS", DisplayPanel.formatVirtualFps("119,82 FPS"));
    }

    @Test
    public void roundsDisplayFpsWithPointSixThresholdAndEpsilon() {
        org.junit.Assert.assertEquals(59, DisplayPanel.roundDisplayFps(59.58));
        org.junit.Assert.assertEquals(59, DisplayPanel.roundDisplayFps(59.60));
        org.junit.Assert.assertEquals(59, DisplayPanel.roundDisplayFps(59.60000000000001));
        org.junit.Assert.assertEquals(59, DisplayPanel.roundDisplayFps(59.6f));
        org.junit.Assert.assertEquals(60, DisplayPanel.roundDisplayFps(59.61));
        org.junit.Assert.assertEquals(60, DisplayPanel.roundDisplayFps(59.95));
        org.junit.Assert.assertEquals(75, DisplayPanel.roundDisplayFps(74.65));
        org.junit.Assert.assertEquals(100, DisplayPanel.roundDisplayFps(99.98));
        org.junit.Assert.assertEquals(120, DisplayPanel.roundDisplayFps(119.82));
        org.junit.Assert.assertEquals(0, DisplayPanel.roundDisplayFps(0.0));
        org.junit.Assert.assertEquals(0, DisplayPanel.roundDisplayFps(-10.0));
        org.junit.Assert.assertEquals(0, DisplayPanel.roundDisplayFps(Double.NaN));
    }

    @Test
    public void formatsRevertCountdownLocalized() {
        org.junit.Assert.assertEquals("Hoàn tác sau 15 giây", DisplayPanel.formatRevertCountdown(15, true));
        org.junit.Assert.assertEquals("Reverting in 15s", DisplayPanel.formatRevertCountdown(15, false));
        org.junit.Assert.assertEquals("Hoàn tác sau 0 giây", DisplayPanel.formatRevertCountdown(-2, true));
        org.junit.Assert.assertEquals("Reverting in 0s", DisplayPanel.formatRevertCountdown(-2, false));
    }

    @Test
    public void formatsSupportedModesTooltipGroupsDedupesAndSorts() {
        org.junit.Assert.assertEquals("", DisplayPanel.formatSupportedModesTooltip("Q27G40ZE", null, true));
        org.junit.Assert.assertEquals("", DisplayPanel.formatSupportedModesTooltip("Q27G40ZE", java.util.List.of(), false));

        var modes = java.util.List.of(
                new ModeSpec(1920, 1080, 120f),
                new ModeSpec(1280, 720, 60f),
                new ModeSpec(2560, 1440, 100f),
                new ModeSpec(2560, 1440, 60f),
                new ModeSpec(2560, 1440, 60.01f), // duplicate within tolerance
                new ModeSpec(2560, 1440, 75f),
                new ModeSpec(1920, 1080, 50f),
                new ModeSpec(1920, 1080, 60f),
                new ModeSpec(1280, 720, 50f)
        );
        String expectedVi = "Q27G40ZE\n\nChế độ màn hình hỗ trợ\n\n"
                + "2560 × 1440: 60, 75, 100 Hz\n"
                + "1920 × 1080: 50, 60, 120 Hz\n"
                + "1280 × 720: 50, 60 Hz";
        String expectedEn = "Q27G40ZE\n\nSupported display modes\n\n"
                + "2560 × 1440: 60, 75, 100 Hz\n"
                + "1920 × 1080: 50, 60, 120 Hz\n"
                + "1280 × 720: 50, 60 Hz";
        org.junit.Assert.assertEquals(expectedVi, DisplayPanel.formatSupportedModesTooltip("Q27G40ZE", modes, true));
        org.junit.Assert.assertEquals(expectedEn, DisplayPanel.formatSupportedModesTooltip("Q27G40ZE", modes, false));
    }

    @Test
    public void validatesFpsTextStrictlyBeforeShowingHeaderBadge() {
        assertFalse(DisplayPanel.isValidFpsText(null));
        assertFalse(DisplayPanel.isValidFpsText(""));
        assertFalse(DisplayPanel.isValidFpsText("   "));
        assertFalse(DisplayPanel.isValidFpsText("--"));
        assertFalse(DisplayPanel.isValidFpsText("—"));
        assertFalse(DisplayPanel.isValidFpsText("-- FPS"));
        assertFalse(DisplayPanel.isValidFpsText("— FPS"));
        assertTrue(DisplayPanel.isValidFpsText("60 FPS"));
        assertTrue(DisplayPanel.isValidFpsText("100"));
        assertTrue(DisplayPanel.isValidFpsText("120.5 FPS"));
    }

    @Test
    public void phoneScreenWakePolicyPreventsOverlappingOrPrematureResume() {
        var policy = new PhoneScreenWakeGuard.PolicyState();
        assertTrue(policy.beginTransaction());
        assertFalse(policy.beginTransaction()); // overlapping tx does not re-pause
        assertTrue(policy.isPaused());
        assertFalse(policy.endTransaction(true)); // first tx ends, second still active -> stay paused
        var trialHold = policy.setTrialHeld(true, true);
        assertFalse(trialHold.getFirst()); // already paused
        assertFalse(trialHold.getSecond()); // do not resume
        assertFalse(policy.endTransaction(true)); // trial still held -> stay paused
        var release = policy.setTrialHeld(false, true);
        assertTrue(release.getSecond()); // resumes screen-off only when user enabled it
        assertFalse(policy.isPaused());

        // When user has screen-off disabled, never resume screen-off after tx.
        assertTrue(policy.beginTransaction());
        assertFalse(policy.endTransaction(false));
        assertFalse(policy.isPaused());

        // Disconnect clears stuck holds cleanly.
        assertTrue(policy.beginTransaction());
        policy.setTrialHeld(true, true);
        assertTrue(policy.resetForDisconnect(true));
        assertFalse(policy.isPaused());
    }

    @Test
    public void pickerModePreservesUnappliedHzDraftAcrossRefresh() {
        var m60 = new ModeSpec(2560, 1440, 60f);
        var m100 = new ModeSpec(2560, 1440, 100f);
        var m120 = new ModeSpec(2560, 1440, 120f);
        var choices = java.util.List.of(m60, m100, m120);
        org.junit.Assert.assertEquals(m100, DisplayOptions.pickerMode(choices, m60, m100));
        org.junit.Assert.assertEquals(m60, DisplayOptions.pickerMode(choices, m60, null));
    }

    @Test
    public void toastFeedbackIsRestrictedToFailuresAndPartialSuccess() {
        assertFalse(DisplayPanel.shouldShowToastFeedback(true, false));
        assertTrue(DisplayPanel.shouldShowToastFeedback(false, false));
        assertTrue(DisplayPanel.shouldShowToastFeedback(true, true));
        assertTrue(DisplayPanel.shouldShowToastFeedback(false, true));
    }
}
