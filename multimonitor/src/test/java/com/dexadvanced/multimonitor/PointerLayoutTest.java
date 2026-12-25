package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public final class PointerLayoutTest {
    private final PointerLayout.Tile primary = new PointerLayout.Tile(0, 0, 0, 100, 100);
    private final PointerLayout.Tile right = new PointerLayout.Tile(7, 100, 0, 100, 100);
    private final PointerLayout.Tile bottom = new PointerLayout.Tile(9, 0, 100, 100, 100);

    @Test public void thirdMonitorSnapsToClosestFreeEdge() {
        var moved = bottom.at(-96, 8);
        assertEquals(bottom.at(-100, 8), PointerLayout.snap(moved, List.of(primary, right, bottom)));
    }

    @Test public void movingPrimaryUsesAnotherDisplayAsNeighbor() {
        var moved = primary.at(200, 10);
        assertEquals(primary.at(200, 10), PointerLayout.snap(moved, List.of(primary, right, bottom)));
    }

    @Test public void occupiedEdgeLeadsToAnUnobstructedPlacement() {
        var moved = bottom.at(98, -3);
        var snapped = PointerLayout.snap(moved, List.of(primary, right, bottom));
        assertEquals(bottom.at(98, -100), snapped);
    }

    @Test public void readbackMayTranslateAllDisplaysButCannotMoveOneIndependently() {
        var expected = Map.of(0, primary, 7, right, 9, bottom);
        var translated = Map.of(0, primary.at(40, -20), 7, right.at(140, -20), 9, bottom.at(40, 80));
        assertTrue(PointerLayout.sameArrangement(expected, translated, 0));
        assertFalse(PointerLayout.sameArrangement(expected,
                Map.of(0, primary.at(40, -20), 7, right.at(141, 0), 9, bottom.at(40, 80)), 0));
    }

    @Test public void restoresSavedPlacementWhenAndroidAssignsDifferentDisplayIds() {
        var wired = new MiracastPlatform.Screen(38, "local:123", "Monitor", 2, 38, 1920, 1080, 160, 60, 2, 2, 0);
        var wifi = new MiracastPlatform.Screen(40, "wifi:desktop:02:AA:BB:CC:DD:01", "TV", 3, 40, 1920, 1080, 160, 60, 2, 2, 0);
        String wiredIdentity = PointerLayout.stableIdentity(wired);
        String wirelessIdentity = PointerLayout.stableIdentity(wifi);
        assertEquals("wifi:02:aa:bb:cc:dd:01", wirelessIdentity);
        var displays = Map.of(wiredIdentity, new PointerLayout.Tile(38, 0, 0, 1920, 1080),
                wirelessIdentity, new PointerLayout.Tile(40, 1920, 0, 1280, 720));
        var saved = Map.of("local:123", new PointerLayoutStore.Position(0, 0),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(-1280, 90));
        assertEquals(new PointerLayout.Tile(40, -1280, 90, 1280, 720),
                PointerLayout.restorePositions(displays, saved).get(40));
    }

    @Test public void refreshPreparesIndependentActiveDisplaysAcrossDexGroups() {
        var wired = new MiracastPlatform.Screen(7, "local:test", "Monitor", 2, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var wifi = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 2, 0, 0);
        var mirror = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var otherGroup = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 2, 3, 0);
        var inactive = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 1, 0, 0);
        assertTrue(PointerLayout.initializable(wifi, List.of(wired, wifi)));
        assertFalse(PointerLayout.initializable(mirror, List.of(wired, mirror)));
        assertTrue(PointerLayout.initializable(otherGroup, List.of(wired, otherGroup)));
        assertFalse(PointerLayout.initializable(inactive, List.of(wired, inactive)));
    }

    @Test public void keepsExistingTopologyMembersAndDoesNotAddVirtualDisplays() {
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1200, 2400, 320, 60, 2, 0, 0);
        var wired = new MiracastPlatform.Screen(7, "local:hdmi", "Monitor", 2, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var virtual = new MiracastPlatform.Screen(9, "virtual:public", "Desktop", 5, 9, 1920, 1080, 160, 60, 2, 0, 0);
        var privateDisplay = new MiracastPlatform.Screen(10, "virtual:private", "Private", 5, 10, 1920, 1080, 160, 60, 2, 0, 4);
        var observed = Map.of(0, phone, 7, wired, 9, virtual, 10, privateDisplay);
        assertEquals(java.util.Set.of(0, 7), PointerLayout.membership(Map.of(0, primary, 7, right), observed).keySet());
        assertEquals(java.util.Set.of(7), PointerLayout.membership(Map.of(7, right), observed).keySet());
        var existing = Map.of(7, right, 9, bottom);
        assertEquals(existing, PointerLayout.membership(existing, observed));
        assertTrue(PointerLayout.membership(Map.of(), Map.of(0, phone)).isEmpty());
    }

    @Test public void recognizesFirmwareThatOwnsTopologyGeometry() {
        assertTrue(MiracastPlatform.isGeometryRestriction(new IllegalArgumentException(
                "Newly set topology cannot add or remove displays")));
        assertTrue(MiracastPlatform.isGeometryRestriction(new IllegalArgumentException(
                "Newly set topology cannot change a display's density or size")));
        assertFalse(MiracastPlatform.isGeometryRestriction(new IllegalArgumentException("Invalid display offset")));
    }

    @Test public void currentMiracastModeUpdatesDpSizeWithoutMovingItsOrigin() {
        var stale = new PointerLayout.Tile(27, -1280, 0, 1280, 720);
        var screen = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 240, 60, 2, 0, 0);
        assertEquals(stale, PointerLayout.currentSize(stale, screen));
        var newer = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 160, 60, 2, 0, 0);
        assertEquals(new PointerLayout.Tile(27, -1280, 0, 1920, 1080), PointerLayout.currentSize(stale, newer));
    }

    @Test public void rebuildPassesLogicalPixelsAndDensityAndKeepsPrimaryFirst() throws Exception {
        var wired = new MiracastPlatform.Screen(7, "local:hdmi", "Monitor", 2, 7, 2560, 1440, 160, 60, 2, 2, 0);
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2340, 420, 60, 2, 0, 0);
        var source = new DensityTopology();
        source.root = new DensityNode(9, 1920, 1080, 240);
        var rebuilt = (DensityTopology) PointerLayout.rebuildTopology(source, Map.of(0, primary, 7, right, 9, bottom),
                Map.of(0, phone, 7, wired), 7);
        assertEquals(new DensityNode(7, 2560, 1440, 160), rebuilt.added.get(0));
        assertTrue(rebuilt.added.contains(new DensityNode(0, 1080, 2340, 420)));
        assertTrue(rebuilt.added.contains(source.root));
    }

    @Test public void rebuildRetainsDpOverloadOnOlderFirmware() throws Exception {
        var rebuilt = (LegacyTopology) PointerLayout.rebuildTopology(new LegacyTopology(),
                Map.of(0, primary, 7, right), Map.of(), 7);
        assertEquals(List.of(7, 0), rebuilt.ids);
        assertEquals(List.of(right.width(), right.height(), primary.width(), primary.height()), rebuilt.dimensions);
    }

    public static final class DensityTopology {
        final List<DensityNode> added = new ArrayList<>();
        DensityNode root;

        public DensityNode getRoot() { return root; }

        public void addDisplay(int id, int width, int height, int dpi) {
            added.add(new DensityNode(id, width, height, dpi));
        }
    }

    public record DensityNode(int id, int width, int height, int dpi) {
        public int getDisplayId() { return id; }
        public int getLogicalWidth() { return width; }
        public int getLogicalHeight() { return height; }
        public int getLogicalDensity() { return dpi; }
        public List<DensityNode> getChildren() { return List.of(); }
    }

    @Test public void disconnectedDisplayDoesNotRequireRestoreWhenOnlyThePhoneRemainsInTopology() throws Exception {
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2400, 320, 60, 2, 0, 0);
        var backend = new FakeBackend(List.of(phone), topology());
        assertEquals(PointerLayout.RecoveryState.DETACHED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertFalse(backend.writeCalled);
    }

    @Test public void replacementDisplayIsNeverMovedEvenWhenAndroidReusesItsId() throws Exception {
        var backend = new FakeBackend(List.of(phone(), wired("local:replacement", 160)), topology(7, 240));
        assertEquals(PointerLayout.RecoveryState.DETACHED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertFalse(backend.writeCalled);
    }

    @Test public void ownedPlacementIsRestoredWithoutRevertingResolutionOrDpi() throws Exception {
        var backend = new FakeBackend(List.of(phone(), wired("local:hdmi", 240)), topology(7, 240, 1280, 720));
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertTrue(backend.writeCalled);
        var restored = backend.topology.root.children.get(0);
        assertEquals(0f, restored.offset, 0.1f);
        assertEquals(1280f, restored.width, 0.1f);
        assertEquals(720f, restored.height, 0.1f);
    }

    @Test public void phoneSizeChangePreservesItsNewEdgeWhileRestoringTheOwnedVerticalOffset() throws Exception {
        var resizedPhone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2400, 240, 60, 2, 0, 0);
        var topology = new TopologyTree(0, new TopologyNode(0, 720, 1600, 0, 0,
                List.of(new TopologyNode(7, 1920, 1080, 240, 2, List.of()))));
        var backend = new FakeBackend(List.of(resizedPhone, wired("local:hdmi", 160)), topology);
        assertTrue(PointerLayout.recoverOwned(backend, wiredOwnership(null)).complete());
        assertTrue(backend.writeCalled);
        assertEquals(720f, backend.topology.root.width, 0.1f);
        assertEquals(0f, backend.topology.root.children.get(0).offset, 0.1f);
    }

    @Test public void idleUninstallDoesNotNeedFirmwareTopologyIfThereIsNoJournal() throws Exception {
        var backend = new FakeBackend(List.of(phone()), null);
        backend.throwOnRead = true;
        assertTrue(PointerLayout.recoverOwned(backend, null).complete());
        assertFalse(backend.writeCalled);
    }

    @Test public void unreadableFirmwareTopologyDoesNotClearAJournal() throws Exception {
        var backend = new FakeBackend(List.of(phone()), null);
        backend.throwOnRead = true;
        try {
            PointerLayout.recoverOwned(backend, wiredOwnership(null));
            fail("The journal cannot be retired without native topology");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("Cannot read pointer topology"));
            assertTrue(expected.getMessage().contains("state=2"));
            assertFalse(backend.writeCalled);
        }
    }

    @Test public void alreadyRestoredAndSupersededLayoutsAreNotWritten() throws Exception {
        var screens = List.of(phone(), wired("local:hdmi", 160));
        var restored = new FakeBackend(screens, topology(7, 0));
        var superseded = new FakeBackend(screens, topology(7, 360));
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(restored, wiredOwnership(null)).state());
        assertEquals(PointerLayout.RecoveryState.SUPERSEDED, PointerLayout.recoverOwned(superseded, wiredOwnership(null)).state());
        assertFalse(restored.writeCalled);
        assertFalse(superseded.writeCalled);
    }

    @Test public void connectedScreenOutsidePointerTopologyIsAlreadyDetached() throws Exception {
        var backend = new FakeBackend(List.of(phone(), wired("local:hdmi", 160)), topology());
        assertEquals(PointerLayout.RecoveryState.DETACHED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertFalse(backend.writeCalled);
    }

    @Test public void aTopologyChangeBetweenReadsPreventsRetiringTheJournal() throws Exception {
        var backend = new FakeBackend(List.of(phone(), wired("local:hdmi", 160)), topology());
        backend.nextTopology = topology(7, 240);
        var result = PointerLayout.recoverOwned(backend, wiredOwnership(null));
        assertEquals(PointerLayout.RecoveryState.PENDING, result.state());
        assertTrue(result.detail().contains("changed during verification"));
        assertFalse(backend.writeCalled);
    }

    @Test public void replacementDuringWriteCannotBeVerifiedByReusedDisplayIdAndGeometry() throws Exception {
        var backend = new FakeBackend(List.of(phone(), wired("local:hdmi", 160)), topology(7, 240));
        backend.screensAfterWrite = List.of(phone(), wired("local:replacement", 160));
        try {
            PointerLayout.recoverOwned(backend, wiredOwnership(null));
            fail("Geometry readback alone must not retire the old display journal");
        } catch (IllegalStateException expected) {
            assertTrue(backend.writeCalled);
        }
    }

    @Test public void sameSideWithUserChangedOffsetDoesNotReturnDisplayToOppositeSide() throws Exception {
        var screens = List.of(phone(), wired("local:hdmi", 160));
        var current = new FakeBackend(screens, topology(7, 360));
        var ownership = new PointerLayout.Ownership(wiredOwnership(null).revision(), Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "local:hdmi", new PointerLayoutStore.Position(-1920f, 240f)), null);
        assertEquals(PointerLayout.RecoveryState.SUPERSEDED, PointerLayout.recoverOwned(current, ownership).state());
        assertFalse(current.writeCalled);
    }

    @Test public void verifiedLegacyDisplayIdChangeKeepsSameOwnership() throws Exception {
        var reconnected = new MiracastPlatform.Screen(11, "local:hdmi", "Monitor", 2, 11,
                1920, 1080, 160, 60, 2, 2, 0);
        var backend = new FakeBackend(List.of(phone(), reconnected), topology(11, 240));
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertEquals(0f, backend.topology.root.children.get(0).offset, 0.1f);
    }

    @Test public void resizingAnIntermediateDisplayDoesNotLoseTheOwnedOffsetOfItsNeighbor() throws Exception {
        var middle = new MiracastPlatform.Screen(7, "local:middle", "Middle", 2, 7, 120, 100, 160, 60, 2, 2, 0);
        var last = new MiracastPlatform.Screen(9, "local:last", "Last", 2, 9, 100, 100, 160, 60, 2, 2, 0);
        var topology = new TopologyTree(0, new TopologyNode(0, 540, 1200, 0, 0, List.of(
                new TopologyNode(7, 120, 100, 0, 2, List.of(new TopologyNode(9, 100, 100, 60, 2, List.of()))))));
        var backend = new FakeBackend(List.of(phone(), middle, last), topology);
        var ownership = new PointerLayout.Ownership(
                "0{0=Tile[id=0, x=0.0, y=0.0, width=540.0, height=1200.0], "
                        + "7=Tile[id=7, x=540.0, y=0.0, width=100.0, height=100.0], "
                        + "9=Tile[id=9, x=640.0, y=60.0, width=100.0, height=100.0]}"
                        + "|0:local:phone:1:0:1080x2400@320/0/0/|7:local:middle:2:7:100x100@160/2/0/"
                        + "|9:local:last:2:9:100x100@160/2/0/",
                Map.of("local:phone", new PointerLayoutStore.Position(0f, 0f),
                        "local:middle", new PointerLayoutStore.Position(540f, 0f),
                        "local:last", new PointerLayoutStore.Position(640f, 30f)), null);
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(backend, ownership).state());
        assertTrue(backend.writeCalled);
        var restored = backend.topology.root.children.get(0);
        assertEquals(120f, restored.width, 0.1f);
        assertEquals(30f, restored.children.get(0).offset, 0.1f);
    }

    @Test public void legacyDexWebJournalDoesNotOwnAReplacementReceiver() throws Exception {
        var previous = new FakeBackend(List.of(phone(), dexWeb(9, "wifi:desktop:02:12:34:56:78:9a",
                "DeX Web 123456789a")), topology(9, 240));
        var ownership = new PointerLayout.Ownership(currentRevisionOf(previous), Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "dexweb:internal", new PointerLayoutStore.Position(540f, 0f)), null);
        var replacement = new FakeBackend(List.of(phone(), dexWeb(9, "wifi:desktop:02:ab:cd:ef:12:34",
                "DeX Web abcdef1234")), topology(9, 240));
        assertEquals(PointerLayout.RecoveryState.DETACHED, PointerLayout.recoverOwned(replacement, ownership).state());
        assertFalse(replacement.writeCalled);
        var sameReceiver = new FakeBackend(List.of(phone(), dexWeb(11, "wifi:02:12:34:56:78:9a",
                "DeX Web 123456789a")), topology(11, 240));
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(sameReceiver, ownership).state());
        assertTrue(sameReceiver.writeCalled);
    }

    @Test public void profileReappliesAfterConfirmedSameIdReconnectAtDefaultWithNewDpi() {
        var phone = new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f);
        var monitor = new PointerLayout.Tile(7, 540f, 240f, 1920f, 1080f);
        var applied = Map.of("phone", phone, "monitor", monitor);
        var original = Map.of("phone", new PointerLayoutStore.Position(0f, 0f),
                "monitor", new PointerLayoutStore.Position(540f, 0f));
        var resizedPhone = new PointerLayout.Tile(0, 0f, 0f, 720f, 1600f);
        var defaults = Map.of("phone", resizedPhone, "monitor", monitor.at(720f, 0f));
        var userLayout = Map.of("phone", resizedPhone, "monitor", monitor.at(720f, 75f));
        assertTrue(PointerLayout.reconnectedAtOriginalOffsets(defaults, applied, original, java.util.Set.of(7)));
        assertFalse(PointerLayout.reconnectedAtOriginalOffsets(defaults, applied, original, java.util.Set.of()));
        assertFalse(PointerLayout.reconnectedAtOriginalOffsets(userLayout, applied, original, java.util.Set.of(7)));
    }

    @Test public void cleanupDoesNotTurnASavedProfileIntoANewJournal() throws Exception {
        assertFalse(PointerLayout.canRestoreProfile(null, false));
        assertFalse(PointerLayout.canRestoreProfile(wiredOwnership(null), true));
        assertFalse(PointerLayout.canRestoreProfile(wiredOwnership("prior"), false));
        assertTrue(PointerLayout.canRestoreProfile(wiredOwnership(null), false));
    }

    @Test public void unreadableIdentityOfAStillPresentTopologyMemberKeepsRecoveryPending() throws Exception {
        var backend = new FakeBackend(List.of(phone()), topology(7, 240));
        var recovery = PointerLayout.recoverOwned(backend, wiredOwnership(null));
        assertEquals(PointerLayout.RecoveryState.PENDING, recovery.state());
        assertTrue(recovery.detail().contains("Unidentified pointer topology member #7"));
        assertTrue(recovery.detail().contains("state=2"));
        assertFalse(backend.writeCalled);
    }

    @Test public void restoresOnlyOwnedOffsetsWhenAnUnrelatedDisplaySharesTheTopology() throws Exception {
        var unrelated = new MiracastPlatform.Screen(12, "local:other", "Other", 2, 12, 100, 100, 160, 60, 2, 2, 0);
        var topology = new TopologyTree(0, new TopologyNode(0, 540, 1200, 0, 0, List.of(
                new TopologyNode(7, 1920, 1080, 240, 2, List.of()),
                new TopologyNode(12, 100, 100, 1090, 2, List.of()))));
        var backend = new FakeBackend(List.of(phone(), wired("local:hdmi", 160), unrelated), topology);
        assertEquals(PointerLayout.RecoveryState.RESTORED, PointerLayout.recoverOwned(backend, wiredOwnership(null)).state());
        assertTrue(backend.writeCalled);
        assertEquals(0f, backend.topology.root.children.get(0).offset, 0.1f);
        assertEquals(1090f, backend.topology.root.children.get(1).offset, 0.1f);
    }

    @Test public void interruptedWriteWithUnrecognizedOwnedOffsetKeepsRecoveryPending() throws Exception {
        var observed = List.of(phone(), wired("local:hdmi", 160));
        var older = new FakeBackend(observed, topology(7, 180));
        var current = new FakeBackend(observed, topology(7, 360));
        var result = PointerLayout.recoverOwned(current, wiredOwnership(currentRevisionOf(older)));
        assertEquals(PointerLayout.RecoveryState.PENDING, result.state());
        assertTrue(result.detail().contains("interrupted"));
        assertFalse(current.writeCalled);
    }

    @Test public void interruptedLegacyWriteCanRestorePriorOwnedPlacement() throws Exception {
        var observed = List.of(phone(), wired("local:hdmi", 160));
        var prior = new FakeBackend(observed, topology(7, 180));
        var ownership = wiredOwnership(currentRevisionOf(prior));
        assertTrue(PointerLayout.recoverOwned(prior, ownership).complete());
        assertTrue(prior.writeCalled);
        assertEquals(0f, prior.topology.root.children.get(0).offset, 0.1f);
    }

    private static PointerLayout.Ownership wiredOwnership(String prior) throws Exception {
        var applied = new FakeBackend(List.of(phone(), wired("local:hdmi", 160)), topology(7, 240));
        return new PointerLayout.Ownership(currentRevisionOf(applied), Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "local:hdmi", new PointerLayoutStore.Position(540f, 0f)), prior);
    }

    private static MiracastPlatform.Screen phone() {
        return new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2400, 320, 60, 2, 0, 0);
    }

    private static MiracastPlatform.Screen wired(String identity, int dpi) {
        return new MiracastPlatform.Screen(7, identity, "Monitor", 2, 7, 1920, 1080, dpi, 60, 2, 2, 0);
    }

    private static MiracastPlatform.Screen dexWeb(int id, String identity, String name) {
        return new MiracastPlatform.Screen(id, identity, name, 3, id, 1920, 1080, 160, 60, 2, 2, 0);
    }

    private static TopologyTree topology() {
        return new TopologyTree(0, new TopologyNode(0, 540f, 1200f, 0, 0, List.of()));
    }

    private static TopologyTree topology(int id, float offset) {
        return topology(id, offset, 1920f, 1080f);
    }

    private static TopologyTree topology(int id, float offset, float width, float height) {
        return new TopologyTree(0, new TopologyNode(0, 540f, 1200f, 0, 0, List.of(
                new TopologyNode(id, width, height, offset, 2, List.of()))));
    }

    @Test public void restoreOwnedRestoresAndVerifiesWhenDisplaysConnected() throws Exception {
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2400, 320, 60, 2, 0, 0);
        var wifi = new MiracastPlatform.Screen(9, "wifi:02:aa:bb:cc:dd:01", "TV", 3, 9, 1920, 1080, 160, 60, 2, 2, 0);
        var currentTopology = new TopologyTree(0, new TopologyNode(0, 540f, 1200f, 0f, 0, List.of(
                new TopologyNode(9, 1920f, 1080f, 300f, 2, List.of())
        )));
        var backend = new FakeBackend(List.of(phone, wifi), currentTopology);
        String currentRevision = currentRevisionOf(backend);
        var ownership = new PointerLayout.Ownership(currentRevision, Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(540f, 0f)
        ), null);
        assertTrue(PointerLayout.recoverOwned(backend, ownership).complete());
        assertTrue(backend.writeCalled);
        assertEquals(0f, backend.topology.root.children.get(0).offset, 0.1f);
    }

    @Test public void restoreOwnedThrowsAndKeepsJournalWhenFirmwareRejectsWrite() throws Exception {
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1080, 2400, 320, 60, 2, 0, 0);
        var wired = new MiracastPlatform.Screen(7, "local:hdmi", "Monitor", 2, 7, 1920, 1080, 160, 60, 2, 2, 0);
        var currentTopology = new TopologyTree(0, new TopologyNode(0, 540f, 1200f, 0f, 0, List.of(
                new TopologyNode(7, 1920f, 1080f, 240f, 2, List.of())
        )));
        var backend = new FakeBackend(List.of(phone, wired), currentTopology);
        backend.writeResult = false;
        String currentRevision = currentRevisionOf(backend);
        var ownership = new PointerLayout.Ownership(currentRevision, Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "local:hdmi", new PointerLayoutStore.Position(540f, 0f)
        ), null);
        try {
            PointerLayout.recoverOwned(backend, ownership);
            fail("Expected IllegalStateException when firmware rejects topology restore");
        } catch (IllegalStateException expected) {
            assertTrue(backend.writeCalled);
        }
    }

    @Test public void phoneOnlyDifferenceAcceptsToggleOnOffAndRejectsExternalSwap() {
        var two = java.util.Set.of("local:hdmi", "wifi:02:aa:bb:cc:dd:01");
        var three = java.util.Set.of("local:phone", "local:hdmi", "wifi:02:aa:bb:cc:dd:01");
        var swapped = java.util.Set.of("local:other", "wifi:02:aa:bb:cc:dd:01");
        assertTrue(PointerLayout.isPhoneOnlyDifference(two, three, "local:phone"));
        assertTrue(PointerLayout.isPhoneOnlyDifference(three, two, "local:phone"));
        assertFalse(PointerLayout.isPhoneOnlyDifference(two, two, "local:phone"));
        assertFalse(PointerLayout.isPhoneOnlyDifference(two, swapped, "local:phone"));
        assertFalse(PointerLayout.isPhoneOnlyDifference(two, three, ""));
    }

    @Test public void topologySignatureTracksPrimaryAndMembershipWithoutCoordinates() throws Exception {
        var phone = phone();
        var wired = wired("local:hdmi", 160);
        var wifi = new MiracastPlatform.Screen(9, "wifi:02:aa:bb:cc:dd:01", "TV", 3, 9, 1920, 1080, 160, 60, 2, 2, 0);
        var twoRight = new TopologyTree(7, new TopologyNode(7, 1920f, 1080f, 0f, 0,
                List.of(new TopologyNode(9, 1920f, 1080f, 0f, 2, List.of()))));
        var twoShifted = new TopologyTree(7, new TopologyNode(7, 1920f, 1080f, 0f, 0,
                List.of(new TopologyNode(9, 1920f, 1080f, 240f, 2, List.of()))));
        var threePhonePrimary = new TopologyTree(0, new TopologyNode(0, 540f, 1200f, 0f, 0,
                List.of(new TopologyNode(7, 1920f, 1080f, 0f, 2,
                        List.of(new TopologyNode(9, 1920f, 1080f, 0f, 2, List.of()))))));
        String sigTwo = PointerLayout.topologySignature(new FakeBackend(List.of(phone, wired, wifi), twoRight),
                List.of(phone, wired, wifi));
        String sigTwoShifted = PointerLayout.topologySignature(new FakeBackend(List.of(phone, wired, wifi), twoShifted),
                List.of(phone, wired, wifi));
        String sigThree = PointerLayout.topologySignature(new FakeBackend(List.of(phone, wired, wifi), threePhonePrimary),
                List.of(phone, wired, wifi));
        assertEquals(sigTwo, sigTwoShifted);
        assertFalse(sigTwo.equals(sigThree));
        assertTrue(sigTwo.startsWith("7|"));
        assertTrue(sigThree.startsWith("0|"));
    }

    @Test public void transitionOriginalHandlesTwoToThreeAndThreeToTwoSafely() {
        var phone = phone();
        var wired = wired("local:hdmi", 160);
        var wifi = new MiracastPlatform.Screen(9, "wifi:02:aa:bb:cc:dd:01", "TV", 3, 9, 1920, 1080, 160, 60, 2, 2, 0);
        var observed = List.of(phone, wired, wifi);

        // 2 -> 3 (no overlap): preserves original wired<->wifi relative offset and records phone relative to primary 0.
        String revTwo = "7{7=Tile[id=7, x=0.0, y=0.0, width=1920.0, height=1080.0], "
                + "9=Tile[id=9, x=-1920.0, y=0.0, width=1920.0, height=1080.0]}"
                + "|7:local:hdmi:2:7:1920x1080@160/2/0/|9:wifi:02:aa:bb:cc:dd:01:3:9:1920x1080@160/2/0/";
        var twoOwnership = new PointerLayout.Ownership(revTwo, Map.of(
                "local:hdmi", new PointerLayoutStore.Position(0f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(1920f, 0f)), null);
        var liveThree = Map.of(
                "local:phone", new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f),
                "local:hdmi", new PointerLayout.Tile(7, 540f, 0f, 1920f, 1080f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayout.Tile(9, 2460f, 0f, 1920f, 1080f));
        var transitionedUp = PointerLayout.transitionOriginal(twoOwnership, "three-rev", observed, liveThree, 0, "local:phone");
        assertEquals(0f, transitionedUp.get("local:phone").x(), 0.1f);
        assertEquals(540f, transitionedUp.get("local:hdmi").x(), 0.1f);
        assertEquals(2460f, transitionedUp.get("wifi:02:aa:bb:cc:dd:01").x(), 0.1f);

        // 2 -> 3 (overlap with prior baseline): falls back to non-overlapping live 3-display layout.
        var liveThreeConflict = Map.of(
                "local:phone", new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f),
                "local:hdmi", new PointerLayout.Tile(7, -1920f, 0f, 1920f, 1080f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayout.Tile(9, 540f, 0f, 1920f, 1080f));
        var twoOppositeOwnership = new PointerLayout.Ownership(revTwo, Map.of(
                "local:hdmi", new PointerLayoutStore.Position(0f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(1920f, 0f)), null);
        var transitionedConflict = PointerLayout.transitionOriginal(twoOppositeOwnership, "three-rev", observed,
                liveThreeConflict, 0, "local:phone");
        assertEquals(0f, transitionedConflict.get("local:phone").x(), 0.1f);
        assertEquals(-1920f, transitionedConflict.get("local:hdmi").x(), 0.1f);
        assertEquals(540f, transitionedConflict.get("wifi:02:aa:bb:cc:dd:01").x(), 0.1f);

        // 3 -> 2 (phone removed, primary changes 0 -> 7): preserves exact original DeX pair offset re-anchored at 7.
        String revThree = "0{0=Tile[id=0, x=0.0, y=0.0, width=540.0, height=1200.0], "
                + "7=Tile[id=7, x=540.0, y=0.0, width=1920.0, height=1080.0], "
                + "9=Tile[id=9, x=2460.0, y=100.0, width=1920.0, height=1080.0]}"
                + "|0:local:phone:1:0:1080x2400@320/0/0/|7:local:hdmi:2:7:1920x1080@160/2/0/|9:wifi:02:aa:bb:cc:dd:01:3:9:1920x1080@160/2/0/";
        var threeOwnership = new PointerLayout.Ownership(revThree, Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "local:hdmi", new PointerLayoutStore.Position(540f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(2460f, 0f)), null);
        var liveTwoOwned = Map.of(
                "local:hdmi", new PointerLayout.Tile(7, 0f, 0f, 1920f, 1080f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayout.Tile(9, 1920f, 100f, 1920f, 1080f));
        var transitionedDown = PointerLayout.evaluateTransition(threeOwnership, "two-rev", observed, liveTwoOwned, 7, "local:phone");
        assertEquals(PointerLayout.RecoveryState.RESTORED, transitionedDown.recoveryState());
        assertEquals(0f, transitionedDown.original().get("local:hdmi").x(), 0.1f);
        assertEquals(1920f, transitionedDown.original().get("wifi:02:aa:bb:cc:dd:01").x(), 0.1f);
        assertEquals(0f, transitionedDown.original().get("wifi:02:aa:bb:cc:dd:01").y(), 0.1f);

        // 3 -> 2 when user externally moved wifi to left in Samsung Settings -> SUPERSEDED, preserves (-1920, 0).
        var liveTwo = Map.of(
                "local:hdmi", new PointerLayout.Tile(7, 0f, 0f, 1920f, 1080f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayout.Tile(9, -1920f, 0f, 1920f, 1080f));
        var transitionedDownExternal = PointerLayout.evaluateTransition(threeOwnership, "two-ext-rev", observed, liveTwo, 7, "local:phone");
        assertEquals(PointerLayout.RecoveryState.SUPERSEDED, transitionedDownExternal.recoveryState());
        assertEquals(-1920f, transitionedDownExternal.original().get("wifi:02:aa:bb:cc:dd:01").x(), 0.1f);

        // Switching Miracast receiver A -> B in 2-display mode (detached old journal, surviving size < 2) transitions safely.
        var swappedLive = Map.of(
                "local:other", new PointerLayout.Tile(12, 0f, 0f, 1920f, 1080f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayout.Tile(9, 1920f, 0f, 1920f, 1080f));
        var detachedOutcome = PointerLayout.evaluateTransition(twoOwnership, "swap-rev", observed, swappedLive, 12, "local:phone");
        assertEquals(PointerLayout.RecoveryState.DETACHED, detachedOutcome.recoveryState());
        assertEquals(0f, detachedOutcome.original().get("local:other").x(), 0.1f);
        assertEquals(1920f, detachedOutcome.original().get("wifi:02:aa:bb:cc:dd:01").x(), 0.1f);
        assertTrue(detachedOutcome.reason().contains("old_journal_detached"));

        // Interrupted write still fails closed with diagnostic details.
        var interrupted = new PointerLayout.Ownership(revThree, threeOwnership.original(), "prior-rev");
        try {
            PointerLayout.transitionOriginal(interrupted, "two-rev", observed, liveTwo, 7, "local:phone");
            fail("Expected IllegalStateException for interrupted write");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("interrupted_write"));
            assertTrue(expected.getMessage().contains("old="));
            assertTrue(expected.getMessage().contains("new="));
            assertTrue(expected.getMessage().contains("surviving="));
        }
        assertEquals("local:phone", PointerLayout.journalPhoneIdentity(revThree));
    }

    @Test public void evaluateTransitionHandlesMiracastSwitchScreenXReconnectAndDiagnostics() {
        var phone = phone();
        var wiredReconnected = new MiracastPlatform.Screen(15, "local:hdmi", "Monitor", 2, 15, 1920, 1080, 160, 60, 2, 2, 0);
        var wifiA = new MiracastPlatform.Screen(9, "wifi:02:aa:bb:cc:dd:01", "TV-A", 3, 9, 1920, 1080, 160, 60, 2, 2, 0);
        var screenX = new MiracastPlatform.Screen(22, "wifi:desktop:02:bb:cc:dd:ee:02", "Screen X", 3, 22, 1920, 1080, 160, 60, 2, 2, 0);
        var observed = List.of(phone, wiredReconnected, wifiA, screenX);

        // Old 3-display journal with phone + wired (#7) + Miracast A (#9); DexAdvanced moved wired from (540,0) to (540,120).
        String revOld = "0{0=Tile[id=0, x=0.0, y=0.0, width=540.0, height=1200.0], "
                + "7=Tile[id=7, x=540.0, y=120.0, width=1920.0, height=1080.0], "
                + "9=Tile[id=9, x=2460.0, y=120.0, width=1920.0, height=1080.0]}"
                + "|0:local:phone:1:0:1080x2400@320/0/0/|7:local:hdmi:2:7:1920x1080@160/2/0/|9:wifi:02:aa:bb:cc:dd:01:3:9:1920x1080@160/2/0/";
        var oldOwnership = new PointerLayout.Ownership(revOld, Map.of(
                "local:phone", new PointerLayoutStore.Position(0f, 0f),
                "local:hdmi", new PointerLayoutStore.Position(540f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(2460f, 0f)), null);

        // Switch Miracast A -> Screen X with NEW display IDs (7->15, 9->22); surviving={phone, hdmi} still at applied offset.
        var liveScreenXOwned = Map.of(
                "local:phone", new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f),
                "local:hdmi", new PointerLayout.Tile(15, 540f, 120f, 1920f, 1080f),
                "wifi:02:bb:cc:dd:ee:02", new PointerLayout.Tile(22, 2460f, 120f, 1920f, 1080f));
        var ownedOutcome = PointerLayout.evaluateTransition(oldOwnership, "screenx-rev", observed, liveScreenXOwned, 0, "local:phone");
        assertEquals(PointerLayout.RecoveryState.RESTORED, ownedOutcome.recoveryState());
        assertEquals(0f, ownedOutcome.original().get("local:hdmi").y(), 0.1f); // Preserved true original baseline (0, not 120)
        assertEquals(2460f, ownedOutcome.original().get("wifi:02:bb:cc:dd:ee:02").x(), 0.1f);

        // Same switch, except user already rearranged surviving wired display in Samsung Settings -> SUPERSEDED, never overwrites!
        var liveScreenXSamsung = Map.of(
                "local:phone", new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f),
                "local:hdmi", new PointerLayout.Tile(15, 540f, -300f, 1920f, 1080f),
                "wifi:02:bb:cc:dd:ee:02", new PointerLayout.Tile(22, 2460f, -300f, 1920f, 1080f));
        var supersededOutcome = PointerLayout.evaluateTransition(oldOwnership, "screenx-samsung", observed, liveScreenXSamsung, 0, "local:phone");
        assertEquals(PointerLayout.RecoveryState.SUPERSEDED, supersededOutcome.recoveryState());
        assertEquals(-300f, supersededOutcome.original().get("local:hdmi").y(), 0.1f);
        assertTrue(supersededOutcome.reason().contains("membership_transition_superseded"));

        // DEV 2/3 upgrade journal: old {wired, wifiA}, now {phone, wired, screenX} -> surviving={wired} (DETACHED).
        String revDev2 = "7{7=Tile[id=7, x=0.0, y=0.0, width=1920.0, height=1080.0], "
                + "9=Tile[id=9, x=1920.0, y=0.0, width=1920.0, height=1080.0]}"
                + "|7:local:hdmi:2:7:1920x1080@160/2/0/|9:wifi:02:aa:bb:cc:dd:01:3:9:1920x1080@160/2/0/";
        var dev2Ownership = new PointerLayout.Ownership(revDev2, Map.of(
                "local:hdmi", new PointerLayoutStore.Position(0f, 0f),
                "wifi:02:aa:bb:cc:dd:01", new PointerLayoutStore.Position(1920f, 0f)), null);
        var upgradeOutcome = PointerLayout.evaluateTransition(dev2Ownership, "dev4-rev", observed, liveScreenXSamsung, 0, "local:phone");
        assertEquals(PointerLayout.RecoveryState.DETACHED, upgradeOutcome.recoveryState());
        assertEquals(-300f, upgradeOutcome.original().get("local:hdmi").y(), 0.1f);

        // Corrupt/unparseable revision while 2+ displays survive -> MUST fail closed (null) with diagnostics!
        var corruptOwnership = new PointerLayout.Ownership("corrupt-rev", oldOwnership.original(), null);
        var failedOutcome = PointerLayout.evaluateTransition(corruptOwnership, "screenx-rev", observed, liveScreenXOwned, 0, "local:phone");
        assertEquals(null, failedOutcome.original());
        assertEquals(PointerLayout.RecoveryState.PENDING, failedOutcome.recoveryState());
        assertTrue(failedOutcome.reason().contains("unverifiable_surviving_applied"));
        assertTrue(failedOutcome.reason().contains("old="));
        assertTrue(failedOutcome.reason().contains("new="));
        assertTrue(failedOutcome.reason().contains("surviving="));
    }

    @Test public void connectedNonOverlappingChecksGraphAndOverlap() {
        assertTrue(PointerLayout.isConnectedNonOverlapping(Map.of(
                0, new PointerLayout.Tile(0, 0, 0, 100, 100),
                7, new PointerLayout.Tile(7, 100, 0, 100, 100),
                9, new PointerLayout.Tile(9, 100, 100, 100, 100))));
        assertFalse(PointerLayout.isConnectedNonOverlapping(Map.of(
                0, new PointerLayout.Tile(0, 0, 0, 100, 100),
                7, new PointerLayout.Tile(7, 50, 0, 100, 100))));
        assertFalse(PointerLayout.isConnectedNonOverlapping(Map.of(
                7, new PointerLayout.Tile(7, 0, 0, 100, 100),
                9, new PointerLayout.Tile(9, 250, 0, 100, 100))));
    }

    private static String currentRevisionOf(FakeBackend backend) throws Exception {
        // Build expected revision matching PointerLayout.Layout.revision() for two screens.
        var screens = backend.screens();
        var observed = new java.util.TreeMap<Integer, MiracastPlatform.Screen>();
        for (var s : screens) observed.put(s.id(), s);
        var saved = new java.util.TreeMap<Integer, PointerLayout.Tile>();
        saved.put(0, new PointerLayout.Tile(0, 0f, 0f, 540f, 1200f));
        var child = backend.topology.root.children.get(0);
        saved.put(child.id, new PointerLayout.Tile(child.id, 540f, child.offset, child.width, child.height));
        var sb = new StringBuilder().append(0).append(saved);
        observed.forEach((id, s) -> sb.append('|').append(id).append(':').append(s.uniqueId()).append(':')
                .append(s.type()).append(':').append(s.layerStack()).append(':').append(s.width())
                .append('x').append(s.height()).append('@').append(s.dpi()).append('/')
                .append(s.displayGroup()).append('/').append(s.flags()).append('/'));
        return sb.toString();
    }

    public static final class TopologyTree {
        final int primary;
        final TopologyNode root;

        public TopologyTree(int primary, TopologyNode root) {
            this.primary = primary;
            this.root = root;
        }

        TopologyTree copy() { return new TopologyTree(primary, root.copy()); }
        public int getPrimaryDisplayId() { return primary; }
        public TopologyNode getRoot() { return root; }
    }

    public static final class TopologyNode {
        final int id;
        final float width;
        final float height;
        float offset;
        final int position;
        final List<TopologyNode> children;

        public TopologyNode(int id, float width, float height, float offset, int position, List<TopologyNode> children) {
            this.id = id;
            this.width = width;
            this.height = height;
            this.offset = offset;
            this.position = position;
            this.children = children;
        }

        TopologyNode copy() {
            var copiedChildren = new ArrayList<TopologyNode>(children.size());
            for (var c : children) copiedChildren.add(c.copy());
            return new TopologyNode(id, width, height, offset, position, copiedChildren);
        }

        public int getDisplayId() { return id; }
        public float getWidth() { return width; }
        public float getHeight() { return height; }
        public float getOffset() { return offset; }
        public int getPosition() { return position; }
        public List<TopologyNode> getChildren() { return children; }
    }

    private static final class FakeBackend implements PointerLayout.Backend {
        final List<MiracastPlatform.Screen> screens;
        List<MiracastPlatform.Screen> screensAfterWrite;
        TopologyTree topology;
        TopologyTree nextTopology;
        boolean throwOnRead;
        boolean writeResult = true;
        boolean writeCalled;

        FakeBackend(List<MiracastPlatform.Screen> screens, TopologyTree topology) {
            this.screens = screens;
            this.topology = topology;
        }

        @Override public List<MiracastPlatform.Screen> screens() {
            return writeCalled && screensAfterWrite != null ? screensAfterWrite : screens;
        }
        @Override public Object readTopology() {
            if (throwOnRead) throw new UnsupportedOperationException("Firmware display topology is disabled");
            var current = topology.copy();
            if (nextTopology != null) {
                topology = nextTopology;
                nextTopology = null;
            }
            return current;
        }
        @Override public void rearrangeTopology(Object topo, Map<Integer, PointerLayout.Tile> positions) {
            rearrangeRightChildren(((TopologyTree) topo).root, positions);
        }
        private void rearrangeRightChildren(TopologyNode parent, Map<Integer, PointerLayout.Tile> positions) {
            for (var child : parent.children) {
                child.offset = positions.get(child.id).y() - positions.get(parent.id).y();
                rearrangeRightChildren(child, positions);
            }
        }
        @Override public boolean writeTopology(Object topo, boolean geometryChanged) {
            writeCalled = true;
            if (writeResult) topology = ((TopologyTree) topo).copy();
            return writeResult;
        }
        @Override public boolean systemManagesPointerGeometry() { return true; }
    }

    public static final class LegacyTopology {
        final List<Integer> ids = new ArrayList<>();
        final List<Float> dimensions = new ArrayList<>();

        public void addDisplay(int id, float width, float height) {
            ids.add(id);
            dimensions.add(width);
            dimensions.add(height);
        }
    }
}
