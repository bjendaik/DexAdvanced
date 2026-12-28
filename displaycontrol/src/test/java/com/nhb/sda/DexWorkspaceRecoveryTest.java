package com.nhb.sda;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class DexWorkspaceRecoveryTest {
    private static final String WIRED_ID = "edid:AOC-Q27G40ZE";
    private static final String PHYS_ID = "4613343051347587589";

    private static DexWorkspaceRecovery.SafetyGates healthyGates() {
        return new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true,
                false, false, false, false, false,
                true, false, true);
    }

    private static DexWorkspaceRecovery.WorkspaceSnapshot healthySnapshot(int displayId) {
        return new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, displayId, PHYS_ID, WIRED_ID,
                true, true, false, false, true, true, 2, 0, true, true, true);
    }

    private static DexWorkspaceRecovery.WorkspaceSnapshot brokenSnapshot(int displayId) {
        return new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, displayId, PHYS_ID, WIRED_ID,
                false, false, false, false, false, false, 0, 2, false, true, true);
    }

    // --- Intermediate mode selection ---

    @Test
    public void selects60HzIntermediateFor100HzAnd120Hz() {
        var available = List.of(
                new ModeSpec(2560, 1440, 120.0f),
                new ModeSpec(2560, 1440, 100.0f),
                new ModeSpec(2560, 1440, 60.0f),
                new ModeSpec(2560, 1440, 50.0f),
                new ModeSpec(1920, 1080, 60.0f)
        );
        var inter100 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 100.0f), available);
        assertNotNull(inter100);
        assertEquals(2560, inter100.width());
        assertEquals(1440, inter100.height());
        assertEquals(60.0f, inter100.hz(), 0.01f);

        var inter120 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 120.0f), available);
        assertNotNull(inter120);
        assertEquals(60.0f, inter120.hz(), 0.01f);
    }

    @Test
    public void selects50HzOr30HzWhenCurrentIs60Hz() {
        var with50 = List.of(
                new ModeSpec(2560, 1440, 60.0f),
                new ModeSpec(2560, 1440, 59.94f),
                new ModeSpec(2560, 1440, 50.0f),
                new ModeSpec(2560, 1440, 30.0f)
        );
        var inter50 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 60.0f), with50);
        assertNotNull(inter50);
        assertEquals(50.0f, inter50.hz(), 0.01f);

        var with30Only = List.of(
                new ModeSpec(2560, 1440, 60.0f),
                new ModeSpec(2560, 1440, 30.0f),
                new ModeSpec(1920, 1080, 50.0f)
        );
        var inter30 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 60.0f), with30Only);
        assertNotNull(inter30);
        assertEquals(30.0f, inter30.hz(), 0.01f);
    }

    @Test
    public void handles5994HzAndFloatTolerance() {
        var available = List.of(
                new ModeSpec(2560, 1440, 100.0f),
                new ModeSpec(2560, 1440, 60.000004f),
                new ModeSpec(2560, 1440, 59.94f),
                new ModeSpec(2560, 1440, 50.0f)
        );
        // 100 Hz -> picks 60.000004 (closest to 60.0)
        var from100 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 100.0f), available);
        assertNotNull(from100);
        assertEquals(60.000004f, from100.hz(), 0.001f);

        // 59.94 Hz belongs to 60 Hz class -> skips 60.000004, picks 50 Hz
        var from5994 = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 59.94f), available);
        assertNotNull(from5994);
        assertEquals(50.0f, from5994.hz(), 0.01f);

        // 60.000004 Hz belongs to 60 Hz class -> skips 59.94, picks 50 Hz
        var from60Float = DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 60.000004f), available);
        assertNotNull(from60Float);
        assertEquals(50.0f, from60Float.hz(), 0.01f);
    }

    @Test
    public void returnsNullWhenNoValidSameResolutionIntermediateExists() {
        var only60Class = List.of(
                new ModeSpec(2560, 1440, 60.0f),
                new ModeSpec(2560, 1440, 59.94f),
                new ModeSpec(1920, 1080, 50.0f)
        );
        assertNull(DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 60.0f), only60Class));

        var only100 = List.of(new ModeSpec(2560, 1440, 100.0f));
        assertNull(DexWorkspaceRecovery.selectIntermediateMode(new ModeSpec(2560, 1440, 100.0f), only100));
    }

    // --- Two-stage state machine & anti-loop ---

    @Test
    public void wirelessDisconnectWithHealthyWiredWorkspaceDoesNotRecover() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);

        var d1 = r.evaluate(12_500L, healthySnapshot(125), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.NONE, d1.action());
        assertEquals(DexWorkspaceRecovery.Stage.WATCHING, d1.stage());
        assertEquals(0, r.recoveryCount);
    }

    @Test
    public void logicalDisplayIdChangeBetweenStagesDoesNotTriggerNewIncident() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(125), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(15_100L, brokenSnapshot(125), healthyGates()).action());
        String firstIncident = r.incidentId;
        r.beginTwoStage(new ModeSpec(2560, 1440, 100.0f), new ModeSpec(2560, 1440, 60.0f));

        // Internal reconnect flips logical Display ID 125 -> 132 while recoveryActive is true.
        r.onTopologyChanged(17_000L, WIRED_ID, true);
        assertEquals(firstIncident, r.incidentId);
        assertTrue(r.isRecoveryActive());
        assertEquals(DexWorkspaceRecovery.Action.NONE,
                r.evaluate(17_500L, brokenSnapshot(132), healthyGates()).action());

        r.finishTwoStage(20_000L, DexWorkspaceRecovery.Stage.COMPLETED,
                true, true, true, true, new ModeSpec(2560, 1440, 100.0f), "Recovered", "");
        assertFalse(r.isRecoveryActive());
        assertEquals(1, r.recoveryCount);
        // Immediate post-recovery reconnect event inside grace window is suppressed.
        assertTrue(r.isTopologySuppressed(22_000L));
        r.onTopologyChanged(22_000L, WIRED_ID, true);
        assertEquals(firstIncident, r.incidentId);
    }

    @Test
    public void workspaceRecoveredWithoutOriginalModeIsMarkedPartial() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(125), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(15_100L, brokenSnapshot(125), healthyGates()).action());
        r.beginTwoStage(new ModeSpec(2560, 1440, 100.0f), new ModeSpec(2560, 1440, 60.0f));

        r.finishTwoStage(20_000L, DexWorkspaceRecovery.Stage.PARTIAL,
                true, true, false, false, new ModeSpec(2560, 1440, 60.0f),
                "Workspace recovered at 60 Hz", "Could not restore 100 Hz");

        assertEquals(DexWorkspaceRecovery.Stage.PARTIAL, r.stage);
        assertTrue(r.workspaceRecovered);
        assertFalse(r.originalModeRestored);
        assertFalse(r.pacesetterRestored);
        assertEquals("2560x1440@60.0", r.currentMode);
        assertEquals("2560x1440@100.0", r.originalMode);
    }

    @Test
    public void originalModeRestoredWithBrokenWorkspaceIsMarkedFailedAndDoesNotLoop() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.DEBOUNCE,
                r.evaluate(12_500L, brokenSnapshot(125), healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.RECOVER,
                r.evaluate(15_100L, brokenSnapshot(125), healthyGates()).action());
        r.beginTwoStage(new ModeSpec(2560, 1440, 100.0f), new ModeSpec(2560, 1440, 60.0f));

        r.finishTwoStage(20_000L, DexWorkspaceRecovery.Stage.FAILED,
                false, false, true, true, new ModeSpec(2560, 1440, 100.0f),
                "Workspace still broken", "Workspace unhealthy after restore");
        assertEquals(DexWorkspaceRecovery.Stage.FAILED, r.stage);
        assertFalse(r.workspaceRecovered);
        assertTrue(r.originalModeRestored);
        assertTrue(r.inCooldown(49_999L));
        assertFalse(r.inCooldown(50_000L));

        // Even AFTER cooldown expires, the same unresolved incident must NOT reset continuously.
        var afterCooldown = r.evaluate(55_000L, brokenSnapshot(125), healthyGates());
        assertEquals(DexWorkspaceRecovery.Action.SKIP, afterCooldown.action());
        assertEquals(1, r.recoveryCount);
    }

    @Test
    public void conflictsWithTrialRollbackAutoApplyOtaAndMissingQualcommAreSkipped() {
        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);

        // Trial pending
        var trial = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, true, false, false, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(13_000L, brokenSnapshot(125), trial).action());

        // Rollback or recovering
        var rollback = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, true, false, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(13_000L, brokenSnapshot(125), rollback).action());

        // OTA / package change pending
        var ota = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, false, true, false, false, true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(13_000L, brokenSnapshot(125), ota).action());

        // Recent AutoApply / user mode change
        r.onUserOrAutoApplyModeAction(12_000L);
        var recent = new DexWorkspaceRecovery.SafetyGates(
                true, true, 1, 1, true, true, false, false, false, false,
                r.isRecentModeAction(15_000L), true, false, true);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, r.evaluate(15_000L, brokenSnapshot(125), recent).action());

        // Exynos / no Qualcomm HAL
        var noQualcomm = new DexWorkspaceRecovery.SafetyGates(
                false, true, 1, 1, true, true, false, false, false, false, false, true, false, false);
        var dNoQ = r.evaluate(25_000L, brokenSnapshot(125), noQualcomm);
        assertEquals(DexWorkspaceRecovery.Action.SKIP, dNoQ.action());
        assertEquals("Qualcomm HAL unavailable", dNoQ.reason());
        assertEquals(0, r.recoveryCount);

        // releaseForPackageChange unlocks cleanly
        r.beginTwoStage(new ModeSpec(2560, 1440, 100.0f), new ModeSpec(2560, 1440, 60.0f));
        assertTrue(r.isRecoveryActive());
        r.releaseForPackageChange(30_000L);
        assertFalse(r.isRecoveryActive());
    }

    // --- One UI 9 dumpsys parser ---

    @Test
    public void parsesActualOneUi9DumpsysFormat() {
        String activityDump =
                "Display #0 (activities from top to bottom):\n"
                        + "  Task{111 #1 type=home visible=true}\n"
                        + "    com.sec.android.app.launcher/.LauncherActivity\n"
                        + "  Task{112 #2 type=standard visible=true}\n"
                        + "Display #125 (activities from top to bottom):\n"
                        + "  Task{aaa #55809 name=Desk type=undefined mode=freeform visible=true}\n"
                        + "    Task{bbb #55810 name=MinimizedDesk_55809 mode=freeform visible=false}\n"
                        + "    Task{ccc #55811 com.sec.android.app.desktoplauncher/.SecondaryLauncher visible=true}\n"
                        + "    Task{ddd #55812 com.example.notes mode=freeform visible=true}\n";
        String windowDump =
                "Display: mDisplayId=125 (organized)\n"
                        + "  mCurrentFocus=null\n"
                        + "  mFocusedApp=null\n";

        var healthy = DexWorkspaceRecovery.parseDumps(
                activityDump, true, windowDump, true, 125, PHYS_ID, WIRED_ID, true, true);
        assertTrue(healthy.dumpAvailable());
        assertFalse(healthy.dumpTruncated());
        assertTrue(healthy.hasDeskRootTask());
        assertTrue(healthy.deskVisible());
        assertTrue(healthy.hasMinimizedDesk());
        assertFalse(healthy.minimizedDeskVisible());
        assertTrue(healthy.hasSecondaryLauncher());
        assertTrue(healthy.secondaryLauncherVisible());
        // Desk root, MinimizedDesk, and SecondaryLauncher are NOT counted as user apps; only Task #55812 is.
        assertEquals(1, healthy.visibleAppTasks());
        assertEquals(1, healthy.display0VisibleAppTasks());
        assertFalse(healthy.hasFocusedWindowOnDisplay());
        assertTrue(healthy.isWorkspaceHealthy());

        // Ordinary freeform task alone must NOT be misclassified as Desk root task.
        String freeformOnly =
                "Display #125 (activities from top to bottom):\n"
                        + "  Task{eee #55900 type=standard mode=freeform visible=true}\n"
                        + "  Task{fff #55901 name=MinimizedDesk_55809 visible=false}\n";
        var notDesk = DexWorkspaceRecovery.parseDumps(
                freeformOnly, true, windowDump, true, 125, PHYS_ID, WIRED_ID, true, true);
        assertTrue(notDesk.dumpAvailable());
        assertFalse(notDesk.hasDeskRootTask());
        assertTrue(notDesk.hasMinimizedDesk());
        assertFalse(notDesk.hasSecondaryLauncher());
        assertEquals(1, notDesk.visibleAppTasks());
        assertFalse(notDesk.isWorkspaceHealthy());
    }

    @Test
    public void incompleteOrTruncatedDumpIsNeverTreatedAsBlackScreen() {
        String validSection = "Display #125 (activities from top to bottom):\n  Task{a #1 visible=false}\n";
        var truncated = DexWorkspaceRecovery.parseDumps(
                validSection, false, "", true, 125, PHYS_ID, WIRED_ID, true, true);
        assertFalse(truncated.dumpAvailable());
        assertTrue(truncated.dumpTruncated());

        var missingDisplay = DexWorkspaceRecovery.parseDumps(
                "Display #0 (activities from top to bottom):\n  Task{a #1 visible=true}\n",
                true, "", true, 125, PHYS_ID, WIRED_ID, true, true);
        assertFalse(missingDisplay.dumpAvailable());

        var r = new DexWorkspaceRecovery();
        r.onTopologyChanged(10_000L, WIRED_ID, true);
        assertEquals(DexWorkspaceRecovery.Action.NONE, r.evaluate(13_000L, truncated, healthyGates()).action());
        assertEquals(DexWorkspaceRecovery.Action.NONE, r.evaluate(13_500L, missingDisplay, healthyGates()).action());
        assertEquals(0, r.recoveryCount);
    }

    @Test
    public void parsesOneUi9FocusedWindowCorrectly() {
        String focusedWindow =
                "Display: mDisplayId=0 (organized)\n"
                        + "  mCurrentFocus=null\n"
                        + "Display: mDisplayId=125 (organized)\n"
                        + "  mCurrentFocus=Window{abc u0 com.example.notes}\n"
                        + "  mFocusedApp=ActivityRecord{def u0 com.example.notes}\n";
        assertFalse(DexWorkspaceRecovery.parseFocusOnDisplay(focusedWindow, 0));
        assertTrue(DexWorkspaceRecovery.parseFocusOnDisplay(focusedWindow, 125));
    }

    @Test
    public void parsesAsteriskTaskPrefixDeduplicatesIdsAndStopsAtTrailingHeaders() {
        String activityDump =
                "Display #125 (activities from top to bottom):\n"
                        + "  * Task{aaa #55809 name=Desk type=undefined mode=freeform visible=true}\n"
                        + "    * Task{ccc #55811 com.sec.android.app.desktoplauncher/.SecondaryLauncher visible=true}\n"
                        + "    * Task{ddd #101 com.example.one mode=freeform visible=true}\n"
                        + "    * Task{eee #101 com.example.one mode=freeform visible=true}\n"
                        + "    * Task{fff #102 com.example.two mode=freeform visible=true}\n"
                        + "ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents):\n"
                        + "  * Task{ggg #999 com.example.unrelated mode=freeform visible=true}\n";
        var snap = DexWorkspaceRecovery.parseDumps(
                activityDump, true, "", true, 125, PHYS_ID, WIRED_ID, true, true);
        assertTrue(snap.dumpAvailable());
        assertTrue(snap.hasDeskRootTask());
        assertTrue(snap.hasSecondaryLauncher());
        assertTrue(snap.secondaryLauncherVisible());
        assertTrue(snap.isWorkspaceHealthy());
        // Duplicate task #101 counted once, and trailing recents section #999 ignored.
        assertEquals(2, snap.visibleAppTasks());
        assertEquals(java.util.Set.of(101, 102), snap.visibleAppTaskIds());
    }

    @Test
    public void evaluatesAppRecoveryStatusesFromLatestBaseline() {
        var r = new DexWorkspaceRecovery();
        // First healthy snapshot had 3 apps.
        var threeApps = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, 125, PHYS_ID, WIRED_ID, true, true, false, false, true, true,
                3, 0, true, true, true, java.util.Set.of(1, 2, 3));
        r.evaluate(1_000L, threeApps, healthyGates());
        assertEquals(3, r.baselineAppCount);

        // User closed app 3 before fault: latest baseline must shrink to [1, 2] (not max-ever 3).
        var twoApps = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, 125, PHYS_ID, WIRED_ID, true, true, false, false, true, true,
                2, 0, true, true, true, java.util.Set.of(1, 2));
        r.evaluate(2_000L, twoApps, healthyGates());
        assertEquals(2, r.baselineAppCount);
        assertEquals(java.util.Set.of(1, 2), r.baselineAppTaskIds);

        // Only 1 of 2 recovered -> PARTIAL
        var partial = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, 125, PHYS_ID, WIRED_ID, true, true, false, false, true, true,
                1, 0, true, true, true, java.util.Set.of(1));
        assertEquals(DexWorkspaceRecovery.AppRecoveryStatus.PARTIAL, r.evaluateAppRecovery(partial));
        assertEquals(1, r.recoveredAppCount);

        // All 2 recovered -> ALL
        assertEquals(DexWorkspaceRecovery.AppRecoveryStatus.ALL, r.evaluateAppRecovery(twoApps));
        assertEquals(2, r.recoveredAppCount);

        // Truncated dump -> UNVERIFIED
        var truncated = new DexWorkspaceRecovery.WorkspaceSnapshot(
                false, true, 125, PHYS_ID, WIRED_ID, false, false, false, false, false, false,
                0, 0, false, true, true, java.util.Set.of());
        assertEquals(DexWorkspaceRecovery.AppRecoveryStatus.UNVERIFIED, r.evaluateAppRecovery(truncated));

        // Empty baseline -> EMPTY_BASELINE
        var empty = new DexWorkspaceRecovery();
        var zeroApps = new DexWorkspaceRecovery.WorkspaceSnapshot(
                true, false, 125, PHYS_ID, WIRED_ID, true, true, false, false, true, true,
                0, 0, true, true, true, java.util.Set.of());
        empty.evaluate(1_000L, zeroApps, healthyGates());
        assertEquals(DexWorkspaceRecovery.AppRecoveryStatus.EMPTY_BASELINE, empty.evaluateAppRecovery(zeroApps));
    }
}
