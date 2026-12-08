package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

    @Test public void readbackMayTranslateAllDisplaysButCannotMoveOneIndependently() {
        var expected = Map.of(0, primary, 7, right, 9, bottom);
        var translated = Map.of(0, primary.at(40, -20), 7, right.at(140, -20), 9, bottom.at(40, 80));
        assertTrue(PointerLayout.sameArrangement(expected, translated, 0));
        assertFalse(PointerLayout.sameArrangement(expected,
                Map.of(0, primary.at(40, -20), 7, right.at(141, 0), 9, bottom.at(40, 80)), 0));
    }

    @Test public void currentMiracastModeUpdatesDpSizeWithoutMovingItsOrigin() {
        var stale = new PointerLayout.Tile(27, -1280, 0, 1280, 720);
        var screen = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 240, 60, 2);
        assertEquals(stale, PointerLayout.currentSize(stale, screen));
        var newer = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 160, 60, 2);
        assertEquals(new PointerLayout.Tile(27, -1280, 0, 1920, 1080), PointerLayout.currentSize(stale, newer));
    }
}
