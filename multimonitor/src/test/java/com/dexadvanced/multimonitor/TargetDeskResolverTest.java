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
}
