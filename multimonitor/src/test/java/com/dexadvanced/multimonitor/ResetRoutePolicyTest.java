package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Focused regression tests for DEV12 Display 0-only stabilization and Phone Pointer mutual exclusion.
 */
public final class ResetRoutePolicyTest {
    private static final int DISPLAY_STATE_OFF = 1;
    private static final int DISPLAY_STATE_ON = 2;
    private static final int DISPLAY_STATE_DOZE = 3;
    private static final int DISPLAY_FLAG_PRIVATE = 1 << 2;

    private static List<MiracastPlatform.Screen> standardScreens(int phoneState) {
        return List.of(
                new MiracastPlatform.Screen(0, "local:4619827677550801152", "Phone", 1, 0,
                        1080, 2340, 450, 120f, phoneState, 0, 0),
                new MiracastPlatform.Screen(140, "hdmi:wired-dex", "Wired DeX", MiracastPlatform.TYPE_WIRED, 140,
                        1920, 1080, 160, 60f, DISPLAY_STATE_ON, 140, 0),
                new MiracastPlatform.Screen(141, "wifi:wireless-dex", "Wireless DeX", MiracastPlatform.TYPE_WIFI, 141,
                        1920, 1080, 160, 60f, DISPLAY_STATE_ON, 141, 0));
    }

    @Test public void preservesExactDev11ResetParametersAndFixed1000MsEdgeDelay() {
        assertEquals(2, EdgeTriggerGeometry.DEFAULT_THRESHOLD_DP);
        assertEquals(0.5f, EdgeTriggerGeometry.MIN_APPROACH_DP, 0.0001f);
        assertEquals(4f, EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, 0.0001f);
        assertEquals(24f, EdgeTriggerGeometry.REARM_HYSTERESIS_DP, 0.0001f);
        assertEquals(20L, WindowDragAssist.EDGE_POLL_MS);
        assertEquals(100L, WindowDragAssist.RESET_DEBOUNCE_MS);
        assertEquals(1000, WindowDragAssist.FIXED_EDGE_TRIGGER_DELAY_MS);
        assertEquals(1000, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, 0));
        assertEquals(1000, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, WindowDragAssist.ResetTarget.PHONE, 500));
        assertEquals(1000, WindowDragAssist.parseResetDelayMs("{\"schema\":1,\"enabled\":true,\"resetDelayMs\":0}"));
        assertTrue(WindowDragAssist.validResetDelayMs(1000));
        assertFalse(WindowDragAssist.validResetDelayMs(0));
        assertFalse(WindowDragAssist.validResetDelayMs(200));

        assertEquals(
                "{\"id\":1,\"command\":\"register\",\"name\":\"DexAdvanced Drag Reset\","
                        + "\"vid\":6353,\"pid\":57005,\"bus\":\"usb\",\"port\":\"dexadvanced-window-drag-reset\","
                        + "\"configuration\":[{\"type\":100,\"data\":[1,2]},{\"type\":101,\"data\":[272,273,274]},{\"type\":102,\"data\":[0,1]}]}",
                WindowDragAssist.REGISTER);
        assertEquals(
                "{\"id\":1,\"command\":\"updateTimeBase\"}\n"
                        + "{\"id\":1,\"command\":\"inject\",\"events\":[2,0,1,0,0,0]}\n",
                WindowDragAssist.RESET);
        assertEquals("edge_triggered", ResetRoutePolicy.RESET_TRIGGER_MODE);
        assertEquals("display0_legacy_phone", ResetRoutePolicy.RESET_TARGET);
        assertEquals(WindowDragAssist.ResetTarget.PHONE,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals(WindowDragAssist.ResetTarget.PHONE,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.AUTO));
    }

    @Test public void selectsDisplay0OnlyWhenPhonePointerOffAndOutsideTopologyRegardlessOfPowerState() {
        for (int state : new int[]{DISPLAY_STATE_ON, DISPLAY_STATE_OFF, DISPLAY_STATE_DOZE}) {
            var screens = standardScreens(state);
            var dec = ResetRoutePolicy.evaluate(true, Boolean.FALSE, Boolean.FALSE, screens);
            assertTrue("Expected Display 0 verified for state=" + state, dec.usesDisplay0());
            assertTrue(dec.assistanceRequested());
            assertTrue(dec.assistanceEffective());
            assertEquals(ResetRoutePolicy.BlockedReason.NONE, dec.blockedReason());
            assertEquals(0, dec.displayId());
            assertEquals("local:4619827677550801152", dec.uniqueId());
            assertTrue(dec.routeVerified());
            assertEquals("", dec.failureReason());
        }
        assertEquals("OFF", ResetRoutePolicy.formatDisplayPowerState(standardScreens(DISPLAY_STATE_OFF)));
        assertEquals("ON", ResetRoutePolicy.formatDisplayPowerState(standardScreens(DISPLAY_STATE_ON)));
        assertEquals("DOZE", ResetRoutePolicy.formatDisplayPowerState(standardScreens(DISPLAY_STATE_DOZE)));
    }

    @Test public void enforcesMutualExclusionWhenPhonePointerOnWithZeroExternalFallback() {
        var screens = standardScreens(DISPLAY_STATE_ON);
        var dec = ResetRoutePolicy.evaluate(true, Boolean.TRUE, Boolean.TRUE, screens);
        assertFalse(dec.usesDisplay0());
        assertFalse(dec.assistanceEffective());
        assertFalse(dec.routeVerified());
        assertEquals(ResetRoutePolicy.BlockedReason.PHONE_POINTER_ENABLED, dec.blockedReason());
        assertEquals(-1, dec.displayId());
        assertEquals("", dec.uniqueId());
        assertEquals("phone_pointer_enabled", dec.failureReason());

        // Even if phoneInTopology lags behind as FALSE while Phone Pointer setting is ON, must still block.
        var decLag = ResetRoutePolicy.evaluate(true, Boolean.TRUE, Boolean.FALSE, screens);
        assertFalse(decLag.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.PHONE_POINTER_ENABLED, decLag.blockedReason());

        // Hot-path runtime reset guard must refuse unconditionally when Phone Pointer is ON.
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.TRUE, Boolean.FALSE, true, "local:4619827677550801152", 0));
    }

    @Test public void rejectsUnknownStatesTopologyInclusionAndMissingOrInvalidDisplay0WithoutExternalFallback() {
        var screens = standardScreens(DISPLAY_STATE_ON);

        // Phone Pointer state unknown -> reject, no external fallback.
        var unknownPtr = ResetRoutePolicy.evaluate(true, null, Boolean.FALSE, screens);
        assertFalse(unknownPtr.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.PHONE_POINTER_STATE_UNKNOWN, unknownPtr.blockedReason());
        assertEquals(-1, unknownPtr.displayId());
        assertEquals("", unknownPtr.uniqueId());

        // Topology membership unknown -> reject, no external fallback.
        var unknownTopo = ResetRoutePolicy.evaluate(true, Boolean.FALSE, null, screens);
        assertFalse(unknownTopo.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.RESET_ROUTE_UNVERIFIED, unknownTopo.blockedReason());
        assertEquals("phone_topology_membership_unknown", unknownTopo.failureReason());
        assertEquals(-1, unknownTopo.displayId());

        // Display 0 still in pointer topology -> reject, no external fallback.
        var inTopo = ResetRoutePolicy.evaluate(true, Boolean.FALSE, Boolean.TRUE, screens);
        assertFalse(inTopo.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.PHONE_IN_POINTER_TOPOLOGY, inTopo.blockedReason());
        assertEquals(-1, inTopo.displayId());

        // Physical Display 0 missing (only wired + wireless present) -> suspend, NEVER fall back to external!
        var noPhone = List.of(screens.get(1), screens.get(2));
        var missingD0 = ResetRoutePolicy.evaluate(true, Boolean.FALSE, Boolean.FALSE, noPhone);
        assertFalse(missingD0.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.DISPLAY_0_UNAVAILABLE, missingD0.blockedReason());
        assertEquals(-1, missingD0.displayId());
        assertEquals("", missingD0.uniqueId());
        assertNull(ResetRoutePolicy.findPhysicalDisplay0(noPhone));

        // Private Display 0 or non-local uniqueId -> reject, no external fallback.
        var privatePhone = new MiracastPlatform.Screen(0, "local:priv", "Phone", 1, 0,
                1080, 2340, 450, 120f, DISPLAY_STATE_ON, 0, DISPLAY_FLAG_PRIVATE);
        assertNull(ResetRoutePolicy.findPhysicalDisplay0(List.of(privatePhone, screens.get(1))));

        var badUidPhone = new MiracastPlatform.Screen(0, "virtual:phone-0", "Phone", 1, 0,
                1080, 2340, 450, 120f, DISPLAY_STATE_ON, 0, 0);
        var badUid = ResetRoutePolicy.evaluate(true, Boolean.FALSE, Boolean.FALSE,
                List.of(badUidPhone, screens.get(1), screens.get(2)));
        assertFalse(badUid.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.RESET_ROUTE_UNVERIFIED, badUid.blockedReason());
        assertEquals("display0_unique_id_not_local", badUid.failureReason());

        // Feature disabled while Phone Pointer OFF -> FEATURE_DISABLED.
        var disabled = ResetRoutePolicy.evaluate(false, Boolean.FALSE, Boolean.FALSE, screens);
        assertFalse(disabled.usesDisplay0());
        assertEquals(ResetRoutePolicy.BlockedReason.FEATURE_DISABLED, disabled.blockedReason());
    }

    @Test public void hotPathGuardRejectsExternalAndUnverifiedTargetsAndAllowsVerifiedDisplay0Only() {
        assertTrue(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, Boolean.FALSE, true, "local:4619827677550801152", 0));
        // Reject external display ID / unique ID (no DEV2 runtime execution).
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, Boolean.FALSE, true, "hdmi:wired-dex", 140));
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, Boolean.FALSE, true, "local:4619827677550801152", 140));
        // Reject unowned route or unknown phone/topology states.
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, Boolean.FALSE, false, "local:4619827677550801152", 0));
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                null, Boolean.FALSE, true, "local:4619827677550801152", 0));
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, null, true, "local:4619827677550801152", 0));
        assertFalse(ResetRoutePolicy.canAttemptWindowDragReset(
                Boolean.FALSE, Boolean.TRUE, true, "local:4619827677550801152", 0));
    }

    @Test public void startupMigrationAndUiToggleLockRules() {
        // Older config with both Phone Pointer ON and drag enabled -> Phone Pointer takes priority!
        assertFalse(ResetRoutePolicy.resolveStartupPreferredEnabled(true, Boolean.TRUE));
        assertTrue(ResetRoutePolicy.shouldPersistDisabledOnPhonePointer(true, false, Boolean.TRUE));
        assertTrue(ResetRoutePolicy.shouldPersistDisabledOnPhonePointer(false, true, Boolean.TRUE));
        assertFalse(ResetRoutePolicy.shouldPersistDisabledOnPhonePointer(false, false, Boolean.TRUE));

        // Never silently enable if user previously disabled drag assist, even when Phone Pointer is OFF.
        assertFalse(ResetRoutePolicy.resolveStartupPreferredEnabled(false, Boolean.FALSE));
        assertTrue(ResetRoutePolicy.resolveStartupPreferredEnabled(true, Boolean.FALSE));
        assertFalse(ResetRoutePolicy.resolveStartupPreferredEnabled(false, null));

        // UI toggle locked when Phone Pointer ON (1) or unknown (-1); unlocked only when OFF (0).
        assertTrue(ResetRoutePolicy.isDragToggleUnlocked(0));
        assertFalse(ResetRoutePolicy.isDragToggleUnlocked(1));
        assertFalse(ResetRoutePolicy.isDragToggleUnlocked(-1));

        // Display 0-only target uniqueId resolution rejects EXTERNAL completely.
        var screens = standardScreens(DISPLAY_STATE_ON);
        assertEquals("local:4619827677550801152",
                WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.PHONE));
        assertEquals("", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL));
        assertNotNull(ResetRoutePolicy.findPhysicalDisplay0(screens));
    }

    @Test public void fixed1000MsEdgeDwellCancelsOnLeaveOrDragEndAndTriggersOncePerGesture() {
        var tiles = List.of(
                new EdgeTriggerGeometry.DexTile(140, 0f, 0f, 1920f, 1080f, 1920, 1080, MiracastPlatform.TYPE_WIRED),
                new EdgeTriggerGeometry.DexTile(141, 1920f, 0f, 1920f, 1080f, 1920, 1080, MiracastPlatform.TYPE_WIFI));
        var edges = EdgeTriggerGeometry.sharedDexEdges(tiles, EdgeTriggerGeometry.EDGE_TOUCH_TOLERANCE_DP, false);
        assertEquals(2, edges.size());
        int delayMs = WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, WindowDragAssist.ResetTarget.PHONE, 0);
        assertEquals(1000, delayMs);

        // 1. Leave edge before 1000ms -> cancels timer, no reset; re-entering requires fresh 1000ms dwell.
        var tracker = new EdgeTriggerGeometry.Tracker();
        tracker.onDragStarted();
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(140, 1000f, 540f, edges, 100L, delayMs).action());
        var armed1 = tracker.evaluateSampleWithDelay(140, 1919f, 540f, edges, 200L, delayMs);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.ARMED, armed1.action());
        assertEquals(1000, armed1.delayMs());
        // Still inside 2dp edge at +999ms -> must NOT trigger yet.
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluatePending(140, 1919f, 540f, 1199L).action());
        // Pull away from 2dp edge before 1000ms -> CANCELLED.
        var leftEarly = tracker.evaluatePending(140, 1910f, 540f, 1199L);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.CANCELLED, leftEarly.action());
        assertEquals("left_edge_zone", leftEarly.reason());
        assertNull(tracker.pendingEdge());

        // Re-enter edge zone -> arms a fresh 1000ms timer, holds full 1000ms -> TRIGGERED once.
        var armed2 = tracker.evaluateSampleWithDelay(140, 1919f, 540f, edges, 1300L, delayMs);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.ARMED, armed2.action());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluatePending(140, 1919f, 540f, 2299L).action());
        var triggered = tracker.evaluatePending(140, 1919f, 540f, 2300L);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.TRIGGERED, triggered.action());
        assertEquals(1000L, triggered.elapsedMs());

        // Crossing back and forth and dwelling >1000ms again in the same gesture must NOT fire a second reset!
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(141, 1960f, 540f, edges, 2500L, delayMs).action());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(141, 1921f, 540f, edges, 2600L, delayMs).action());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(141, 1921f, 540f, edges, 4000L, delayMs).action());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(140, 1850f, 540f, edges, 4100L, delayMs).action());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                tracker.evaluateSampleWithDelay(140, 1919f, 540f, edges, 4200L, delayMs).action());
        assertNull(tracker.pendingEdge());

        // 2. Ending drag before 1000ms cancels the pending timer and produces zero reset.
        var dragEndTracker = new EdgeTriggerGeometry.Tracker();
        dragEndTracker.onDragStarted();
        dragEndTracker.evaluateSampleWithDelay(140, 1000f, 540f, edges, 100L, delayMs);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.ARMED,
                dragEndTracker.evaluateSampleWithDelay(140, 1919f, 540f, edges, 200L, delayMs).action());
        var cancelledEnd = dragEndTracker.cancelPending(700L, "drag_end");
        assertNotNull(cancelledEnd);
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.CANCELLED, cancelledEnd.action());
        dragEndTracker.onDragEnded();
        assertNull(dragEndTracker.pendingEdge());
        assertEquals(EdgeTriggerGeometry.EdgeEvalAction.NONE,
                dragEndTracker.evaluatePending(140, 1919f, 540f, 2000L).action());

        // 3. PointerChoreographer "Window drag finished" alone does NOT terminate active WM Shell drag.
        var diag = new EdgeSnapDiagnostics();
        diag.beginDragSession(1_000L, "delayMs=1000", "d140, d141");
        diag.ingestLogLine("1.005  1000  1000 D ResizeTaskPositioner: onDragPositioningStart taskId=54562 displayId=140 ctrlType=0",
                1_005L, 1_005L);
        diag.record(EdgeSnapDiagnostics.EventType.VIRTUAL_MOUSE_RESET, 2_050L, 2_050L,
                140, 141, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, "result=ok delayMs=1000");
        diag.ingestLogLine("2.055  1000  1000 I PointerChoreographer: Window drag finished", 2_055L, 2_055L);
        assertTrue("Active native WM Shell drag must remain active after early PointerChoreographer finish",
                diag.hasActiveNativeDrag(2_500L));
        diag.ingestLogLine("3.500  1000  1000 D ResizeTaskPositioner: onDragPositioningEnd taskId=54562 displayId=141 x=500 y=200",
                3_500L, 3_500L);
        assertFalse("Native drag must end once real WM Shell onDragPositioningEnd is observed",
                diag.hasActiveNativeDrag(3_550L));
    }
}
