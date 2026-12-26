package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class IndependentResetDisplayResolverTest {

    private static List<MiracastPlatform.Screen> activeExternalScreens() {
        return List.of(
                new MiracastPlatform.Screen(0, "local:phone-0", "Built-in", 1, 0,
                        1080, 2340, 450, 120f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(140, "hdmi:wired-a", "Wired", MiracastPlatform.TYPE_WIRED, 140,
                        1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(141, "wifi:wireless-b", "Wifi", MiracastPlatform.TYPE_WIFI, 141,
                        1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        );
    }

    @Test public void rejectsSystemOwnedStaleOffAndInTopologyLogicalDisplaysWithoutHardcoding() {
        String dumpsysDisplay = """
                Logical Displays: size=5
                  Display 0:
                    mDisplayId=0
                    mLayerStack=0
                    mDisplayInfo=DisplayInfo{"Built-in Screen", displayId 0, uniqueId "local:phone-0", real 1080 x 2340, type INTERNAL, state ON, FLAG_SECURE}
                  Display 21:
                    mDisplayId=21
                    mLayerStack=21
                    mDisplayInfo=DisplayInfo{"Samsung Dex Hidden", displayId 21, uniqueId "virtual:com.sec.android.desktopmode.uiservice,1000,DexHidden,0", real 1920 x 1080, type VIRTUAL, state ON, ownerPackageName com.sec.android.desktopmode.uiservice, FLAG_PRIVATE}
                  Display 23:
                    mDisplayId=23
                    mLayerStack=23
                    mDisplayInfo=DisplayInfo{"SmartView Aux", displayId 23, uniqueId "virtual:com.samsung.android.smartmirroring,1000,Aux,0", real 1280 x 720, type VIRTUAL, state OFF, ownerPackageName com.samsung.android.smartmirroring, FLAG_PRIVATE}
                  Display 140:
                    mDisplayId=140
                    mLayerStack=140
                    mDisplayInfo=DisplayInfo{"HDMI", displayId 140, uniqueId "hdmi:wired-a", real 1920 x 1080, type EXTERNAL, state ON}
                  Display 141:
                    mDisplayId=141
                    mLayerStack=141
                    mDisplayInfo=DisplayInfo{"Wireless DeX", displayId 141, uniqueId "wifi:wireless-b", real 1920 x 1080, type WIFI, state ON}
                """;
        String dumpsysInput = """
                Viewports:
                  DisplayViewport{type=INTERNAL, valid=true, isActive=true, displayId=0, uniqueId=local:phone-0}
                  DisplayViewport{type=EXTERNAL, valid=true, isActive=true, displayId=140, uniqueId=hdmi:wired-a}
                  DisplayViewport{type=EXTERNAL, valid=true, isActive=true, displayId=141, uniqueId=wifi:wireless-b}
                """;

        var parsed = IndependentResetDisplayResolver.parseDumpsysDisplay(dumpsysDisplay);
        assertEquals(5, parsed.size());

        var result = IndependentResetDisplayResolver.evaluateExistingDisplays(
                parsed,
                activeExternalScreens(),
                dumpsysInput,
                Map.of(),
                (s, id) -> id == 0 || id == 140 || id == 141,
                "com.dexadvanced.lab");

        assertFalse(result.hasCandidate());
        assertEquals(2, result.evaluations().size());
        assertTrue(result.summary().contains("d21("));
        assertTrue(result.summary().contains("foreign_owner:com.sec.android.desktopmode.uiservice"));
        assertTrue(result.summary().contains("d23("));
        assertTrue(result.summary().contains("power_state_off"));
    }

    @Test public void rejectsCandidateInsidePointerTopologyOrMissingActiveViewport() {
        var cand = new IndependentResetDisplayResolver.LogicalDisplayInfo(
                55, "virtual:custom-aux-55", "Aux Canvas", "VIRTUAL", "", "ON", true, 55, 0, 64, 64);

        String dumpWithActiveVp = """
                Viewports:
                  DisplayViewport{type=VIRTUAL, valid=true, isActive=true, displayId=55, uniqueId=virtual:custom-aux-55}
                """;

        // Inside pointer topology -> REJECT
        var inTopo = IndependentResetDisplayResolver.evaluateExistingDisplays(
                List.of(cand), activeExternalScreens(), dumpWithActiveVp, Map.of(),
                (s, id) -> Boolean.TRUE, "com.dexadvanced.lab");
        assertFalse(inTopo.hasCandidate());
        assertTrue(inTopo.summary().contains("in_pointer_topology"));

        // Unknown topology -> REJECT
        var unknownTopo = IndependentResetDisplayResolver.evaluateExistingDisplays(
                List.of(cand), activeExternalScreens(), dumpWithActiveVp, Map.of(),
                (s, id) -> null, "com.dexadvanced.lab");
        assertFalse(unknownTopo.hasCandidate());
        assertTrue(unknownTopo.summary().contains("topology_membership_unknown"));

        // Missing viewport -> REJECT
        var noVp = IndependentResetDisplayResolver.evaluateExistingDisplays(
                List.of(cand), activeExternalScreens(), "Viewports:\n", Map.of(),
                (s, id) -> Boolean.FALSE, "com.dexadvanced.lab");
        assertFalse(noVp.hasCandidate());
        assertTrue(noVp.summary().contains("no_input_viewport"));

        // Desktop-mode window display -> REJECT
        var desktopMeta = Map.of(55, new IndependentResetDisplayResolver.WindowDisplayMeta(55, true, false, false));
        var desktopReject = IndependentResetDisplayResolver.evaluateExistingDisplays(
                List.of(cand), activeExternalScreens(), dumpWithActiveVp, desktopMeta,
                (s, id) -> Boolean.FALSE, "com.dexadvanced.lab");
        assertFalse(desktopReject.hasCandidate());
        assertTrue(desktopReject.summary().contains("desktop_mode_display"));

        // Clean, non-system, out-of-topology, active viewport, no tasks/desktop -> ELIGIBLE
        var ok = IndependentResetDisplayResolver.evaluateExistingDisplays(
                List.of(cand), activeExternalScreens(), dumpWithActiveVp, Map.of(),
                (s, id) -> Boolean.FALSE, "com.dexadvanced.lab");
        assertTrue(ok.hasCandidate());
        assertEquals(55, ok.selected().displayId());
        assertTrue(ok.summary().contains("ELIGIBLE"));
    }

    @Test public void parsesWindowDisplaysDesktopAndTaskMetadata() {
        String winDump = """
                Display #140 (init=1920x1080):
                  mDesktopModeEnabled=true
                  * Task{abc #54562}
                Display #77 (init=64x64):
                  mLayerStack=77
                """;
        var meta = IndependentResetDisplayResolver.parseWindowDisplays(winDump, "");
        assertTrue(meta.get(140).desktopModeSupported());
        assertTrue(meta.get(140).hasActiveTasks());
        assertFalse(meta.get(77).desktopModeSupported());
        assertFalse(meta.get(77).hasActiveTasks());
    }
}
