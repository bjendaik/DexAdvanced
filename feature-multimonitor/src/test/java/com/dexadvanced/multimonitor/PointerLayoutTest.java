package com.dexadvanced.multimonitor;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class PointerLayoutTest {
    private final PointerLayout.Tile wired = new PointerLayout.Tile(15, 64, -192, 1600, 900);
    private final PointerLayout.Tile wireless = new PointerLayout.Tile(27, 0, 0, 1280, 720);

    @Test public void roundTripsFourEdgesWithDifferentDisplaySizes() {
        for (String side : new String[]{"left", "right", "top", "bottom"}) {
            for (float alignment : new float[]{0f, .25f, .5f, 1f}) {
                var placed = PointerLayout.place(wired, wireless, side, alignment);
                var read = PointerLayout.placement(wired, placed);
                assertEquals(side, read.side());
                assertEquals(alignment, read.alignment(), .001f);
            }
        }
    }

    @Test public void extremeOffsetReservesAUsableSharedEdge() {
        var lowest = PointerLayout.place(wired, wireless, "right", 1f);
        assertEquals(wired.right(), lowest.x(), .001f);
        assertTrue(wired.bottom() - lowest.y() >= 24f);
    }

    @Test public void currentMiracastModeUpdatesDpSizeWithoutMovingItsOrigin() {
        var stale = new PointerLayout.Tile(27, -1280, 0, 1280, 720);
        var screen = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 240, 60, 2);
        assertEquals(stale, PointerLayout.currentSize(stale, screen));
        var newer = new MiracastPlatform.Screen(27, "wifi:test", "TV", 3, 27, 1920, 1080, 160, 60, 2);
        assertEquals(new PointerLayout.Tile(27, -1280, 0, 1920, 1080), PointerLayout.currentSize(stale, newer));
    }

    @Test public void displayGapOrCornerAloneDoesNotFormAPointerCrossing() {
        assertNull(PointerLayout.placement(wired,
                new PointerLayout.Tile(27, wired.right() + 40, wired.y(), 1280, 720)));
        assertNull(PointerLayout.placement(wired,
                new PointerLayout.Tile(27, wired.right(), wired.bottom(), 1280, 720)));
    }
}
