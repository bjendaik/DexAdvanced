package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class LegacyResetExperimentTest {

    private static List<MiracastPlatform.Screen> screens(int phonePowerState) {
        return List.of(
                new MiracastPlatform.Screen(0, "local:4630946446063464833", "Built-in", 1, 0, 1080, 2340, 450, 120f, phonePowerState, 0, 0),
                new MiracastPlatform.Screen(131, "hdmi:wired-a", "Wired", MiracastPlatform.TYPE_WIRED, 131, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(132, "wifi:wireless-b", "Wifi", MiracastPlatform.TYPE_WIFI, 132, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        );
    }

    @Test public void masterSwitchOffIgnoresAllStoredExperimentalSettings() {
        var storedButDisabled = new LegacyResetExperiment.Config(
                false, true, LegacyResetExperiment.ResetTargetChoice.DISPLAY_0);
        var res = LegacyResetExperiment.resolve(storedButDisabled, Boolean.FALSE, Boolean.FALSE, screens(Display.STATE_OFF));
        assertFalse(res.experimentEnabled());
        assertEquals(LegacyResetExperiment.TriggerMode.EDGE_TRIGGERED, res.requestedTrigger());
        assertEquals(LegacyResetExperiment.TriggerMode.EDGE_TRIGGERED, res.effectiveTrigger());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.EXTERNAL, res.requestedTarget());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.EXTERNAL, res.effectiveTarget());
        assertEquals(131, res.resolvedDisplayId());
        assertEquals("hdmi:wired-a", res.resolvedUniqueId());
        assertTrue(res.routeVerified());
        assertFalse(res.usesImmediateReset());
        assertFalse(res.usesLegacyPhoneDisplay());
    }

    @Test public void supportsAllFourIndependentConfigurationsWhenPhonePointerOff() {
        var s = screens(Display.STATE_OFF); // Display 0 powered OFF is still valid when excluded from topology!
        // 1. Edge-triggered + External
        var c1 = LegacyResetExperiment.resolve(
                new LegacyResetExperiment.Config(true, false, LegacyResetExperiment.ResetTargetChoice.EXTERNAL),
                Boolean.FALSE, Boolean.FALSE, s);
        assertEquals(LegacyResetExperiment.TriggerMode.EDGE_TRIGGERED, c1.effectiveTrigger());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.EXTERNAL, c1.effectiveTarget());
        assertTrue(c1.routeVerified());

        // 2. Immediate + External
        var c2 = LegacyResetExperiment.resolve(
                new LegacyResetExperiment.Config(true, true, LegacyResetExperiment.ResetTargetChoice.EXTERNAL),
                Boolean.FALSE, Boolean.FALSE, s);
        assertEquals(LegacyResetExperiment.TriggerMode.IMMEDIATE_ON_DRAG_START, c2.effectiveTrigger());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.EXTERNAL, c2.effectiveTarget());
        assertTrue(c2.routeVerified());

        // 3. Edge-triggered + Display 0
        var c3 = LegacyResetExperiment.resolve(
                new LegacyResetExperiment.Config(true, false, LegacyResetExperiment.ResetTargetChoice.DISPLAY_0),
                Boolean.FALSE, Boolean.FALSE, s);
        assertEquals(LegacyResetExperiment.TriggerMode.EDGE_TRIGGERED, c3.effectiveTrigger());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.DISPLAY_0, c3.effectiveTarget());
        assertEquals(0, c3.resolvedDisplayId());
        assertEquals("local:4630946446063464833", c3.resolvedUniqueId());
        assertEquals("OFF", c3.phoneDisplayPowerState());
        assertTrue(c3.routeVerified());

        // 4. Immediate + Display 0 (even if phone screen is powered ON, topology exclusion governs eligibility!)
        var c4 = LegacyResetExperiment.resolve(
                new LegacyResetExperiment.Config(true, true, LegacyResetExperiment.ResetTargetChoice.DISPLAY_0),
                Boolean.FALSE, Boolean.FALSE, screens(Display.STATE_ON));
        assertTrue(c4.usesImmediateReset());
        assertTrue(c4.usesLegacyPhoneDisplay());
        assertEquals("ON", c4.phoneDisplayPowerState());
        assertTrue(c4.routeVerified());
    }

    @Test public void phonePointerOnOverridesDisplay0ToExternalAndFailsClosedWhenTopologyInvalid() {
        var cfg = new LegacyResetExperiment.Config(true, true, LegacyResetExperiment.ResetTargetChoice.DISPLAY_0);

        // Phone Pointer ON -> effective target MUST become External.
        var onRes = LegacyResetExperiment.resolve(cfg, Boolean.TRUE, Boolean.TRUE, screens(Display.STATE_ON));
        assertEquals(LegacyResetExperiment.ResetTargetChoice.DISPLAY_0, onRes.requestedTarget());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.EXTERNAL, onRes.effectiveTarget());
        assertEquals(131, onRes.resolvedDisplayId());
        assertTrue(onRes.failureReason().contains("phone_pointer_on"));

        // Phone Pointer OFF but phone still in topology -> fail closed (NO substitution to external!).
        var inTopo = LegacyResetExperiment.resolve(cfg, Boolean.FALSE, Boolean.TRUE, screens(Display.STATE_ON));
        assertFalse(inTopo.routeVerified());
        assertEquals(LegacyResetExperiment.ResetTargetChoice.DISPLAY_0, inTopo.effectiveTarget());
        assertEquals("display0_still_in_pointer_topology", inTopo.failureReason());

        // Topology unknown -> fail closed!
        var unknownTopo = LegacyResetExperiment.resolve(cfg, Boolean.FALSE, null, screens(Display.STATE_OFF));
        assertFalse(unknownTopo.routeVerified());
        assertEquals("phone_topology_membership_unknown", unknownTopo.failureReason());

        // Missing or non-local uniqueId on display 0 -> fail closed!
        var badUidScreens = List.of(
                new MiracastPlatform.Screen(0, "virtual:fake", "Built-in", 1, 0, 1080, 2340, 450, 120f, Display.STATE_OFF, 0, 0),
                new MiracastPlatform.Screen(131, "hdmi:wired-a", "Wired", MiracastPlatform.TYPE_WIRED, 131, 1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        );
        var badUid = LegacyResetExperiment.resolve(cfg, Boolean.FALSE, Boolean.FALSE, badUidScreens);
        assertFalse(badUid.routeVerified());
        assertEquals("display0_unique_id_not_local", badUid.failureReason());
    }

    @Test public void persistsAndParsesConfigSafelyDefaultingOff() {
        assertFalse(LegacyResetExperiment.parseConfig(null).enabled());
        assertFalse(LegacyResetExperiment.parseConfig("").enabled());
        assertFalse(LegacyResetExperiment.parseConfig("{\"schema\":99,\"enabled\":true}").enabled());
        var orig = new LegacyResetExperiment.Config(true, false, LegacyResetExperiment.ResetTargetChoice.DISPLAY_0);
        var parsed = LegacyResetExperiment.parseConfig(orig.toJson());
        assertEquals(orig, parsed);
        var ext = new LegacyResetExperiment.Config(true, true, LegacyResetExperiment.ResetTargetChoice.EXTERNAL);
        assertEquals(ext, LegacyResetExperiment.parseConfig(ext.toJson()));
    }
}
