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
                screen(127, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(128, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        );
        assertTrue(reg.update(gen1));
        assertEquals(1L, reg.generation());
        assertFalse(reg.isDesktopTransferTargetEligible(0));
        assertTrue(reg.isDesktopTransferTargetEligible(127));
        assertTrue(reg.isDesktopTransferTargetEligible(128));

        // Record wired->wireless explicit route; reverse wireless->wired stays unverified!
        reg.recordRouteResult(127, 128, NativeTaskTransfer.METHOD_WMSHELL_MOVE_TASK_TO_DESK, true, true, "MOVED_TO_TARGET", 38L);
        assertNotNull(reg.routeCapability(127, 128));
        assertNull(reg.routeCapability(128, 127));

        // Empirical observed crossings are tracked separately from configured explicit routes!
        reg.recordObservedPointerCrossing(127, 128);
        reg.recordObservedPointerCrossing(128, 127);
        reg.recordObservedPointerCrossing(127, 128);
        assertTrue(reg.formatObservedCrossingsSummary().contains("d127(wired)->d128(wifi)x2"));
        assertTrue(reg.formatObservedCrossingsSummary().contains("d128(wifi)->d127(wired)x1"));

        // Displays reconnect with NEW runtime IDs (131/132), SAME stable uniqueIds!
        var gen2 = List.of(
                screen(0, "local:phone0", 1, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(131, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(132, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        );
        assertTrue(reg.update(gen2));
        assertEquals(2L, reg.generation());
        assertTrue(reg.routeCapability(131, 132).verified());
        assertNull(reg.routeCapability(132, 131));

        // Disconnect wireless -> route removed automatically.
        assertTrue(reg.update(List.of(
                screen(0, "local:phone0", 1, 1440, 3120, 480, Display.STATE_ON, 0),
                screen(131, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0)
        )));
        assertTrue(reg.snapshotRoutes().isEmpty());
    }

    @Test public void semanticTopologyDiffIgnoresUnrelatedDisplayButInvalidatesRemovedOrResizedParticipant() {
        var reg = new DisplayTopologyRegistry();
        var base = List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(131, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(132, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        );
        reg.updateWithDiff(base, -1, -1);

        // Benign identical callback -> NO_MATERIAL_CHANGE, does NOT invalidate active drag!
        var benign = reg.updateWithDiff(base, 131, 132);
        assertFalse(benign.signatureChanged());
        assertFalse(benign.invalidatesActiveDrag());

        // Adding an unrelated virtual display -> signature changes, does NOT invalidate d131<->d132 drag!
        var withVirtual = List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(131, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(132, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(199, "virtual:aux", MiracastPlatform.TYPE_VIRTUAL, 1280, 720, 160, Display.STATE_ON, 0)
        );
        var unrelated = reg.updateWithDiff(withVirtual, 131, 132);
        assertTrue(unrelated.signatureChanged());
        assertFalse(unrelated.invalidatesActiveDrag());

        // Changing resolution of d132 -> GEOMETRY_CHANGED, MUST invalidate!
        var resized = List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(131, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(132, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 2560, 1440, 160, Display.STATE_ON, 0)
        );
        var geom = reg.updateWithDiff(resized, 131, 132);
        assertTrue(geom.invalidatesActiveDrag());
        assertEquals(DisplayTopologyRegistry.TopologyChangeType.GEOMETRY_CHANGED, geom.changeType());

        // Removing d131 -> PARTICIPATING_DISPLAY_REMOVED, MUST invalidate!
        var removed = List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(132, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 2560, 1440, 160, Display.STATE_ON, 0)
        );
        var rem = reg.updateWithDiff(removed, 131, 132);
        assertTrue(rem.invalidatesActiveDrag());
        assertEquals(DisplayTopologyRegistry.TopologyChangeType.PARTICIPATING_DISPLAY_REMOVED, rem.changeType());
    }

    @Test public void separatesCurrentAndHistoricalTopologyCrossingsWhenDisplayIdsChange() {
        var reg = new DisplayTopologyRegistry();
        reg.update(List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(137, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(138, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        ));
        reg.recordObservedPointerCrossing(137, 138);
        reg.recordObservedPointerCrossing(138, 137);
        assertTrue(reg.formatObservedCrossingsSummary().contains("d137(wired)->d138(wifi)x1"));

        // Active displays reconnect with new runtime IDs d140 / d141.
        reg.update(List.of(
                screen(0, "local:phone0", 1, 1080, 2340, 450, Display.STATE_ON, 0),
                screen(140, "hdmi:wired-a", MiracastPlatform.TYPE_WIRED, 1920, 1080, 160, Display.STATE_ON, 0),
                screen(141, "wifi:wireless-b", MiracastPlatform.TYPE_WIFI, 1920, 1080, 160, Display.STATE_ON, 0)
        ));
        assertEquals("none", reg.formatObservedCrossingsSummary());
        assertTrue(reg.formatHistoricalCrossingsSummary().contains("g1:d137(wired)->d138(wifi)x1"));

        // Stale crossing for removed displays d137/d138 is ignored; new d140->d141 is recorded under current topology!
        reg.recordObservedPointerCrossing(137, 138);
        reg.recordObservedPointerCrossing(140, 141);
        assertEquals("d140(wired)->d141(wifi)x1", reg.formatObservedCrossingsSummary());
        assertFalse(reg.formatObservedCrossingsSummary().contains("d137"));
    }
}
