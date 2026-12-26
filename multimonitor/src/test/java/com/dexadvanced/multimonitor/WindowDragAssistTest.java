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

    @Test public void modeIsolationFlagsAndValidation() {
        var full = WindowDragAssist.Mode.fromCode(WindowDragAssist.MODE_FULL);
        assertTrue(full.usesCompat);
        assertTrue(full.usesReset);

        var compatOnly = WindowDragAssist.Mode.fromCode(WindowDragAssist.MODE_COMPAT_ONLY);
        assertTrue(compatOnly.usesCompat);
        assertFalse(compatOnly.usesReset);

        var resetOnly = WindowDragAssist.Mode.fromCode(WindowDragAssist.MODE_RESET_ONLY);
        assertFalse(resetOnly.usesCompat);
        assertTrue(resetOnly.usesReset);
        assertTrue(resetOnly.injectsReset);

        var routeOnly = WindowDragAssist.Mode.fromCode(WindowDragAssist.MODE_ROUTE_ONLY);
        assertFalse(routeOnly.usesCompat);
        assertTrue(routeOnly.usesReset);
        assertFalse(routeOnly.injectsReset);

        assertTrue(full.injectsReset);
        assertFalse(compatOnly.injectsReset);

        try {
            WindowDragAssist.Mode.fromCode(99);
            fail("Expected IllegalArgumentException for invalid mode");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    @Test public void resetDelayValidationAndPhoneOffPreservesZeroMs() {
        assertTrue(WindowDragAssist.validResetDelayMs(0));
        assertTrue(WindowDragAssist.validResetDelayMs(200));
        assertTrue(WindowDragAssist.validResetDelayMs(500));
        assertTrue(WindowDragAssist.validResetDelayMs(1000));
        assertFalse(WindowDragAssist.validResetDelayMs(30));
        assertFalse(WindowDragAssist.validResetDelayMs(60));
        assertFalse(WindowDragAssist.validResetDelayMs(100));
        assertFalse(WindowDragAssist.validResetDelayMs(15));
        assertFalse(WindowDragAssist.validResetDelayMs(-1));
        assertFalse(WindowDragAssist.validResetDelayMs(250));

        // When display 0 is NOT in pointer topology, effective delay stays 0ms.
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, 200));
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, 500));
        // When display 0 IS in pointer topology (or unknown), configured delay applies.
        assertEquals(500, WindowDragAssist.effectiveResetDelayMs(Boolean.TRUE, 500));
        assertEquals(200, WindowDragAssist.effectiveResetDelayMs(null, 200));
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.TRUE, 15));
        assertEquals(1000, WindowDragAssist.parseResetDelayMs(WindowDragAssist.formatPreferenceWithDelay(true, 1000)));
        assertEquals(0, WindowDragAssist.parseResetDelayMs("{\"schema\":1,\"enabled\":true}"));
        assertEquals(0, WindowDragAssist.parseResetDelayMs("{\"schema\":1,\"enabled\":true,\"resetDelayMs\":30}"));
    }

    @Test public void trackerRouteOnlyAndPendingResetSuppressionAndFormatting() {
        var tracker = new WindowDragAssist.DragEventTracker();
        long now = System.currentTimeMillis();
        var start = new WindowDragAssist.DragEvent(WindowDragAssist.DragEventType.START, now, "notifyWindowDragStarted", false);

        // Route-only never injects reset.
        assertEquals(WindowDragAssist.DragDecision.NO_ACTION, tracker.evaluate(start, 1_000L, false, false));
        assertEquals(1L, tracker.snapshot().startEvents());
        assertEquals(0L, tracker.snapshot().resets());
        assertTrue(tracker.snapshot().recentEvents().contains("ROUTE_ONLY_NO_RESET"));

        // Duplicate while delayed reset is pending is suppressed.
        assertEquals(WindowDragAssist.DragDecision.SUPPRESSED_PENDING, tracker.evaluate(start, 1_200L, true, true));
        assertEquals(1L, tracker.snapshot().suppressed());

        // Cancelling pending reset records reason cleanly.
        tracker.onPendingCancelled("phone_topology_false");
        assertEquals(1L, tracker.snapshot().pendingCancelled());

        String formatted = tracker.snapshot().format(
                WindowDragAssist.Mode.ROUTE_ONLY, true, "d17:virtual:virtual:1234", 0, 2, 10, 1,
                Boolean.TRUE, WindowDragAssist.ResetTarget.ISOLATED_VIRTUAL, WindowDragAssist.ResetTarget.ISOLATED_VIRTUAL,
                0, 0, 17, "virtual:com.android.shell,2000,DexAdvanced Drag Reset Display,0", true,
                "true:DisplayViewport{...}", "false", "dexadvanced-window-drag-reset -> virtual:...",
                "Viewport displayId=17", "VERIFIED", "clean", "unavailable:SecurityException",
                "ok:IInputManager.getCursorPositionInLogicalDisplay(int)", "getCursorPositionInLogicalDisplay(1)",
                2, "dragTrack=true edgeTriggers=1 edgeSuppressed=0 samples=5 lastCursor=d2(1910,500) decision=trigger_2->3:RIGHT_d10dp");
        assertTrue(formatted.contains("mode=route_only"));
        assertTrue(formatted.contains("cursorApi=ok:IInputManager.getCursorPositionInLogicalDisplay(int)"));
        assertTrue(formatted.contains("sharedDexEdges=2"));
        assertTrue(formatted.contains("route=d17:virtual:virtual:1234"));
        assertTrue(formatted.contains("virtualDisplayId=17 virtualPrivate=true virtualInTopology=false"));
        assertTrue(formatted.contains("isolation=VERIFIED cleanupStatus=clean"));
        assertTrue(formatted.contains("buttonReleaseObserved=unavailable(no MONITOR_INPUT)"));
        assertTrue(formatted.contains("pendingCancelled=1"));
    }

    @Test public void isolatedVirtualDisplayVerificationAndFailClosedChecks() {
        assertEquals("DexAdvanced Reset Display", WindowDragAssist.VIRTUAL_DISPLAY_NAME);
        assertTrue(WindowDragAssist.isIsolatedResetDisplay(WindowDragAssist.VIRTUAL_DISPLAY_NAME, MiracastPlatform.TYPE_VIRTUAL));
        assertTrue(WindowDragAssist.isIsolatedResetDisplay(WindowDragAssist.LEGACY_VIRTUAL_DISPLAY_NAME, MiracastPlatform.TYPE_VIRTUAL));
        assertFalse(WindowDragAssist.isIsolatedResetDisplay(WindowDragAssist.VIRTUAL_DISPLAY_NAME, MiracastPlatform.TYPE_WIRED));
        assertFalse(WindowDragAssist.isIsolatedResetDisplay("Other Virtual", MiracastPlatform.TYPE_VIRTUAL));

        String uniqueId = "virtual:com.android.shell,2000,DexAdvanced Reset Display,0";
        String dumpOk = """
                Input Reader State:
                  Device 12: DexAdvanced Drag Reset
                    Location: dexadvanced-window-drag-reset
                    AssociatedDisplayPort: dexadvanced-window-drag-reset
                    AssociatedDisplayUniqueId: virtual:com.android.shell,2000,DexAdvanced Reset Display,0
                    Viewport VIRTUAL: displayId=17, uniqueId=virtual:com.android.shell,2000,DexAdvanced Reset Display,0
                  Device 13: Physical Mouse
                    Location: usb-1
                Event Hub State:
                Viewports:
                  DisplayViewport{type=INTERNAL, valid=true, isActive=true, displayId=0, uniqueId=local:phone-0}
                  DisplayViewport{type=VIRTUAL, valid=true, isActive=true, displayId=17, uniqueId=virtual:com.android.shell,2000,DexAdvanced Reset Display,0}
                Input Dispatcher State:
                """;
        var viewport = WindowDragAssist.parseInputViewport(dumpOk, 17, uniqueId);
        assertTrue(viewport.found());
        assertTrue(viewport.active());

        var binding = WindowDragAssist.parseResetMouseBinding(dumpOk, "DexAdvanced Drag Reset", "dexadvanced-window-drag-reset");
        assertTrue(binding.found());
        assertTrue(binding.matchesDisplay(17, uniqueId));

        assertTrue(WindowDragAssist.evaluateIsolation(17, uniqueId, true, true, Boolean.FALSE, viewport, binding).verified());
        assertTrue(WindowDragAssist.evaluateIndependentDisplay(17, uniqueId, true, true, true, Boolean.FALSE, viewport, binding).verified());
        assertTrue(WindowDragAssist.evaluateIndependentDisplay(17, uniqueId, false, false, false, Boolean.FALSE, viewport, binding).verified());
        // Must fail closed if in topology, unknown topology, not private, inactive viewport, or bound to wrong display.
        assertFalse(WindowDragAssist.evaluateIsolation(17, uniqueId, true, true, Boolean.TRUE, viewport, binding).verified());
        assertFalse(WindowDragAssist.evaluateIsolation(17, uniqueId, true, true, null, viewport, binding).verified());
        assertFalse(WindowDragAssist.evaluateIsolation(17, uniqueId, false, true, Boolean.FALSE, viewport, binding).verified());
        assertFalse(WindowDragAssist.evaluateIndependentDisplay(17, uniqueId, false, false, false, Boolean.TRUE, viewport, binding).verified());
        assertFalse(WindowDragAssist.evaluateIndependentDisplay(17, uniqueId, false, false, false, null, viewport, binding).verified());
        assertFalse(WindowDragAssist.evaluateIsolation(17, uniqueId, true, true, Boolean.FALSE,
                new WindowDragAssist.ViewportCheck(true, false, "inactive"), binding).verified());
        var wrongBinding = new WindowDragAssist.MouseBindingCheck(true, "p", "local:phone-0", 0, "local:phone-0", "displayId=0");
        assertFalse(WindowDragAssist.evaluateIsolation(17, uniqueId, true, true, Boolean.FALSE, viewport, wrongBinding).verified());
        assertFalse(WindowDragAssist.evaluateIndependentDisplay(17, uniqueId, false, false, false, Boolean.FALSE, viewport, wrongBinding).verified());
        // displayId=1 must not falsely match displayId=17.
        assertFalse(WindowDragAssist.parseInputViewport(dumpOk, 1, "virtual:other").found());
    }

    @Test public void distinguishesWindowDragFinishedAndActionCancelFromRealButtonRelease() {
        long now = System.currentTimeMillis();
        double stamp = now / 1000.0;
        var tracker = new WindowDragAssist.DragEventTracker();

        var finished = WindowDragAssist.classifyDragEvent(
                stamp + "  1000  2000 I PointerChoreographer: Window drag finished", now - 500, now);
        assertEquals(WindowDragAssist.DragEventType.END, finished.type());
        assertEquals(WindowDragAssist.DragDecision.NO_ACTION, tracker.evaluate(finished, 1_000L));
        assertEquals(1L, tracker.snapshot().choreographerFinished());
        assertTrue(tracker.snapshot().recentEvents().contains("CHOREOGRAPHER_FINISHED (not button release)"));

        var actionCancel = WindowDragAssist.classifyDragEvent(
                stamp + "  1000  2000 I PointerChoreographer: ACTION_CANCEL during drag", now - 500, now);
        assertEquals(WindowDragAssist.DragEventType.CANCEL, actionCancel.type());
        assertTrue(actionCancel.actionCancel());
        assertEquals(WindowDragAssist.DragDecision.NO_ACTION, tracker.evaluate(actionCancel, 1_100L));
        assertEquals(1L, tracker.snapshot().actionCancelEvents());
        assertTrue(tracker.snapshot().recentEvents().contains("ACTION_CANCEL -> IDLE"));
    }

    @Test public void resetTargetAlwaysExternalAndNeverFallsBackToPhone() {
        var phone = new MiracastPlatform.Screen(0, "local:phone-0", "Phone", 1, 0,
                1440, 3120, 480, 120f, DISPLAY_STATE_ON, 0, 0);
        var wired = new MiracastPlatform.Screen(2, "local:wired-2", "HDMI", MiracastPlatform.TYPE_WIRED, 2,
                1920, 1080, 160, 60f, DISPLAY_STATE_ON, 2, 0);
        var wifi = new MiracastPlatform.Screen(3, "wifi:miracast-3", "Screen X", MiracastPlatform.TYPE_WIFI, 3,
                1920, 1080, 160, 60f, DISPLAY_STATE_ON, 3, 0);
        var virtual = new MiracastPlatform.Screen(4, "virtual:reset-4", WindowDragAssist.VIRTUAL_DISPLAY_NAME,
                MiracastPlatform.TYPE_VIRTUAL, 4, 64, 64, 160, 60f, DISPLAY_STATE_ON, 4, DISPLAY_FLAG_PRIVATE);
        var screens = List.of(phone, wired, wifi, virtual);

        // Always EXTERNAL regardless of phoneInTopology or legacy target value.
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.AUTO));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.AUTO));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(null, null));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.PHONE));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.UNASSOCIATED));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.ISOLATED_VIRTUAL));

        // Explicit delay still applies for explicit EXTERNAL target.
        assertEquals(200, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, WindowDragAssist.ResetTarget.EXTERNAL, 200));

        // Prefers wired external, falls back to Miracast external when wired disconnects, NEVER returns phone or virtual.
        assertEquals("local:wired-2", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("wifi:miracast-3", WindowDragAssist.resolveTargetUniqueId(List.of(phone, wifi, virtual), WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("", WindowDragAssist.resolveTargetUniqueId(List.of(phone), WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("", WindowDragAssist.resolveTargetUniqueId(List.of(phone, virtual), WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.PHONE));
        assertEquals("", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.UNASSOCIATED));
        assertTrue(WindowDragAssist.isDefaultDisplayUniqueId(screens, "local:phone-0"));
        assertFalse(WindowDragAssist.isDefaultDisplayUniqueId(screens, "local:wired-2"));
        assertEquals("none", WindowDragAssist.routeTargetLabel(""));
        assertTrue(WindowDragAssist.routeTargetLabel(screens, "local:wired-2").startsWith("d2:wired:local:"));
        assertTrue(WindowDragAssist.routeTargetLabel(screens, "local:phone-0").startsWith("d0:phone:local:"));
    }

    @Test public void countsParticipatingRealDisplaysRespectingPhonePointerAndExcludingVirtual() {
        var phone = screen(0, 1, 0, DISPLAY_STATE_ON, 0);
        var phoneOff = screen(0, 1, 0, DISPLAY_STATE_OFF, 0);
        var wired = screen(2, MiracastPlatform.TYPE_WIRED, 2, DISPLAY_STATE_ON, 0);
        var wifi = screen(3, MiracastPlatform.TYPE_WIFI, 3, DISPLAY_STATE_ON, 0);
        var wifiMirrored = screen(3, MiracastPlatform.TYPE_WIFI, 2, DISPLAY_STATE_ON, 0);
        var virtual = new MiracastPlatform.Screen(4, "virtual:reset-4", WindowDragAssist.VIRTUAL_DISPLAY_NAME,
                MiracastPlatform.TYPE_VIRTUAL, 4, 64, 64, 160, 60f, DISPLAY_STATE_ON, 4, 0);

        // Phone only -> always 1, switch hidden.
        assertEquals(1, WindowDragAssist.participatingDisplayCount(List.of(phone), Boolean.TRUE));
        assertFalse(WindowDragAssist.hasMultipleParticipatingDisplays(List.of(phone), Boolean.TRUE));
        assertEquals(0, WindowDragAssist.participatingDisplayCount(List.of(phone), Boolean.FALSE));

        // 1 wired + phone: 2 when Phone Pointer ON, 1 when OFF or unknown.
        assertEquals(2, WindowDragAssist.participatingDisplayCount(List.of(phone, wired), Boolean.TRUE));
        assertTrue(WindowDragAssist.hasMultipleParticipatingDisplays(List.of(phone, wired), Boolean.TRUE));
        assertEquals(1, WindowDragAssist.participatingDisplayCount(List.of(phone, wired), Boolean.FALSE));
        assertFalse(WindowDragAssist.hasMultipleParticipatingDisplays(List.of(phone, wired), Boolean.FALSE));
        assertEquals(1, WindowDragAssist.participatingDisplayCount(List.of(phone, wired), null));

        // 1 Miracast + phone: 2 when Phone Pointer ON, 1 when OFF.
        assertTrue(WindowDragAssist.hasMultipleParticipatingDisplays(List.of(phone, wifi), Boolean.TRUE));
        assertFalse(WindowDragAssist.hasMultipleParticipatingDisplays(List.of(phone, wifi), Boolean.FALSE));

        // Wired + Miracast: 2 when Phone Pointer OFF (and even if phone screen is OFF), 3 when ON.
        assertEquals(2, WindowDragAssist.participatingDisplayCount(List.of(phone, wired, wifi), Boolean.FALSE));
        assertEquals(2, WindowDragAssist.participatingDisplayCount(List.of(phoneOff, wired, wifi), Boolean.TRUE));
        assertEquals(3, WindowDragAssist.participatingDisplayCount(List.of(phone, wired, wifi), Boolean.TRUE));

        // Virtual and mirrored displays do not inflate count.
        assertEquals(1, WindowDragAssist.participatingDisplayCount(List.of(wired, virtual), Boolean.FALSE));
        assertEquals(1, WindowDragAssist.participatingDisplayCount(List.of(wired, wifiMirrored), Boolean.FALSE));
        assertEquals(2, WindowDragAssist.participatingDisplayCount(List.of(phone, wired, virtual), Boolean.TRUE));
    }

    @Test public void dragPreferenceDefaultsOnAndRespectsSavedChoice() {
        assertTrue(WindowDragAssist.parsePreference(null));
        assertTrue(WindowDragAssist.parsePreference(""));
        assertTrue(WindowDragAssist.parsePreference("invalid-json"));
        assertTrue(WindowDragAssist.parsePreference("{\"schema\":2,\"enabled\":false}"));
        assertTrue(WindowDragAssist.parsePreference("{\"schema\":10,\"enabled\":false}"));
        assertFalse(WindowDragAssist.parsePreference("{ \"schema\" : 1 , \"enabled\" : false }"));
        assertTrue(WindowDragAssist.parsePreference(WindowDragAssist.formatPreference(true)));
        assertFalse(WindowDragAssist.parsePreference(WindowDragAssist.formatPreference(false)));

        // Fixed 2dp regardless of legacy preference content.
        assertEquals(2, WindowDragAssist.parseEdgeThresholdDp(null));
        assertEquals(2, WindowDragAssist.parseEdgeThresholdDp("{\"schema\":1,\"enabled\":true}"));
        assertEquals(2, WindowDragAssist.parseEdgeThresholdDp("{\"schema\":1,\"enabled\":false,\"edgeThresholdDp\":100}"));
        assertEquals(2, WindowDragAssist.parseEdgeThresholdDp("{\"schema\":2,\"edgeThresholdDp\":200}"));
        assertEquals("{\"schema\":1,\"enabled\":true}", WindowDragAssist.formatPreference(true));
        assertEquals("{\"schema\":1,\"enabled\":false}", WindowDragAssist.formatPreference(false));
        assertTrue(WindowDragAssist.parsePreference(WindowDragAssist.formatPreference(true, 100)));
        assertFalse(WindowDragAssist.parsePreference(WindowDragAssist.formatPreference(false, 200)));
    }

    @Test public void classifiesStartEndCancelAndDoesNotDropRealStartsWithUnrelatedFalseFields() {
        long now = System.currentTimeMillis();
        double stamp = now / 1000.0;

        // Real start with unrelated false field must remain START.
        String startWithFalse = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted displayId=2 isSynthetic=false";
        assertEquals(WindowDragAssist.DragEventType.START,
                WindowDragAssist.classifyDragEvent(startWithFalse, now - 500, now).type());

        // Real start containing package/word with "end" substring (e.g. pending/calendar/send) must remain START.
        String startWithSubstring = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted pending=true";
        assertEquals(WindowDragAssist.DragEventType.START,
                WindowDragAssist.classifyDragEvent(startWithSubstring, now - 500, now).type());

        // Explicit rejected start must be NONE + ignoredStart=true.
        String ignored = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted ignored";
        var ignoredEv = WindowDragAssist.classifyDragEvent(ignored, now - 500, now);
        assertEquals(WindowDragAssist.DragEventType.NONE, ignoredEv.type());
        assertTrue(ignoredEv.ignoredStart());

        String startFalse = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragStarted isStarting=false";
        var startFalseEv = WindowDragAssist.classifyDragEvent(startFalse, now - 500, now);
        assertEquals(WindowDragAssist.DragEventType.NONE, startFalseEv.type());
        assertTrue(startFalseEv.ignoredStart());

        // End and cancel signals.
        String ended = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragEnded displayId=2";
        assertEquals(WindowDragAssist.DragEventType.END,
                WindowDragAssist.classifyDragEvent(ended, now - 500, now).type());

        String cancelled = stamp + "  1000  2000 I PointerChoreographer: notifyWindowDragCancelled displayId=2";
        assertEquals(WindowDragAssist.DragEventType.CANCEL,
                WindowDragAssist.classifyDragEvent(cancelled, now - 500, now).type());

        String aborted = stamp + "  1000  2000 I PointerChoreographer: windowDrag aborted";
        assertEquals(WindowDragAssist.DragEventType.CANCEL,
                WindowDragAssist.classifyDragEvent(aborted, now - 500, now).type());
    }

    @Test public void trackerSuppressesDuplicatesWithinDebounceAndWithinActiveDragWhenEndSeen() {
        var tracker = new WindowDragAssist.DragEventTracker();
        long now = System.currentTimeMillis();
        var start = new WindowDragAssist.DragEvent(WindowDragAssist.DragEventType.START, now, "notifyWindowDragStarted displayId=2", false);
        var end = new WindowDragAssist.DragEvent(WindowDragAssist.DragEventType.END, now, "notifyWindowDragEnded displayId=2", false);
        var cancel = new WindowDragAssist.DragEvent(WindowDragAssist.DragEventType.CANCEL, now, "notifyWindowDragCancelled displayId=2", false);

        // First drag starts and resets once.
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 1_000L));
        tracker.commitReset(1_000L, start);

        // Duplicate within 100ms debounce is suppressed.
        assertEquals(WindowDragAssist.DragDecision.SUPPRESSED_DEBOUNCE, tracker.evaluate(start, 1_050L));

        // End signal teaches tracker this firmware emits end/cancel and resets state to IDLE.
        assertEquals(WindowDragAssist.DragDecision.NO_ACTION, tracker.evaluate(end, 1_400L));
        assertTrue(tracker.snapshot().endSignalSeen());
        assertEquals("IDLE", tracker.snapshot().state());

        // Second drag resets once, then a duplicate >100ms later in the SAME drag is suppressed.
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 2_000L));
        tracker.commitReset(2_000L, start);
        assertEquals(WindowDragAssist.DragDecision.SUPPRESSED_ACTIVE, tracker.evaluate(start, 2_500L));
        assertEquals(2L, tracker.snapshot().resets());
        assertEquals(2L, tracker.snapshot().suppressed());

        // Cancel returns to IDLE so a third drag resets once.
        assertEquals(WindowDragAssist.DragDecision.NO_ACTION, tracker.evaluate(cancel, 2_700L));
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 3_000L));
        tracker.commitReset(3_000L, start);
        assertEquals(3L, tracker.snapshot().resets());
    }

    @Test public void trackerWithoutEndSignalKeepsDebounceAndFailedWriteDoesNotCommit() {
        var tracker = new WindowDragAssist.DragEventTracker();
        long now = System.currentTimeMillis();
        var start = new WindowDragAssist.DragEvent(WindowDragAssist.DragEventType.START, now, "notifyWindowDragStarted", false);

        // Failed write (evaluate returns INJECT_RESET, commitReset NOT called).
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 1_000L));
        assertEquals(0L, tracker.snapshot().resets());
        assertEquals("IDLE", tracker.snapshot().state());

        // Committed write marks ACTIVE and applies 100ms debounce.
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 1_020L));
        tracker.commitReset(1_020L, start);
        assertEquals(WindowDragAssist.DragDecision.SUPPRESSED_DEBOUNCE, tracker.evaluate(start, 1_100L));

        // Without any observed END/CANCEL, a later drag after 100ms still proceeds and records gap/no-end-signal.
        assertEquals(WindowDragAssist.DragDecision.INJECT_RESET, tracker.evaluate(start, 2_000L));
        tracker.commitReset(2_000L, start);
        var snap = tracker.snapshot();
        assertFalse(snap.endSignalSeen());
        assertEquals(2L, snap.resets());
        assertEquals(900L, snap.lastGapMs());
        assertTrue(snap.recentEvents().contains("RESET_NO_END_SIGNAL"));

        // Stopping session clears ACTIVE state while preserving diagnostics for inspection.
        tracker.onSessionStopped();
        assertEquals("IDLE", tracker.snapshot().state());
        assertEquals(2L, tracker.snapshot().resets());
    }
}
