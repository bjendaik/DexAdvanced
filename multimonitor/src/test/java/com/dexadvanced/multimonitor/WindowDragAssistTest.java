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
        assertTrue(WindowDragAssist.validResetDelayMs(30));
        assertTrue(WindowDragAssist.validResetDelayMs(60));
        assertTrue(WindowDragAssist.validResetDelayMs(100));
        assertFalse(WindowDragAssist.validResetDelayMs(15));
        assertFalse(WindowDragAssist.validResetDelayMs(-1));
        assertFalse(WindowDragAssist.validResetDelayMs(250));

        // When display 0 is NOT in pointer topology, effective delay stays 0ms.
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, 60));
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, 100));
        // When display 0 IS in pointer topology (or unknown), configured delay applies.
        assertEquals(60, WindowDragAssist.effectiveResetDelayMs(Boolean.TRUE, 60));
        assertEquals(30, WindowDragAssist.effectiveResetDelayMs(null, 30));
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.TRUE, 15));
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
                WindowDragAssist.Mode.ROUTE_ONLY, true, "local:1234", 0, 2, 10, 1,
                Boolean.TRUE, WindowDragAssist.ResetTarget.UNASSOCIATED, WindowDragAssist.ResetTarget.UNASSOCIATED,
                60, 0, "ok:InputManagerGlobal");
        assertTrue(formatted.contains("mode=route_only"));
        assertTrue(formatted.contains("route=local:1234"));
        assertTrue(formatted.contains("target=unassociated effectiveTarget=unassociated"));
        assertTrue(formatted.contains("ownedCompat=0 (a=2,e=10,f=1)"));
        assertTrue(formatted.contains("phoneInTopology=true target=unassociated effectiveTarget=unassociated delayMs=60 effectiveDelayMs=0"));
        assertTrue(formatted.contains("inputMonitorProbe=ok:InputManagerGlobal"));
        assertTrue(formatted.contains("pendingCancelled=1"));
    }

    @Test public void resetTargetResolutionAndPhoneOffPreservesDisplayZero() {
        var phone = new MiracastPlatform.Screen(0, "local:phone-0", "Phone", 1, 0,
                1440, 3120, 480, 120f, DISPLAY_STATE_ON, 0, 0);
        var wired = new MiracastPlatform.Screen(2, "local:wired-2", "HDMI", MiracastPlatform.TYPE_WIRED, 2,
                1920, 1080, 160, 60f, DISPLAY_STATE_ON, 2, 0);
        var wifi = new MiracastPlatform.Screen(3, "wifi:miracast-3", "Screen X", MiracastPlatform.TYPE_WIFI, 3,
                1920, 1080, 160, 60f, DISPLAY_STATE_ON, 3, 0);
        var screens = List.of(phone, wired, wifi);

        // AUTO preserves Display 0 when phone pointer is OFF and avoids Display 0 when ON.
        assertEquals(WindowDragAssist.ResetTarget.PHONE,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.AUTO));
        assertEquals(WindowDragAssist.ResetTarget.UNASSOCIATED,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.AUTO));
        assertEquals(WindowDragAssist.ResetTarget.UNASSOCIATED,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, null));
        // Explicit user selections are always honored (even when phone pointer is OFF).
        assertEquals(WindowDragAssist.ResetTarget.UNASSOCIATED,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.UNASSOCIATED));
        assertEquals(WindowDragAssist.ResetTarget.EXTERNAL,
                WindowDragAssist.effectiveResetTarget(Boolean.FALSE, WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals(WindowDragAssist.ResetTarget.PHONE,
                WindowDragAssist.effectiveResetTarget(Boolean.TRUE, WindowDragAssist.ResetTarget.PHONE));

        // Explicit delay is honored for explicit targets; AUTO keeps 0ms when phone pointer is OFF.
        assertEquals(0, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, WindowDragAssist.ResetTarget.AUTO, 60));
        assertEquals(60, WindowDragAssist.effectiveResetDelayMs(Boolean.FALSE, WindowDragAssist.ResetTarget.EXTERNAL, 60));

        assertEquals("", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.UNASSOCIATED));
        assertEquals("local:phone-0", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.PHONE));
        assertEquals("local:wired-2", WindowDragAssist.resolveTargetUniqueId(screens, WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("wifi:miracast-3", WindowDragAssist.resolveTargetUniqueId(List.of(phone, wifi), WindowDragAssist.ResetTarget.EXTERNAL));
        assertEquals("none", WindowDragAssist.routeTargetLabel(""));
        assertTrue(WindowDragAssist.routeTargetLabel(screens, "local:wired-2").startsWith("d2:wired:local:"));
        assertTrue(WindowDragAssist.routeTargetLabel(screens, "local:phone-0").startsWith("d0:phone:local:"));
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
