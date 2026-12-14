package com.dexadvanced.sdk;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class PackageRecoveryTest {
    @Test public void removingAnIdleSplitNeverInspectsAnotherModulesJournal() {
        RecoveryRegistry registry = new RecoveryRegistry();
        registry.register(new RecoveryRegistry.Provider() {
            public String moduleId() { return "displaycontrol"; }
            public java.util.List<RecoveryRegistry.Item> inspect(Object context) {
                throw new AssertionError("An unrelated display journal was accessed");
            }
            public String recover(Object context) { throw new AssertionError("Unexpected recovery"); }
        });
        registry.prepareForOwners(null, java.util.Set.of("spen"));
    }

    @Test public void requiresVerifiedCleanupBeforeThePackageChanges() {
        var registry = new RecoveryRegistry();
        var journal = new Journal(false, false);
        registry.register(journal);
        assertThrows(IllegalStateException.class, () -> registry.prepareForPackageChange(null));
        assertTrue(journal.pending);
        journal.canRestore = true;
        registry.prepareForPackageChange(null);
        assertFalse(journal.pending);
    }

    @Test public void doesNotWriteWhenTheJournalIsCorrupt() {
        var registry = new RecoveryRegistry();
        var journal = new Journal(true, true);
        registry.register(journal);
        assertThrows(IllegalStateException.class, () -> registry.prepareForPackageChange(null));
        assertTrue(journal.pending);
    }

    private static final class Journal implements RecoveryRegistry.Provider {
        boolean pending = true;
        boolean canRestore;
        final boolean corrupted;

        Journal(boolean canRestore, boolean corrupted) {
            this.canRestore = canRestore;
            this.corrupted = corrupted;
        }

        @Override public String moduleId() { return "test"; }
        @Override public boolean canRecoverOnPackageChange() { return true; }
        @Override public List<RecoveryRegistry.Item> inspect(Object context) {
            return List.of(new RecoveryRegistry.Item("journal", moduleId(), "Journal", "Pending",
                    pending, canRestore, corrupted, ""));
        }
        @Override public String recover(Object context) {
            pending = false;
            return "Restored";
        }
    }
}
