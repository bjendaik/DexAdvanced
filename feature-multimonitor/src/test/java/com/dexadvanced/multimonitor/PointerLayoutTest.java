package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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

    @Test public void snapsToEitherSideWithoutForcingVerticalAlignment() {
        var wired = new PointerLayout.Tile(38, 0, 0, 2560, 1440);
        var wireless = new PointerLayout.Tile(40, 2560, 360, 1920, 1080);
        for (float offset : new float[]{0, 180, 360}) {
            assertEquals(wireless.at(2560, offset),
                    PointerLayout.snap(wireless.at(2520, offset), List.of(wired, wireless)));
            assertEquals(wireless.at(-1920, offset),
                    PointerLayout.snap(wireless.at(-1960, offset), List.of(wired, wireless)));
        }
    }

    @Test public void writesRequestedEdgeOffsetsWithoutChangingTheOriginalTopology() {
        var wired = new PointerLayout.Tile(38, 0, 0, 2560, 1440);
        var wireless = new PointerLayout.Tile(40, 2560, 360, 1920, 1080);
        var root = new PlacementNode(wired, 0, 0);
        root.mChildren.add(new PlacementNode(wireless, 2, 360));
        var original = new PlacementTopology(root);

        for (float offset : new float[]{0, 180, 360, -120}) {
            var left = (PlacementTopology) PointerLayout.exactPlacement(original,
                    Map.of(38, wired, 40, wireless.at(-1920, offset)), 38);
            assertNotNull(left);
            var node = left.getRoot().getChildren().get(0);
            assertEquals(0, node.getPosition());
            assertEquals(offset, node.getOffset(), 0f);
        }
        var above = (PlacementTopology) PointerLayout.exactPlacement(original,
                Map.of(38, wired, 40, wireless.at(320, -1080)), 38);
        assertNotNull(above);
        assertEquals(1, above.getRoot().getChildren().get(0).getPosition());
        assertEquals(320f, above.getRoot().getChildren().get(0).getOffset(), 0f);
        assertNull(PointerLayout.exactPlacement(original, Map.of(38, wired, 40, wireless.at(3000, 0)), 38));
        assertEquals(2, root.getChildren().get(0).getPosition());
        assertEquals(360f, root.getChildren().get(0).getOffset(), 0f);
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

    public record PlacementTopology(PlacementNode root) {
        public PlacementNode getRoot() { return root; }
        public int getPrimaryDisplayId() { return root.getDisplayId(); }
        public PlacementTopology copy() { return new PlacementTopology(root.copy()); }
    }

    public static final class PlacementNode {
        private final PointerLayout.Tile tile;
        private int mPosition;
        private float mOffset;
        private final List<PlacementNode> mChildren = new ArrayList<>();

        PlacementNode(PointerLayout.Tile tile, int position, float offset) {
            this.tile = tile;
            mPosition = position;
            mOffset = offset;
        }

        public int getDisplayId() { return tile.id(); }
        public float getWidth() { return tile.width(); }
        public float getHeight() { return tile.height(); }
        public int getPosition() { return mPosition; }
        public float getOffset() { return mOffset; }
        public List<PlacementNode> getChildren() { return List.copyOf(mChildren); }

        PlacementNode copy() {
            var copy = new PlacementNode(tile, mPosition, mOffset);
            for (var child : mChildren) copy.mChildren.add(child.copy());
            return copy;
        }
    }

    public record DensityNode(int id, int width, int height, int dpi) {
        public int getDisplayId() { return id; }
        public int getLogicalWidth() { return width; }
        public int getLogicalHeight() { return height; }
        public int getLogicalDensity() { return dpi; }
        public List<DensityNode> getChildren() { return List.of(); }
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
