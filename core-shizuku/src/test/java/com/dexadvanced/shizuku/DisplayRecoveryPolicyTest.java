package com.dexadvanced.shizuku;

import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayRecoveryPolicyTest {
    @Test public void ownershipChecksPreventOverwritingUserChanges() {
        var original = new DisplayRecoveryPolicy.ScaleMetrics(1920, 1080, 1920, 1080, 213, 213);
        var applied = new DisplayRecoveryPolicy.ScaleMetrics(1920, 1080, 2560, 1440, 213, 240);
        var prior = new DisplayRecoveryPolicy.ScaleMetrics(1920, 1080, 1920, 1080, 213, 228);
        var userChanged = new DisplayRecoveryPolicy.ScaleMetrics(1920, 1080, 1600, 900, 213, 180);

        assertTrue(DisplayRecoveryPolicy.isSizeOwned(applied, applied, prior));
        assertTrue(DisplayRecoveryPolicy.isSizeOwned(prior, applied, prior));
        assertFalse(DisplayRecoveryPolicy.isSizeOwned(userChanged, applied, prior));

        assertTrue(DisplayRecoveryPolicy.isDensityOwned(applied, applied, prior));
        assertTrue(DisplayRecoveryPolicy.isDensityOwned(prior, applied, prior));
        assertFalse(DisplayRecoveryPolicy.isDensityOwned(userChanged, applied, prior));

        assertTrue(original.valid());
        assertFalse(new DisplayRecoveryPolicy.ScaleMetrics(1920, 1080, 1920, 1080, 0, 213).valid());
    }

    @Test public void systemSettingOwnershipMatchesFloatOrIntegerRepresentation() {
        assertTrue(DisplayRecoveryPolicy.isSystemSettingOwned("120.0", "120"));
        assertTrue(DisplayRecoveryPolicy.isSystemSettingOwned("120", "120"));
        assertTrue(DisplayRecoveryPolicy.isSystemSettingOwned("1", "1"));
        assertFalse(DisplayRecoveryPolicy.isSystemSettingOwned("60.0", "120"));
        assertFalse(DisplayRecoveryPolicy.isSystemSettingOwned("", "120"));
        assertFalse(DisplayRecoveryPolicy.isSystemSettingOwned(null, "120"));
    }

    @Test public void deferralAllowedOnlyForNonCorruptedDurableJournals() {
        // Never used / nothing pending without Shizuku -> allow removal immediately.
        assertTrue(DisplayRecoveryPolicy.canDeferRemoval(false, false, false, false, false, false, false));
        // Pending without Shizuku (durable marker intact, no corruption) -> defer safely.
        assertTrue(DisplayRecoveryPolicy.canDeferRemoval(true, false, false, false, false, false, false));
        // Shizuku ready and inspected durable pending journal -> defer safely.
        assertTrue(DisplayRecoveryPolicy.canDeferRemoval(true, false, true, true, true, true, false));
        // Corrupted local marker or shell journal -> MUST block removal.
        assertFalse(DisplayRecoveryPolicy.canDeferRemoval(true, true, true, false, false, false, false));
        assertFalse(DisplayRecoveryPolicy.canDeferRemoval(true, false, true, true, true, true, true));
        // Shizuku ready, pending marker, but shell inspection failed and not verified -> block removal.
        assertFalse(DisplayRecoveryPolicy.canDeferRemoval(true, false, false, true, false, false, false));
    }

    @Test public void preservesJournalUntilTargetConnectedUserMatchesAndVerified() {
        assertTrue(DisplayRecoveryPolicy.shouldPreserveAfterRecover(false, true, true));
        assertTrue(DisplayRecoveryPolicy.shouldPreserveAfterRecover(true, false, true));
        assertTrue(DisplayRecoveryPolicy.shouldPreserveAfterRecover(true, true, false));
        assertFalse(DisplayRecoveryPolicy.shouldPreserveAfterRecover(true, true, true));
    }

    @Test public void discardsOnlyDisconnectedOrOtherUserEntries() {
        assertFalse(DisplayRecoveryPolicy.canDiscardDisconnectedEntry(true, true));
        assertTrue(DisplayRecoveryPolicy.canDiscardDisconnectedEntry(false, true));
        assertTrue(DisplayRecoveryPolicy.canDiscardDisconnectedEntry(true, false));
        assertTrue(DisplayRecoveryPolicy.canDiscardDisconnectedEntry(false, false));
    }
}
