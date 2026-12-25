package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class EdgeTriggerGeometryTest {
    private static EdgeTriggerGeometry.DexTile phone(float x, float y) {
        return new EdgeTriggerGeometry.DexTile(0, x, y, 480f, 1040f, 1440, 3120, 1);
    }

    private static EdgeTriggerGeometry.DexTile dex(int id, int type, float x, float y, float w, float h) {
        return new EdgeTriggerGeometry.DexTile(id, x, y, w, h, 1920, 1080, type);
    }

    @Test public void computesOnlyAdjoiningDexEdgesAndExcludesPhoneDisplay() {
        // Layout: phone (0) left of wired (2), wired (2) left of wifi (3)
        var tiles = List.of(
                phone(-480f, 0f),
                dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f),
                dex(3, MiracastPlatform.TYPE_WIFI, 1920f, 0f, 1920f, 1080f));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles);
        assertEquals(2, edges.size());
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 2 && e.toId() == 3 && e.side() == EdgeTriggerGeometry.Side.RIGHT));
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 3 && e.toId() == 2 && e.side() == EdgeTriggerGeometry.Side.LEFT));
        assertTrue(edges.stream().noneMatch(e -> e.fromId() == 0 || e.toId() == 0));
    }

    @Test public void triggersOnceWithin12DpWhenApproachingAdjacentDexEdgeWithoutDwellOrRepeat() {
        var tiles = List.of(
                phone(-480f, 0f),
                dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f),
                dex(3, MiracastPlatform.TYPE_WIFI, 1920f, 0f, 1920f, 1080f));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles);
        var tracker = new EdgeTriggerGeometry.Tracker();
        tracker.onDragStarted();

        // Baseline inside screen -> no trigger.
        assertNull(tracker.evaluateSample(2, 1890f, 500f, edges));
        // Still > 12dp away (30dp -> 20dp) -> no trigger.
        assertNull(tracker.evaluateSample(2, 1900f, 500f, edges));
        // Enter 12dp zone approaching RIGHT edge toward display 3 -> triggers immediately (0ms dwell).
        var hit = tracker.evaluateSample(2, 1910f, 500f, edges);
        assertNotNull(hit);
        assertEquals(2, hit.fromId());
        assertEquals(3, hit.toId());

        // Hovering / jittering inside edge zone must NOT re-trigger.
        assertNull(tracker.evaluateSample(2, 1915f, 500f, edges));
        assertNull(tracker.evaluateSample(2, 1918f, 502f, edges));
        assertNull(tracker.evaluateSample(2, 1912f, 505f, edges));

        // Moving away < 24dp hysteresis and back does NOT re-trigger.
        assertNull(tracker.evaluateSample(2, 1902f, 505f, edges));
        assertNull(tracker.evaluateSample(2, 1914f, 505f, edges));

        // Moving away >= 24dp re-arms cleanly, then approaching triggers once more.
        assertNull(tracker.evaluateSample(2, 1880f, 505f, edges));
        assertNotNull(tracker.evaluateSample(2, 1912f, 505f, edges));
    }

    @Test public void doesNotTriggerOnOuterEdgePhoneEdgeOrRecedingMotion() {
        var tiles = List.of(
                phone(-480f, 0f),
                dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f),
                dex(3, MiracastPlatform.TYPE_WIFI, 1920f, 0f, 1920f, 1080f));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles);
        var tracker = new EdgeTriggerGeometry.Tracker();
        tracker.onDragStarted();

        // Moving left toward phone (display 0) on left edge of display 2 -> NEVER trigger.
        assertNull(tracker.evaluateSample(2, 30f, 500f, edges));
        assertNull(tracker.evaluateSample(2, 5f, 500f, edges));

        // Moving toward bottom outer edge (no display below) -> NEVER trigger.
        assertNull(tracker.evaluateSample(2, 900f, 1050f, edges));
        assertNull(tracker.evaluateSample(2, 900f, 1075f, edges));

        // Moving away (leftward) inside the RIGHT edge band -> NEVER trigger.
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(2, 1918f, 500f, edges));
        assertNull(tracker.evaluateSample(2, 1910f, 500f, edges));
    }

    @Test public void supportsVerticalSharedEdgesAndStopsAfterDragEnd() {
        var tiles = List.of(
                dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f),
                dex(3, MiracastPlatform.TYPE_WIFI, 0f, 1080f, 1920f, 1080f));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles);
        assertEquals(2, edges.size());

        var tracker = new EdgeTriggerGeometry.Tracker();
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(2, 960f, 1050f, edges));
        var hit = tracker.evaluateSample(2, 960f, 1072f, edges);
        assertNotNull(hit);
        assertEquals(EdgeTriggerGeometry.Side.BOTTOM, hit.side());

        tracker.onDragEnded();
        assertFalse(tracker.isDragActive());
        assertNull(tracker.evaluateSample(2, 960f, 1072f, edges));
    }

    @Test public void includesPhoneBoundariesAndTriggersBidirectionallyWhenPhonePointerOn() {
        var tiles = List.of(
                phone(-480f, 0f),
                dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f),
                dex(3, MiracastPlatform.TYPE_WIFI, 1920f, 0f, 1920f, 1080f));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles, EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, true);
        assertEquals(4, edges.size());
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 2 && e.toId() == 0 && e.side() == EdgeTriggerGeometry.Side.LEFT));
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 0 && e.toId() == 2 && e.side() == EdgeTriggerGeometry.Side.RIGHT));
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 2 && e.toId() == 3 && e.side() == EdgeTriggerGeometry.Side.RIGHT));
        assertTrue(edges.stream().anyMatch(e -> e.fromId() == 3 && e.toId() == 2 && e.side() == EdgeTriggerGeometry.Side.LEFT));

        var tracker = new EdgeTriggerGeometry.Tracker();
        tracker.onDragStarted();
        // Dragging directly from DeX (2) left edge toward Phone (0) triggers once immediately.
        assertNull(tracker.evaluateSample(2, 30f, 500f, edges));
        var toPhone = tracker.evaluateSample(2, 8f, 500f, edges);
        assertNotNull(toPhone);
        assertEquals(2, toPhone.fromId());
        assertEquals(0, toPhone.toId());
        assertEquals(EdgeTriggerGeometry.Side.LEFT, toPhone.side());
        // Hovering at the phone edge must NOT re-trigger.
        assertNull(tracker.evaluateSample(2, 4f, 502f, edges));

        // Dragging directly from Phone (0) right edge toward DeX (2) triggers once immediately.
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(0, -30f, 500f, edges));
        var fromPhone = tracker.evaluateSample(0, -8f, 500f, edges);
        assertNotNull(fromPhone);
        assertEquals(0, fromPhone.fromId());
        assertEquals(2, fromPhone.toId());
        assertEquals(EdgeTriggerGeometry.Side.RIGHT, fromPhone.side());
        assertTrue(tracker.summary().contains("lastCursor=d0("));
        // Hovering at the DeX edge on the phone must NOT re-trigger.
        assertNull(tracker.evaluateSample(0, -4f, 502f, edges));
        // Moving toward the outer left edge of Phone (0) must NEVER trigger.
        assertNull(tracker.evaluateSample(0, -450f, 500f, edges));
        assertNull(tracker.evaluateSample(0, -475f, 500f, edges));
    }

    @Test public void supportsFiveSelectableThresholdsWithLiveSwitchingAndPerDisplayDpi() {
        assertEquals(12, EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP);
        for (int dp : new int[]{0, 12, 16, 24, 32}) {
            assertTrue(EdgeTriggerGeometry.isValidThresholdDp(dp));
        }
        assertFalse(EdgeTriggerGeometry.isValidThresholdDp(8));
        assertFalse(EdgeTriggerGeometry.isValidThresholdDp(-1));
        assertFalse(EdgeTriggerGeometry.isValidThresholdDp(40));
        assertEquals(0.5f, EdgeTriggerGeometry.effectiveThresholdDp(0), 0.001f);
        assertEquals(24f, EdgeTriggerGeometry.effectiveThresholdDp(24), 0.001f);

        // Phone (480 dpi -> 480 dp wide for 1440 px) left of FHD wired (160 dpi -> 1920 dp wide for 1920 px).
        var p = phone(-480f, 0f);
        var wired = dex(2, MiracastPlatform.TYPE_WIRED, 0f, 0f, 1920f, 1080f);
        var edges = EdgeTriggerGeometry.sharedDexEdges(List.of(p, wired), EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, true);

        var tracker = new EdgeTriggerGeometry.Tracker();
        assertEquals(12, tracker.thresholdDp());

        // Switch live to 32dp -> triggers at 30dp away from edge on FHD display.
        tracker.setThresholdDp(32);
        assertEquals(32, tracker.thresholdDp());
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(2, 50f, 500f, edges));
        assertNotNull(tracker.evaluateSample(2, 30f, 500f, edges));
        assertTrue(tracker.summary().contains("thresholdDp=32"));

        // Switch live to 16dp -> 20dp away does NOT trigger, 15dp away triggers.
        tracker.setThresholdDp(16);
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(2, 40f, 500f, edges));
        assertNull(tracker.evaluateSample(2, 20f, 500f, edges));
        assertNotNull(tracker.evaluateSample(2, 15f, 500f, edges));

        // Switch live to 0dp -> 1.0dp away does NOT trigger; <= 0.5dp contact triggers (on 480 dpi phone, 1px = 0.33dp).
        tracker.setThresholdDp(0);
        tracker.onDragStarted();
        assertNull(tracker.evaluateSample(0, p.toDpX(1430f, 1440f), 500f, edges));
        assertNull(tracker.evaluateSample(0, p.toDpX(1437f, 1440f), 500f, edges)); // 1.0dp from edge
        var hit = tracker.evaluateSample(0, p.toDpX(1439f, 1440f), 500f, edges); // 0.33dp from edge
        assertNotNull(hit);
        assertEquals(0, hit.fromId());
        assertEquals(2, hit.toId());

        try {
            tracker.setThresholdDp(10);
            fail("Expected IllegalArgumentException for invalid threshold");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
