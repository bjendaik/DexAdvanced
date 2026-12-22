package com.nhb.sda;

import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

public class WiredDexInitializerTest {
    private static final String MON_A = "aaaa1111bbbb2222cccc3333dddd4444";
    private static final String MON_B = "eeee5555ffff66660000777711118888";

    @Test public void freshInstallSettlesInitializesOnceAndStaysReady() {
        var init = new WiredDexInitializer();
        assertEquals(WiredDexInitializer.Phase.NONE, init.phase());

        // Detected on fresh install, waits for settle window.
        var d1 = init.observe(MON_A, true, false, false, 1_000L);
        assertFalse(d1.runNow());
        assertEquals(WiredDexInitializer.Phase.WAITING_READY, init.phase());
        assertEquals(WiredDexInitializer.STABLE_SETTLE_MS, d1.nextDelayMs());
        assertTrue(init.needsTick(1_000L));

        // Still settling before STABLE_SETTLE_MS.
        var d2 = init.observe(MON_A, true, false, false, 1_400L);
        assertFalse(d2.runNow());
        assertEquals(400L, d2.nextDelayMs());

        // Settled -> run now.
        var d3 = init.observe(MON_A, true, false, false, 1_800L);
        assertTrue(d3.runNow());
        assertTrue(init.beginAttempt(MON_A, 1_800L));
        assertTrue(init.isActiveFor(MON_A));

        init.markReady(MON_A, 2_300L, "scale=1920x1080@213 mode=1920x1080@60");
        assertTrue(init.isReadyFor(MON_A));
        assertFalse(init.isFailedFor(MON_A));
        assertFalse(init.needsTick(2_400L));

        // Multiple subsequent Hz/DPI/resolution observations in same session never re-initialize.
        var d4 = init.observe(MON_A, true, false, false, 10_000L);
        assertFalse(d4.runNow());
        assertEquals("already_ready", d4.reason());
        var d5 = init.observe(MON_A, true, false, true, 12_000L);
        assertFalse(d5.runNow());
        assertTrue(init.isReadyFor(MON_A));
        assertEquals(1, init.attempts());
    }

    @Test public void waitsForDexReadyAndRecoveryIdle() {
        var init = new WiredDexInitializer();

        // DeX not active yet.
        var noDex = init.observe(MON_A, false, false, false, 100L);
        assertFalse(noDex.runNow());
        assertEquals("waiting_dex", noDex.reason());

        // Recovery still active.
        var busy = init.observe(MON_A, true, true, false, 500L);
        assertFalse(busy.runNow());
        assertEquals("waiting_recovery", busy.reason());

        // Even forceImmediate must NOT run while recovery is active or DeX is off.
        assertFalse(init.observe(MON_A, false, false, true, 600L).runNow());
        assertFalse(init.observe(MON_A, true, true, true, 700L).runNow());

        // Once both clear, forceImmediate serializes right away.
        assertTrue(init.observe(MON_A, true, false, true, 800L).runNow());
    }

    @Test public void transientDisconnectKeepsSessionButRealUnplugResets() {
        var init = new WiredDexInitializer();
        assertTrue(init.observe(MON_A, true, false, true, 1_000L).runNow());
        assertTrue(init.beginAttempt(MON_A, 1_000L));
        init.markReady(MON_A, 1_500L, "ok");

        // Temporary disappearance (e.g. Display ID / mode-switch flash < 3000 ms).
        var miss1 = init.observe("", false, false, false, 2_000L);
        assertFalse(miss1.runNow());
        assertEquals("disconnect_grace", miss1.reason());
        assertTrue(init.needsTick(2_000L));

        // Monitor reappears 1.2s later -> session remains READY, no re-initialization.
        var back = init.observe(MON_A, true, false, false, 3_200L);
        assertFalse(back.runNow());
        assertEquals("already_ready", back.reason());
        assertTrue(init.isReadyFor(MON_A));
        assertEquals(1, init.attempts());

        // Real unplug lasting >= DISCONNECT_GRACE_MS resets session.
        init.observe("", false, false, false, 4_000L);
        var gone = init.observe("", false, false, false, 4_000L + WiredDexInitializer.DISCONNECT_GRACE_MS);
        assertEquals("session_disconnected", gone.reason());
        assertEquals(WiredDexInitializer.Phase.NONE, init.phase());

        // Replugging starts a fresh initialization session.
        var replug = init.observe(MON_A, true, false, true, 8_000L);
        assertTrue(replug.runNow());
        assertEquals(WiredDexInitializer.Phase.WAITING_READY, init.phase());
    }

    @Test public void switchingToDifferentPhysicalMonitorStartsNewSession() {
        var init = new WiredDexInitializer();
        assertTrue(init.observe(MON_A, true, false, true, 100L).runNow());
        assertTrue(init.beginAttempt(MON_A, 100L));
        init.markReady(MON_A, 200L, "ok");

        var next = init.observe(MON_B, true, false, false, 300L);
        assertFalse(next.runNow());
        assertEquals(WiredDexInitializer.Phase.WAITING_READY, init.phase());
        assertFalse(init.isReadyFor(MON_A));
        assertFalse(init.isReadyFor(MON_B));
        assertEquals(0, init.attempts());
    }

    @Test public void retriesAreBoundedAndExhaustedFailureBlocksProfileApply() {
        var init = new WiredDexInitializer();

        // Attempt 1 fails (retryable).
        assertTrue(init.observe(MON_A, true, false, true, 1_000L).runNow());
        assertTrue(init.beginAttempt(MON_A, 1_000L));
        init.markFailed(MON_A, 1_200L, "DPI unverified", true);
        assertTrue(init.isFailedFor(MON_A));
        assertFalse(init.isReadyFor(MON_A));
        assertTrue(init.needsTick(1_300L));

        // Respects retry backoff for background ticks.
        var backoff = init.observe(MON_A, true, false, false, 1_500L);
        assertFalse(backoff.runNow());
        assertEquals("retry_backoff", backoff.reason());

        // Attempt 2 fails after backoff.
        assertTrue(init.observe(MON_A, true, false, false, 1_200L + WiredDexInitializer.RETRY_BACKOFF_MS).runNow());
        assertTrue(init.beginAttempt(MON_A, 2_700L));
        init.markFailed(MON_A, 2_900L, "60 Hz rejected", true);

        // Attempt 3 fails -> exhausted.
        assertTrue(init.observe(MON_A, true, false, false, 2_900L + WiredDexInitializer.RETRY_BACKOFF_MS).runNow());
        assertTrue(init.beginAttempt(MON_A, 4_400L));
        init.markFailed(MON_A, 4_600L, "60 Hz rejected again", true);

        assertEquals(WiredDexInitializer.MAX_ATTEMPTS, init.attempts());
        assertTrue(init.isFailedFor(MON_A));
        assertFalse(init.needsTick(5_000L));
        assertFalse(init.observe(MON_A, true, false, true, 5_000L).runNow());
        assertFalse(init.beginAttempt(MON_A, 5_000L));
    }

    @Test public void selectsSixtyOr5994BaselineAndRejectsHighRefreshOnly() {
        var fhd60 = new ModeSpec(1920, 1080, 60f);
        var fhd5994 = new ModeSpec(1920, 1080, 59.94f);
        var fhd100 = new ModeSpec(1920, 1080, 100f);
        var fhd120 = new ModeSpec(1920, 1080, 120f);
        var qhd60 = new ModeSpec(2560, 1440, 60f);

        // High-refresh monitor with both 59.94 and 60 Hz prefers 60.00 Hz baseline.
        assertEquals(fhd60, WiredDexInitializer.chooseBaseline60Mode(List.of(fhd5994, fhd60, fhd100, fhd120), fhd120));

        // Accepts 59.94 Hz when exact 60 Hz is unavailable.
        assertEquals(fhd5994, WiredDexInitializer.chooseBaseline60Mode(List.of(fhd5994, fhd120), fhd120));

        // Keeps active 59.94 Hz mode to avoid unnecessary reconnect flash.
        assertEquals(fhd5994, WiredDexInitializer.chooseBaseline60Mode(List.of(fhd5994, fhd60, fhd120), fhd5994));

        // Never crosses resolution to pick 60 Hz from a different mode size.
        assertNull(WiredDexInitializer.chooseBaseline60Mode(List.of(qhd60, fhd120), fhd120));

        // No 60 Hz / 59.94 Hz mode available -> fails safely.
        assertNull(WiredDexInitializer.chooseBaseline60Mode(List.of(fhd100, fhd120), fhd120));
    }

    @Test public void ignoresPhoneWirelessAndVirtualDisplays() {
        var phone = screen(0, DisplayDetectionManager.INTERNAL, "phone-id");
        var wifi = screen(2, DisplayDetectionManager.WIFI, "wifi-id");
        var virt = screen(3, DisplayDetectionManager.VIRTUAL, "virt-id");
        var wiredNoId = screen(4, DisplayDetectionManager.EXTERNAL, "");
        var wiredA = screen(5, DisplayDetectionManager.EXTERNAL, MON_A);
        var wiredB = screen(6, DisplayDetectionManager.EXTERNAL, MON_B);

        assertFalse(WiredDexInitializer.isEligibleWiredScreen(phone));
        assertFalse(WiredDexInitializer.isEligibleWiredScreen(wifi));
        assertFalse(WiredDexInitializer.isEligibleWiredScreen(virt));
        assertFalse(WiredDexInitializer.isEligibleWiredScreen(wiredNoId));
        assertTrue(WiredDexInitializer.isEligibleWiredScreen(wiredA));

        assertEquals("", WiredDexInitializer.singleWiredIdentity(List.of(phone, wifi, virt)));
        assertEquals("", WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredNoId)));
        assertEquals("", WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredA, wiredB)));
        assertEquals("", WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredA, wifi)));
        assertEquals(MON_A, WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredA)));
    }

    @Test public void transientDisplayIdChangeDoesNotReinitializeSession() {
        var init = new WiredDexInitializer();
        var phone = screen(0, DisplayDetectionManager.INTERNAL, "phone-id");
        var wiredId5 = screen(5, DisplayDetectionManager.EXTERNAL, MON_A);
        var wiredId9 = screen(9, DisplayDetectionManager.EXTERNAL, MON_A);

        String id1 = WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredId5));
        assertTrue(init.observe(id1, true, false, true, 100L).runNow());
        assertTrue(init.beginAttempt(id1, 100L));
        init.markReady(id1, 200L, "ok");

        // Android reassigns Display ID from 5 -> 9 during mode switch, identity unchanged.
        String id2 = WiredDexInitializer.singleWiredIdentity(List.of(phone, wiredId9));
        assertEquals(id1, id2);
        var d = init.observe(id2, true, false, false, 300L);
        assertFalse(d.runNow());
        assertEquals("already_ready", d.reason());
        assertEquals(1, init.attempts());
    }

    @Test public void waitsForHighRefreshAndResetsWhenDisabled() {
        var init = new WiredDexInitializer();

        // High Refresh OFF -> never initializes, never schedules background ticks, even on forceImmediate.
        var off1 = init.observe(MON_A, true, false, false, false, 1_000L);
        assertFalse(off1.runNow());
        assertEquals("waiting_high_refresh", off1.reason());
        assertEquals(-1L, off1.nextDelayMs());
        assertFalse(init.needsTick(1_000L));

        var offForced = init.observe(MON_A, true, false, false, true, 1_200L);
        assertFalse(offForced.runNow());
        assertEquals("waiting_high_refresh", offForced.reason());
        assertEquals(0, init.attempts());

        // High Refresh ON -> settles and initializes once.
        var settling = init.observe(MON_A, true, true, false, false, 2_000L);
        assertFalse(settling.runNow());
        assertEquals("settling", settling.reason());
        assertTrue(init.needsTick(2_000L));

        assertTrue(init.observe(MON_A, true, true, false, false, 2_800L).runNow());
        assertTrue(init.beginAttempt(MON_A, 2_800L));
        init.markReady(MON_A, 3_100L, "ok");
        assertTrue(init.isReadyFor(MON_A));

        // Explicit High Refresh OFF resets back to waiting without clearing session identity.
        init.onHighRefreshDisabled(4_000L);
        assertFalse(init.isReadyFor(MON_A));
        assertFalse(init.isFailedFor(MON_A));
        assertEquals(0, init.attempts());
        assertFalse(init.needsTick(4_000L));

        // Turning High Refresh ON again runs a fresh initialization cleanly.
        assertTrue(init.observe(MON_A, true, true, false, true, 5_000L).runNow());
    }

    @Test public void highRefreshOffClearsPriorFailedStateWithoutRestoreLoop() {
        var init = new WiredDexInitializer();
        assertTrue(init.observe(MON_A, true, true, false, true, 1_000L).runNow());
        assertTrue(init.beginAttempt(MON_A, 1_000L));
        init.markFailed(MON_A, 1_200L, "init failed", true);
        assertTrue(init.isFailedFor(MON_A));

        // While High Refresh is OFF, failed state clears and stops retrying.
        var off = init.observe(MON_A, true, false, false, false, 1_500L);
        assertFalse(off.runNow());
        assertEquals("waiting_high_refresh", off.reason());
        assertFalse(init.isFailedFor(MON_A));
        assertEquals(0, init.attempts());
        assertFalse(init.needsTick(1_500L));
    }

    private static DisplayDetectionManager.Screen screen(int id, int type, String identity) {
        var s = new DisplayDetectionManager.Screen();
        s.id = id;
        s.type = type;
        s.identity = identity;
        return s;
    }
}
