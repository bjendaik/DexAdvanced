package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class TargetDeskResolverTest {

    @Test public void parsesDesksExcludesMinimizedDeskAndAcceptsEmptyInvisibleDesk() {
        String dump = ""
                + "Display #127 (activities from top to bottom):\n"
                + "  * Task{82832df #54421 name=Desk type=undefined mode=freeform visible=true visibleRequested=true sz=1}\n"
                + "    * Task{2559424 #54192 type=standard rootTaskId=54421 mode=freeform visible=true}\n"
                + "  * Task{1111111 #54499 name=MinimizedDesk type=undefined mode=freeform visible=false sz=0}\n"
                + "Display #128 (activities from top to bottom):\n"
                + "  * Task{b91fabd #54425 name=Desk type=undefined mode=freeform visible=false visibleRequested=false sz=0}\n";

        var desks = TargetDeskResolver.parseDesks(dump, null, 3L);
        assertEquals(2, desks.size());
        assertEquals(54421, desks.get(0).deskId());
        assertEquals(127, desks.get(0).displayId());
        assertEquals(54425, desks.get(1).deskId());
        assertEquals(128, desks.get(1).displayId());
        assertFalse(desks.get(1).visible());

        var resolver = new TargetDeskResolver();
        resolver.updateCache(desks, 3L);
        var resEmpty = resolver.resolveTargetDesk(128, -1);
        assertEquals(TargetDeskResolver.ResolveStatus.RESOLVED, resEmpty.status());
        assertEquals(54425, resEmpty.desk().deskId());
        assertEquals("single_empty_or_invisible_desk", resEmpty.reason());
    }

    @Test public void flagsAmbiguousMultipleDesksUnlessExplicitlySelectedOrUniqueActive() {
        var resolver = new TargetDeskResolver();
        var d1 = new TargetDeskResolver.DesktopDeskInfo(132, 60001, "wifi:x", false, false, "freeform", 0, 1L);
        var d2 = new TargetDeskResolver.DesktopDeskInfo(132, 60002, "wifi:x", false, false, "freeform", 0, 1L);
        resolver.updateCache(List.of(d1, d2), 1L);

        assertEquals(TargetDeskResolver.ResolveStatus.TARGET_DESK_AMBIGUOUS,
                resolver.resolveTargetDesk(132, -1).status());
        assertEquals(60002, resolver.resolveTargetDesk(132, 60002).desk().deskId());
        assertEquals(TargetDeskResolver.ResolveStatus.TARGET_DESK_NOT_FOUND,
                resolver.resolveTargetDesk(132, 99999).status());
        assertEquals(TargetDeskResolver.ResolveStatus.TARGET_DESK_NOT_FOUND,
                resolver.resolveTargetDesk(199, -1).status());
    }

    @Test public void excludesObsoleteDisplay21AndResolvesExplicitAndCorrelatedDesks() {
        var topo = new DisplayTopologyRegistry();
        topo.update(List.of(
                new MiracastPlatform.Screen(0, "local:phone0", "Phone", 1, 0, 1080, 2340, 450, 120f, android.view.Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(140, "hdmi:wired-a", "Wired", MiracastPlatform.TYPE_WIRED, 140, 1920, 1080, 160, 60f, android.view.Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(141, "wifi:wireless-b", "Wifi", MiracastPlatform.TYPE_WIFI, 141, 1920, 1080, 160, 60f, android.view.Display.STATE_ON, 0, 0)
        ));

        String dump = ""
                + "Display #21 (activities from top to bottom):\n"
                + "  * Task{aaaa111 #54541 name=Desk type=undefined mode=freeform visible=false sz=0}\n"
                + "  * Task{aaaa222 #54547 name=Desk type=undefined mode=freeform visible=false sz=0}\n"
                + "DesktopUserRepositories:\n"
                + "  * Task{bbbb111 #54551 name=Desk type=undefined displayId=140 mode=freeform visible=true sz=1}\n"
                + "  * Task{bbbb222 #54557 name=Desk type=undefined displayId=141 mode=freeform visible=true sz=1}\n";

        var desks = TargetDeskResolver.parseDesks(dump, topo, topo.generation());
        assertEquals(2, desks.size());

        var resolver = new TargetDeskResolver();
        resolver.updateCache(desks, topo.generation());
        String map = resolver.formatDisplayDeskMap();
        assertFalse("Obsolete d21 must be excluded from DisplayDeskMap", map.contains("d21"));
        assertTrue(map.contains("d140=[#54551(vis)]"));
        assertTrue(map.contains("d141=[#54557(vis)]"));

        // Correlated native addDeskActivationChanges updates active displays and ignores obsolete displays!
        resolver.recordCorrelatedDeskActivation(21, 99999, topo);
        resolver.recordCorrelatedDeskActivation(141, 54557, topo);
        assertFalse(resolver.formatDisplayDeskMap().contains("d21"));
        assertEquals(54557, resolver.resolveTargetDesk(141, -1).desk().deskId());
    }
}
