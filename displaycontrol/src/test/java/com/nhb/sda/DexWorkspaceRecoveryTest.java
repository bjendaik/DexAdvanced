package com.nhb.sda;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DexWorkspaceRecoveryTest {
    private static final String WIRED_ID = "edid:AOC-Q27G40ZE";
    private static final String PHYS_ID = "4613343051347587589";

    private static DexWorkspaceRecovery.SafetyGates healthyGates() {
        return new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true,
                false, false, false, false,
                true, false, true);
    }

    private static DexWorkspaceRecovery.WorkspaceSnapshot healthySnapshot(int displayId) {
        return new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, displayId, PHYS_ID, WIRED_ID,
                true, true, true, true, 2, true, true, true);
    }

    private static DexWorkspaceRecovery.WorkspaceSnapshot brokenSnapshot(int displayId) {
        return new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, displayId, PHYS_ID, WIRED_ID,
                false, false, false, false, 0, false, true, true);
    }

    @Test
    public void wirelessDisconnectWithHealthyWiredWorkspaceDoesNotRecover() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);

        var d1 = r.evaluate(12_500L, healthySnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.NONE, d1.action());
        assertEquals(DexWorkspaceRecovery.State.WATCHING, d1.state());
        assertEquals(0, r.recoveryCount);

        // Even later in the watch window, healthy workspace stays untouched.
        var d2 = r.evaluate(20_000L, healthySnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.NONE, d2.action());
        assertEquals(0, r.recoveryCount);
    }

    @Test
    public void wirelessDisconnectLosingDeskAndLauncherDebouncesThenRecovers() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);

        // Still settling (<2s)
        var settling = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, r.isTopologyStable(11_000L),
                false, false, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP,
                r.evaluate(11_000L, brokenSnapshot(3), settling).action());

        // Stable topology -> starts debounce
        var dStart = r.evaluate(12_500L, brokenSnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE, dStart.action());
        assertEquals(DexWorkspaceRecovery.State.DEBOUNCING, dStart.state());

        // Before 2.5s debounce expires -> still debouncing
        var dMid = r.evaluate(14_500L, brokenSnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE, dMid.action());
        assertEquals(0, r.recoveryCount);

        // After 2.5s -> triggers exactly one recovery
        var dRecover = r.evaluate(15_100L, brokenSnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER, dRecover.action());
        assertEquals(1, r.recoveryCount);
    }

    @Test
    public void blackScreenWithUnchangedPhysicalTimingRecoversButWeakSignalsIgnored() {
        var r = new DexWorkspaceRecovery();
        // Establish previously healthy wired workspace with 2 visible tasks.
        r.evaluate(5_000L, healthySnapshot(3), healthyGates());
        assertTrue(r.sawHealthyWorkspace);

        // Focus null alone with launcher visible -> NOT a fault.
        var focusNullOnly = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, 3, PHYS_ID, WIRED_ID,
                true, true, true, true, 2, false, true, true);
        assertEquals(DexWorkspaceRecovery.Action.NONE,
                r.evaluate(6_000L, focusNullOnly, healthyGates()).action());

        // Empty workspace with launcher still visible -> NOT a fault.
        var emptyWorkspace = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, 3, PHYS_ID, WIRED_ID,
                true, true, true, true, 0, false, true, true);
        assertEquals(DexWorkspaceRecovery.Action.NONE,
                r.evaluate(7_000L, emptyWorkspace, healthyGates()).action());

        // Missing launcher + evacuated tasks while Qualcomm/SF timing stays healthy -> recovers after debounce.
        var evacuated = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, 3, PHYS_ID, WIRED_ID,
                true, true, false, false, 0, false, true, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(10_000L, evacuated, healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(12_600L, evacuated, healthyGates()).action());
        assertEquals(1, r.recoveryCount);

        // Unhealthy physical timing must NOT trigger workspace recovery.
        var badTiming = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, 3, PHYS_ID, WIRED_ID,
                false, false, false, false, 0, false, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP,
                r.evaluate(50_000L, badTiming, healthyGates()).action());
    }

    @Test
    public void logicalDisplayIdChangeWithSameStableIdentityStaysConsistent() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(3), healthyGates()).action());

        // Logical ID flips from 3 -> 7 for the same stable identity; resets settle/debounce without duplicating recovery.
        r.onTopologyChanged(13_000L, WIRED_ID, false);
        assertTrue(r.isWatching(14_000L));
        assertFalse(r.isTopologyStable(14_000L));

        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(15_500L, brokenSnapshot(7), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(18_100L, brokenSnapshot(7), healthyGates()).action());
        assertEquals(1, r.recoveryCount);
    }

    @Test
    public void duplicateTopologyEventsDoNotTriggerSecondRecovery() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(3), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(15_100L, brokenSnapshot(3), healthyGates()).action());
        assertEquals(1, r.recoveryCount);

        // Duplicate disconnect event arrives right after recovery -> must skip due to cooldown & incident key.
        r.onTopologyChanged(16_000L, WIRED_ID, true);
        var dDup = r.evaluate(18_500L, brokenSnapshot(3), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.SKIP, dDup.action());
        assertEquals(DexWorkspaceRecovery.State.COOLDOWN, dDup.state());
        assertEquals(1, r.recoveryCount);
    }

    @Test
    public void failedRecoveryEnforcesThirtySecondCooldown() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(3), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(15_100L, brokenSnapshot(3), healthyGates()).action());
        r.recordRecoveryResult(16_000L, false, "Reconnect timeout");
        assertEquals(DexWorkspaceRecovery.State.COOLDOWN, r.state);
        assertTrue(r.inCooldown(45_999L));
        assertFalse(r.inCooldown(46_000L));

        // During cooldown even a new wireless disconnect event does not loop.
        r.onTopologyChanged(25_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP,
                r.evaluate(30_000L, brokenSnapshot(3), healthyGates()).action());
        assertEquals(1, r.recoveryCount);
    }

    @Test
    public void conflictsWithTrialRollbackAutoApplyMultipleDisplaysAndUnlockOffAreSkipped() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);

        // Trial pending
        var trial = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, true, false, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(13_000L, brokenSnapshot(3), trial).action());

        // Rollback or recovering
        var rollback = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, true, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(13_000L, brokenSnapshot(3), rollback).action());

        // Recent user / AutoApply mode action
        r.onUserOrAutoApplyModeAction(12_000L);
        assertTrue(r.isRecentModeAction(15_000L));
        var recent = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, false, false, r.isRecentModeAction(15_000L), true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(15_000L, brokenSnapshot(3), recent).action());

        // Multiple external displays still connected
        var multiExt = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 2, true, true, false, false, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(25_000L, brokenSnapshot(3), multiExt).action());

        // Foreign pacesetter conflict
        var foreignPacing = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, false, false, false, true, true, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(25_000L, brokenSnapshot(3), foreignPacing).action());

        // Samsung Resolution Unlock explicitly off -> must NOT auto-enable
        var unlockOff = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, false, false, false, false, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(25_000L, brokenSnapshot(3), unlockOff).action());
    }

    @Test
    public void deviceWithoutQualcommHalSkipsSafely() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        var noQualcomm = new DexWorkspaceRecovery.SafetyGates(
                false, true, 1, 1, true, true, false, false, false, false, true, false, false);
        var d = r.evaluate(13_000L, brokenSnapshot(3), noQualcomm);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, d.action());
        assertEquals("Qualcomm HAL unavailable", d.reason());
        assertEquals(0, r.recoveryCount);
    }

    @Test
    public void parsesHealthyAndBrokenDumpsysOutputs() {
        String healthyActivity =
                "Display #0 (activities from top to bottom):\n"
                        + "  Task{111 visible=true}\n"
                        + "Display #3 (activities from top to bottom):\n"
                        + "  Task{222 type=desk mVisible=true}\n"
                        + "    DeskRootTask\n"
                        + "    com.sec.android.app.desktoplauncher/.SecondaryLauncher\n"
                        + "  Task{333 visible=true}\n";
        String healthyWindow =
                "  Display #3 mDisplayId=3\n"
                        + "    mCurrentFocus=Window{abc com.sec.android.app.desktoplauncher/SecondaryLauncher}\n";

        var healthy = DexWorkspaceRecovery.parseDumps(healthyActivity, healthyWindow, 3, PHYS_ID, WIRED_ID, true, true);
        assertTrue(healthy.dumpAvailable());
        assertTrue(healthy.hasDeskRootTask());
        assertTrue(healthy.deskVisible());
        assertTrue(healthy.hasSecondaryLauncher());
        assertTrue(healthy.secondaryLauncherVisible());
        assertEquals(2, healthy.visibleDesktopTasks());
        assertTrue(healthy.hasFocusedWindowOnDisplay());

        String brokenActivity =
                "Display #0 (activities from top to bottom):\n"
                        + "  Task{333 visible=true}\n"
                        + "Display #3 (activities from top to bottom):\n"
                        + "  Task{444 type=standard mVisible=false}\n";
        String brokenWindow =
                "  Display #3 mDisplayId=3\n"
                        + "    mCurrentFocus=null\n";

        var broken = DexWorkspaceRecovery.parseDumps(brokenActivity, brokenWindow, 3, PHYS_ID, WIRED_ID, true, true);
        assertTrue(broken.dumpAvailable());
        assertFalse(broken.hasDeskRootTask());
        assertFalse(broken.hasSecondaryLauncher());
        assertEquals(0, broken.visibleDesktopTasks());
        assertFalse(broken.hasFocusedWindowOnDisplay());

        var empty = DexWorkspaceRecovery.parseDumps("", "", 3, PHYS_ID, WIRED_ID, true, true);
        assertFalse(empty.dumpAvailable());
    }
}
