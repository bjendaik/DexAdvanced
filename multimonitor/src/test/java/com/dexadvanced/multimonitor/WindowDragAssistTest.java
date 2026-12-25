package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class WindowDragAssistTest {
    private static final int DISPLAY_STATE_ON = 2; // Display.STATE_ON
    private static final int DISPLAY_STATE_OFF = 1; // Display.STATE_OFF
    private static final int DISPLAY_FLAG_PRIVATE = 4; // Display.FLAG_PRIVATE

    private static MiracastPlatform.Screen screen(int id, int type, int layerStack, int state, int flags) {
        return new MiracastPlatform.Screen(id, "uid:" + id, "Display " + id, type, layerStack,
                1920, 1080, 160, 60f, state, id, flags);
    }

    @Test public void acceptsTwoIndependentExternalDisplays() {
        var screens = List.of(
                screen(0, 1, 0, DISPLAY_STATE_ON, 0),
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(3, MiracastPlatform.TYPE_WIFI, 3, DISPLAY_STATE_ON, 0));
        assertTrue(WindowDragAssist.dualDisplays(screens));
    }

    @Test public void rejectsMirroredPrivateVirtualOrSingleExternalDisplays() {
        // Mirrored (same layerStack)
        assertFalse(WindowDragAssist.dualDisplays(List.of(
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(3, MiracastPlatform.TYPE_WIFI, 2, DISPLAY_STATE_ON, 0))));
        // Private flag display
        assertFalse(WindowDragAssist.dualDisplays(List.of(
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(3, MiracastPlatform.TYPE_WIFI, 3, DISPLAY_STATE_ON, DISPLAY_FLAG_PRIVATE))));
        // One display off
        assertFalse(WindowDragAssist.dualDisplays(List.of(
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(3, MiracastPlatform.TYPE_WIFI, 3, DISPLAY_STATE_OFF, 0))));
        // Virtual display does not count
        assertFalse(WindowDragAssist.dualDisplays(List.of(
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(4, 5, 4, DISPLAY_STATE_ON, 0))));
        // Negative layerStack ignored
        assertFalse(WindowDragAssist.dualDisplays(List.of(
                screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0),
                screen(3, MiracastPlatform.TYPE_WIFI, -1, DISPLAY_STATE_ON, 0))));
    }

    @Test public void detectsFreshDragStartAndRejectsOldOrNullLines() {
        long now = System.currentTimeMillis();
        double stamp = now / 1000.0;
        String fresh = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted";
        assertTrue(WindowDragAssist.isDragStart(fresh, now - 500));
        assertFalse(WindowDragAssist.isDragStart(fresh, now + 5000));
        assertFalse(WindowDragAssist.isDragStart(null, now - 500));
        String old = ((now - 10_000) / 1000.0) + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted";
        assertFalse(WindowDragAssist.isDragStart(old, now - 20_000));
    }
}
