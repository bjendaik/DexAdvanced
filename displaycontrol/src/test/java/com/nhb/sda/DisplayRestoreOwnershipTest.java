package com.nhb.sda;

import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayRestoreOwnershipTest {
    private static DisplayRestoreOwnership.Snapshot idle() {
        return new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, false, false, false, false, false);
    }

    @Test public void idleSnapshotOwnsNothing() {
        assertFalse(idle().ownsChanges());
        assertFalse(DisplayRestoreOwnership.holdsForcedPacesetter(false, false));
        assertFalse(DisplayRestoreOwnership.needsExternalPacingRestore(false, false));
        assertFalse(DisplayRestoreOwnership.shouldResetExternalPacing(
                false, false, false, false, false, false, false));
    }

    @Test public void adaptiveOnlyForcedPacesetterCountsAsOwnedAndMustBeRestored() {
        var adaptive = new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                true, false, false, false, false, false, false, false, true);
        assertTrue(adaptive.ownsChanges());
        assertTrue(DisplayRestoreOwnership.holdsForcedPacesetter(false, true));
        assertTrue(DisplayRestoreOwnership.needsExternalPacingRestore(false, true));
        assertTrue(DisplayRestoreOwnership.shouldResetExternalPacing(
                false, true, true, false, true, false, false));
        assertTrue(DisplayRestoreOwnership.shouldResetExternalPacing(
                false, true, false, true, false, false, false));
        assertFalse(DisplayRestoreOwnership.shouldResetExternalPacing(
                false, true, false, true, true, false, false));
        assertFalse(DisplayRestoreOwnership.shouldResetExternalPacing(
                false, true, false, false, true, false, false));
    }

    @Test public void pendingRestoreFlagCoversSnapshotOwnership() {
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, true,
                false, false, false, false, false, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, true, false, false, false,
                false, false, false, false, false, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, true, false, false, false, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, true, false, false, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, true, false, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, true, false, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, false, true, false, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, false, false, true, false, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, false, false, false, true, false).ownsChanges());
        assertTrue(new DisplayRestoreOwnership.Snapshot(false, false, false, false, false, false,
                false, false, false, false, false, false, false, false, true).ownsChanges());
    }

    @Test public void resetRequiresOwnedPacesetterAndARecoveryTrigger() {
        assertTrue(DisplayRestoreOwnership.shouldResetExternalPacing(
                true, false, false, true, false, false, false));
        assertTrue(DisplayRestoreOwnership.shouldResetExternalPacing(
                true, false, false, false, false, true, false));
        assertTrue(DisplayRestoreOwnership.shouldResetExternalPacing(
                true, false, false, false, false, false, true));
        assertFalse(DisplayRestoreOwnership.shouldResetExternalPacing(
                true, false, false, true, true, false, false));
        assertFalse(DisplayRestoreOwnership.shouldResetExternalPacing(
                true, false, false, false, false, false, false));
    }
}
