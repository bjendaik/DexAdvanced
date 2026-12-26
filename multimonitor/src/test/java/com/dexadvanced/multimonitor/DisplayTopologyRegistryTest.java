package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class DisplayTopologyRegistryTest {

    private static MiracastPlatform.Screen screen(int id, String uid, int type, int w, int h, int dpi, int state, int flags) {
        return new MiracastPlatform.Screen(id, uid, "D" + id, type, id, w, h, dpi, 60f, state, 0, flags);
    }

    @Test public void excludesPhoneFromDesktopEligibilityAndTracksDynamicIdChurn() {
        var reg = new DisplayTopologyRegistry();
        reg.setDefaultDisplayDesktopEligible(false);

        var gen1 = List.of(
                screen(0, "local:phone0", 1, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(123, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(124, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        );
        assertTrue(reg.update(gen1));
        assertEquals(1L, reg.generation());
        assertFalse(reg.isDesktopTransferTargetEligible(0));
        assertTrue(reg.isDesktopTransferTargetEligible(123));
        assertTrue(reg.isDesktopTransferTargetEligible(124));

        // Record wired->wireless; reverse wireless->wired MUST stay unverified!
        reg.recordRouteResult(123, 124, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_DISPLAY, true, true, "MOVED_TO_TARGET", 350L);
        assertNotNull(reg.routeCapability(123, 124));
        assertNull(reg.routeCapability(124, 123));

        // Displays reconnect with NEW runtime IDs (125/126), SAME stable uniqueIds!
        var gen2 = List.of(
                screen(0, "local:phone0", 1, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(125, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(126, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        );
        assertTrue(reg.update(gen2));
        assertEquals(2L, reg.generation());
        assertTrue(reg.routeCapability(125, 126).verified());
        assertNull(reg.routeCapability(126, 125));

        // Wrong-display invalidates ONLY that direction.
        reg.invalidateDirection(125, 126, "WRONG_DISPLAY_d0");
        assertFalse(reg.routeCapability(125, 126).verified());

        // Disconnect wireless -> route removed automatically.
        assertTrue(reg.update(List.of(
                screen(0, "local:phone0", 1, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(125, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0)
        )));
        assertTrue(reg.snapshotRoutes().isEmpty());
    }
}
