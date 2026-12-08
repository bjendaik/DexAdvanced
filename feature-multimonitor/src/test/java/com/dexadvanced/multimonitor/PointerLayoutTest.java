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

    @Test public void refreshPreparesOnlyIndependentActiveDisplaysInTheDefaultGroup() {
        var wired = new MiracastPlatform.Screen(7, "local:test", "Monitor", 2, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var wifi = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 2, 0, 0);
        var mirror = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var otherGroup = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 2, 3, 0);
        var inactive = new MiracastPlatform.Screen(9, "wifi:test", "TV", 3, 9, 1920, 1080, 160, 60, 1, 0, 0);
        assertTrue(PointerLayout.initializable(wifi, List.of(wired, wifi)));
        assertFalse(PointerLayout.initializable(mirror, List.of(wired, mirror)));
        assertFalse(PointerLayout.initializable(otherGroup, List.of(wired, otherGroup)));
        assertFalse(PointerLayout.initializable(inactive, List.of(wired, inactive)));
    }

    @Test public void addsPublicVirtualDisplayAndRespectsPhoneToggle() {
        var phone = new MiracastPlatform.Screen(0, "local:phone", "Phone", 1, 0, 1200, 2400, 320, 60, 2, 0, 0);
        var wired = new MiracastPlatform.Screen(7, "local:hdmi", "Monitor", 2, 7, 1920, 1080, 160, 60, 2, 0, 0);
        var virtual = new MiracastPlatform.Screen(9, "virtual:public", "Desktop", 5, 9, 1920, 1080, 160, 60, 2, 0, 0);
        var privateDisplay = new MiracastPlatform.Screen(10, "virtual:private", "Private", 5, 10, 1920, 1080, 160, 60, 2, 0, 4);
        var observed = Map.of(0, phone, 7, wired, 9, virtual, 10, privateDisplay);
        var prior = Map.of(0, primary, 7, right);
        assertEquals(java.util.Set.of(0, 7, 9), PointerLayout.membership(prior, observed, true).keySet());
        assertEquals(java.util.Set.of(7, 9), PointerLayout.membership(prior, observed, false).keySet());
        assertEquals(java.util.Set.of(0), PointerLayout.membership(Map.of(), Map.of(0, phone), false).keySet());
    }

    @Test public void currentMiracastModeUpdatesDpSizeWithoutMovingItsOrigin() {
        var stale = new PointerLayout.Tile(27, -1280, 0, 1280, 720);
        var screen = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 240, 60, 2, 0, 0);
        assertEquals(stale, PointerLayout.currentSize(stale, screen));
        var newer = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 160, 60, 2, 0, 0);
        assertEquals(new PointerLayout.Tile(27, -1280, 0, 1920, 1080), PointerLayout.currentSize(stale, newer));
    }
}
