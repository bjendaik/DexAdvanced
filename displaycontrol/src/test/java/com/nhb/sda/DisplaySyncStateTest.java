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
        org.junit.Assert.assertEquals("— FPS", DisplayPanel.formatVirtualFps(""));
        org.junit.Assert.assertEquals("— FPS", DisplayPanel.formatVirtualFps(null));
        org.junit.Assert.assertEquals("60 FPS", DisplayPanel.formatVirtualFps("60 fps"));
        org.junit.Assert.assertEquals("100 FPS", DisplayPanel.formatVirtualFps("100"));
        org.junit.Assert.assertEquals("120 FPS", DisplayPanel.formatVirtualFps("120 FPS"));
    }
}
