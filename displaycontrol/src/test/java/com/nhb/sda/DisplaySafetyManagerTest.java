package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class DisplaySafetyManagerTest {
    private static final ModeSpec BASE = new ModeSpec(1920, 1080, 60);
    private static final ModeSpec FAST = new ModeSpec(1920, 1080, 144);
    private static final ModeSpec LARGE = new ModeSpec(2560, 1440, 120);

    @Test public void pendingModeCanBeConfirmedBeforeTheDeadline() {
        var trial = new DisplayModule.Trial("token", 15_000, false, "", false);
        assertTrue(trial.canAnswer(14_999));
        assertFalse(trial.canAnswer(15_000));
        assertFalse(new DisplayModule.Trial("token", 15_000, true, "", true).canAnswer(1));
    }

    @Test public void expiryAtExactlyFifteenSecondsRollsBack() {
        var state = DisplaySafetyManager.begin(null, "display-a", BASE, FAST, 100);
        assertEquals(15_100, state.deadline());
        var expired = DisplaySafetyManager.decide(state, state.token(), true, 15_100);
        assertTrue(expired.rollback());
        assertNull(DisplaySafetyManager.rollbackPreference(expired));
        assertEquals(BASE, DisplaySafetyManager.rollbackActive(expired));
        assertNull(DisplaySafetyManager.settled(expired));
    }

    @Test public void keepEndsTheTrialAndRejectsStaleToken() {
        var state = DisplaySafetyManager.begin(null, "display-a", BASE, FAST, 0);
        var kept = DisplaySafetyManager.decide(state, state.token(), true, 100);
        assertEquals(FAST, kept.confirmed());
        assertFalse(kept.pending());
        assertEquals(0, kept.deadline());
        assertThrows(IllegalStateException.class, () -> DisplaySafetyManager.decide(state, "stale-token", true, 100));
    }

    @Test public void cancelRestoresLastConfirmedMode() {
        var trial = DisplaySafetyManager.begin(null, "display-a", BASE, FAST, 0);
        var kept = DisplaySafetyManager.decide(trial, trial.token(), true, 500);
        var next = DisplaySafetyManager.begin(kept, "display-a", FAST, LARGE, 1000);
        var cancelled = DisplaySafetyManager.decide(next, next.token(), false, 2000);
        assertEquals(FAST, DisplaySafetyManager.rollbackActive(cancelled));
        assertEquals(kept, DisplaySafetyManager.settled(cancelled));
    }

    @Test public void reconnectRecoveryRestoresOriginalModeAndDiscardsPendingSelection() {
        var trial = DisplaySafetyManager.begin(null, "display-a", BASE, FAST, 0);
        var kept = DisplaySafetyManager.decide(trial, trial.token(), true, 500);
        var next = DisplaySafetyManager.begin(kept, "display-a", FAST, LARGE, 1000);
        var restored = DisplaySafetyManager.rollback(next, true);
        assertEquals(BASE, DisplaySafetyManager.rollbackActive(restored));
        assertNull(DisplaySafetyManager.rollbackPreference(restored));
        assertNull(DisplaySafetyManager.settled(restored));
    }

    @Test public void blocksConcurrentAndWrongDisplayRequests() {
        var trial = DisplaySafetyManager.begin(null, "display-a", BASE, FAST, 0);
        assertThrows(IllegalStateException.class, () -> DisplaySafetyManager.begin(trial, "display-a", BASE, LARGE, 4));
        var kept = DisplaySafetyManager.decide(trial, trial.token(), true, 500);
        assertThrows(IllegalStateException.class, () -> DisplaySafetyManager.begin(kept, "display-b", BASE, LARGE, 1000));
        var restoring = DisplaySafetyManager.rollback(kept, true);
        assertThrows(IllegalStateException.class, () -> DisplaySafetyManager.begin(restoring, "display-a", BASE, LARGE, 1000));
    }
}
