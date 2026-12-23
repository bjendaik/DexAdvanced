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

    @Test public void removalDefersDurableNonCorruptedJournalWhenProviderAllows() {
        var registry = new RecoveryRegistry();
        var journal = new Journal(false, false, true);
        registry.register(journal);
        // Update flow stays strict:
        assertThrows(IllegalStateException.class, () -> registry.prepareForOwners(null, java.util.Set.of("test")));
        // Removal flow allows safe deferral and keeps the journal pending:
        registry.prepareForRemovalOwners(null, java.util.Set.of("test"));
        assertTrue(journal.pending);
    }

    @Test public void removalBlocksCorruptedOrNonDeferrableJournals() {
        var corruptRegistry = new RecoveryRegistry();
        corruptRegistry.register(new Journal(false, true, true));
        assertThrows(IllegalStateException.class,
                () -> corruptRegistry.prepareForRemovalOwners(null, java.util.Set.of("test")));

        var nonDeferRegistry = new RecoveryRegistry();
        nonDeferRegistry.register(new Journal(false, false, false));
        assertThrows(IllegalStateException.class,
                () -> nonDeferRegistry.prepareForRemovalOwners(null, java.util.Set.of("test")));
    }

    @Test public void removalRecoversImmediatelyWhenPossibleAndLeavesOtherModulesAlone() {
        var registry = new RecoveryRegistry();
        var journal = new Journal(true, false, true);
        registry.register(journal);
        registry.register(new RecoveryRegistry.Provider() {
            @Override public String moduleId() { return "phonemirror"; }
            @Override public List<RecoveryRegistry.Item> inspect(Object context) {
                throw new AssertionError("Unrelated module must not be inspected");
            }
            @Override public String recover(Object context) {
                throw new AssertionError("Unrelated module must not be recovered");
            }
        });
        registry.prepareForRemovalOwners(null, java.util.Set.of("test"));
        assertFalse(journal.pending);
    }

    private static final class Journal implements RecoveryRegistry.Provider {
        boolean pending = true;
        boolean canRestore;
        final boolean corrupted;
        final boolean deferrable;

        Journal(boolean canRestore, boolean corrupted) {
            this(canRestore, corrupted, false);
        }

        Journal(boolean canRestore, boolean corrupted, boolean deferrable) {
            this.canRestore = canRestore;
            this.corrupted = corrupted;
            this.deferrable = deferrable;
        }

        @Override public String moduleId() { return "test"; }
        @Override public boolean canRecoverOnPackageChange() { return true; }
        @Override public boolean canDeferOnRemoval(Object context) { return deferrable && !corrupted; }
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
