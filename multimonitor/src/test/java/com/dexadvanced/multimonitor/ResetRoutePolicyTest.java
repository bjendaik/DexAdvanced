package com.dexadvanced.multimonitor;

import android.view.Display;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class ResetRoutePolicyTest {

    private static List<MiracastPlatform.Screen> dualDexScreens(int phonePowerState) {
        return List.of(
                new MiracastPlatform.Screen(0, "local:4630946446063464833", "Built-in", 1, 0,
                        1080, 2340, 450, 120f, phonePowerState, 0, 0),
                new MiracastPlatform.Screen(140, "hdmi:wired-a", "Wired", MiracastPlatform.TYPE_WIRED, 140,
                        1920, 1080, 160, 60f, Display.STATE_ON, 0, 0),
                new MiracastPlatform.Screen(141, "wifi:wireless-b", "Wifi", MiracastPlatform.TYPE_WIFI, 141,
                        1920, 1080, 160, 60f, Display.STATE_ON, 0, 0)
        );
    }

    @Test public void dev2ProtectedBaselineConstantsAndPayloadRemainExact() {
        assertEquals(2, EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP);
        assertEquals(0.5f, EdgeTriggerGeometry.MIN_APPROACH_DP, 0.0001f);
        assertEquals(4f, EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, 0.0001f);
        assertEquals(24f, EdgeTriggerGeometry.REARM_HYSTERESIS_DP, 0.0001f);
        assertEquals(20L, WindowDragAssist.EDGE_POLL_MS);
        assertEquals(100L, WindowDragAssist.RESET_DEBOUNCE_MS);
        assertEquals(
                "{\"id\":1,\"command\":\"updateTimeBase\"}\n{\"id\":1,\"command\":\"inject\",\"events\":[2,0,1,0,0,0]}\n",
                WindowDragAssist.RESET);
        assertTrue(WindowDragAssist.REGISTER.contains("\"DexAdvanced Drag Reset\""));
        assertTrue(WindowDragAssist.REGISTER.contains("\"vid\":6353"));
        assertTrue(WindowDragAssist.REGISTER.contains("\"pid\":57005"));
        assertTrue(WindowDragAssist.REGISTER.contains("\"port\":\"dexadvanced-window-drag-reset\""));
        assertEquals(0, WindowDragAssist.parseResetDelayMs("{\"schema\":1,\"enabled\":true}"));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.PHONE));
    }

    @Test public void phonePointerOffPreservesVerifiedDev11Display0RouteRegardlessOfPhoneScreenPower() {
        for (int state : new int[]{Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_ON}) {
            var decision = ResetRoutePolicy.select(
                    ResetRoutePolicy.PolicyConfig.DEFAULT,
                    Boolean.FALSE,
                    Boolean.FALSE,
                    dualDexScreens(state),
                    ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED);
            assertEquals(ResetRoutePolicy.RouteKind.DISPLAY_0, decision.routeKind());
            assertTrue(decision.usesDisplay0());
            assertTrue(decision.routeVerified());
            assertEquals(0, decision.displayId());
            assertEquals("local:4630946446063464833", decision.uniqueId());
            assertEquals("", decision.failureReason());
            assertFalse(decision.dev2BaselineForced());
        }
    }

    @Test public void phonePointerOffFallsBackToDev2WhenDisplay0TopologyUnknownOrIncluded() {
        var unknownTopo = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                Boolean.FALSE,
                null,
                dualDexScreens(Display.STATE_OFF),
                ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, unknownTopo.routeKind());
        assertEquals(140, unknownTopo.displayId());
        assertEquals("hdmi:wired-a", unknownTopo.uniqueId());
        assertEquals("phone_topology_membership_unknown", unknownTopo.failureReason());

        var stillInTopo = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                Boolean.FALSE,
                Boolean.TRUE,
                dualDexScreens(Display.STATE_ON),
                ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, stillInTopo.routeKind());
        assertEquals("display0_still_in_pointer_topology", stillInTopo.failureReason());
    }

    @Test public void phonePointerOnSelectsIndependentDisplayOnlyWhenFullyVerified() {
        var verifiedInd = ResetRoutePolicy.IndependentDisplayState.verified(
                ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL,
                25,
                "virtual:com.android.shell,2000,DexAdvanced Reset Display,0",
                true);
        var ok = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                Boolean.TRUE,
                Boolean.TRUE,
                dualDexScreens(Display.STATE_ON),
                verifiedInd);
        assertEquals(ResetRoutePolicy.RouteKind.INDEPENDENT_DISPLAY, ok.routeKind());
        assertTrue(ok.usesIndependentDisplay());
        assertTrue(ok.routeVerified());
        assertEquals(25, ok.displayId());
        assertEquals("virtual:com.android.shell,2000,DexAdvanced Reset Display,0", ok.uniqueId());
        assertEquals("", ok.failureReason());

        // Unverified or unavailable independent display falls back cleanly to protected DEV2 external.
        var unverified = ResetRoutePolicy.IndependentDisplayState.unverified(
                ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL,
                25,
                "virtual:com.android.shell,2000,DexAdvanced Reset Display,0",
                true,
                Boolean.FALSE,
                "input_viewport_missing");
        var fallback = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                Boolean.TRUE,
                Boolean.TRUE,
                dualDexScreens(Display.STATE_ON),
                unverified);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, fallback.routeKind());
        assertEquals(140, fallback.displayId());
        assertEquals("hdmi:wired-a", fallback.uniqueId());
        assertEquals("input_viewport_missing", fallback.failureReason());

        // Independent display inside pointer topology is rejected!
        var inTopoInd = new ResetRoutePolicy.IndependentDisplayState(
                ResetRoutePolicy.IndependentDisplayStatus.AVAILABLE,
                ResetRoutePolicy.IndependentDisplayType.EXISTING_LOGICAL,
                21, "virtual:other", false, Boolean.TRUE, true, "");
        assertFalse(inTopoInd.usable());
        var rejectedTopo = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                Boolean.TRUE,
                Boolean.TRUE,
                dualDexScreens(Display.STATE_ON),
                inTopoInd);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, rejectedTopo.routeKind());

        // Independent display masquerading as Display 0 or external display is rejected!
        var fakeDisplay0 = ResetRoutePolicy.IndependentDisplayState.verified(
                ResetRoutePolicy.IndependentDisplayType.EXISTING_LOGICAL,
                21, "local:4630946446063464833", false);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL,
                ResetRoutePolicy.select(ResetRoutePolicy.PolicyConfig.DEFAULT,
                        Boolean.TRUE, Boolean.TRUE, dualDexScreens(Display.STATE_ON), fakeDisplay0).routeKind());
        var fakeExternal = ResetRoutePolicy.IndependentDisplayState.verified(
                ResetRoutePolicy.IndependentDisplayType.EXISTING_LOGICAL,
                140, "hdmi:wired-a", false);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL,
                ResetRoutePolicy.select(ResetRoutePolicy.PolicyConfig.DEFAULT,
                        Boolean.TRUE, Boolean.TRUE, dualDexScreens(Display.STATE_ON), fakeExternal).routeKind());
    }

    @Test public void unknownPhonePointerSettingFallsBackSafelyToDev2() {
        var decision = ResetRoutePolicy.select(
                ResetRoutePolicy.PolicyConfig.DEFAULT,
                null,
                Boolean.FALSE,
                dualDexScreens(Display.STATE_OFF),
                ResetRoutePolicy.IndependentDisplayState.NOT_NEEDED);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, decision.routeKind());
        assertEquals("phone_pointer_setting_unknown", decision.failureReason());
    }

    @Test public void developerDev2BaselineOverrideForcesOriginalDev2RegardlessOfPhonePointer() {
        var forced = new ResetRoutePolicy.PolicyConfig(true);
        var ind = ResetRoutePolicy.IndependentDisplayState.verified(
                ResetRoutePolicy.IndependentDisplayType.DEDICATED_VIRTUAL,
                25, "virtual:com.android.shell,2000,DexAdvanced Reset Display,0", true);

        var offRes = ResetRoutePolicy.select(forced, Boolean.FALSE, Boolean.FALSE, dualDexScreens(Display.STATE_OFF), ind);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, offRes.routeKind());
        assertTrue(offRes.dev2BaselineForced());
        assertEquals(140, offRes.displayId());
        assertEquals("hdmi:wired-a", offRes.uniqueId());

        var onRes = ResetRoutePolicy.select(forced, Boolean.TRUE, Boolean.TRUE, dualDexScreens(Display.STATE_ON), ind);
        assertEquals(ResetRoutePolicy.RouteKind.DEV2_EXTERNAL, onRes.routeKind());
        assertTrue(onRes.dev2BaselineForced());
        assertEquals(140, onRes.displayId());
    }

    @Test public void parsesPersistsAndMigratesLegacyExperimentConfigSafely() {
        assertFalse(ResetRoutePolicy.parseConfig(null).forceDev2Baseline());
        assertFalse(ResetRoutePolicy.parseConfig("").forceDev2Baseline());
        assertFalse(ResetRoutePolicy.parseConfig("{\"schema\":99,\"forceDev2Baseline\":true}").forceDev2Baseline());
        var forced = new ResetRoutePolicy.PolicyConfig(true);
        assertEquals(forced, ResetRoutePolicy.parseConfig(forced.toJson()));
        var def = new ResetRoutePolicy.PolicyConfig(false);
        assertEquals(def, ResetRoutePolicy.parseConfig(def.toJson()));

        // Legacy DEV10/DEV11 experiment config migrates cleanly to automatic routing (default DEV12 policy).
        var migrated = ResetRoutePolicy.migrateLegacyConfig(
                "{\"schema\":1,\"enabled\":true,\"immediateOnDragStart\":true,\"target\":\"display0\"}");
        assertFalse(migrated.forceDev2Baseline());
    }
}
