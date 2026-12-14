package com.dexadvanced.sdk;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class CoreServicesTest {
    @Test public void packageChangeRunsCleanupBeforeAllowingCommit() throws Exception {
        PackageChange change = new PackageChange();
        List<String> events = new ArrayList<>();
        assertTrue(change.begin());
        assertFalse(change.isPreparing());
        assertFalse(change.begin());
        change.prepare(List.of(() -> {
            assertTrue(change.isPreparing());
            events.add("display restored");
        }, () -> events.add("battery restored")));
        events.add("commit");
        assertEquals(List.of("display restored", "battery restored", "commit"), events);
        assertTrue(change.isPreparing());
        change.end();
        assertFalse(change.isPreparing());
        assertTrue(change.begin());
    }

    @Test public void failedCleanupPreventsCommitAndDoesNotPreventOtherCleanup() {
        PackageChange change = new PackageChange();
        List<String> events = new ArrayList<>();
        assertTrue(change.begin());
        assertThrows(IllegalStateException.class, () -> {
            change.prepare(List.of(
                    () -> { throw new IllegalStateException("Restore failed"); },
                    () -> events.add("other session stopped")));
            events.add("commit");
        });
        assertEquals(List.of("other session stopped"), events);
        assertTrue(change.isActive());
        change.end();
        assertFalse(change.isActive());
    }

    @Test public void removingOneSplitBlocksOnlyItsOwnersUntilTheInstallerFinishes() throws Exception {
        PackageChange change = new PackageChange();
        ResourceManager resources = new ResourceManager(change::isPreparingFor);
        assertTrue(change.begin());
        assertNull(resources.acquire("displaycontrol", Set.of(ResourceCatalog.DISPLAY_EXTERNAL_MODE)));
        change.prepareForOwners(Set.of("spen"), List.of(() -> {
            assertTrue(change.isPreparing());
            assertTrue(change.isPreparingFor("spen"));
            assertFalse(change.isPreparingFor("phonemirror"));
            assertNotNull(resources.acquire("spen", Set.of(ResourceCatalog.INPUT_VIRTUAL_MOUSE)));
            assertNull(resources.acquire("phonemirror", Set.of(ResourceCatalog.OVERLAY_WINDOW)));
        }));
        assertTrue(change.isPreparingFor("spen"));
        assertEquals("displaycontrol", resources.ownerOf(ResourceCatalog.DISPLAY_EXTERNAL_MODE));
        change.end();
        assertFalse(change.isPreparingFor("spen"));
        assertNull(resources.acquire("spen", Set.of(ResourceCatalog.INPUT_VIRTUAL_MOUSE)));
    }

    @Test public void resourceConflictsAndPartialRelease() {
        ResourceManager rm = new ResourceManager();
        assertNull(rm.acquire("displaycontrol", Set.of(ResourceCatalog.DISPLAY_EXTERNAL_MODE, ResourceCatalog.DISPLAY_PHONE_REFRESH)));
        Map<String, String> conflicts = rm.conflicts("phonemirror", Set.of(ResourceCatalog.DISPLAY_PHONE_REFRESH, ResourceCatalog.OVERLAY_WINDOW));
        assertEquals(1, conflicts.size());
        assertEquals("displaycontrol", conflicts.get(ResourceCatalog.DISPLAY_PHONE_REFRESH));

        rm.releaseSpecific("displaycontrol", Set.of(ResourceCatalog.DISPLAY_PHONE_REFRESH));
        assertNull(rm.ownerOf(ResourceCatalog.DISPLAY_PHONE_REFRESH));
        assertEquals("displaycontrol", rm.ownerOf(ResourceCatalog.DISPLAY_EXTERNAL_MODE));
    }

    @Test public void recoveryRegistryHandlesPartialFailures() {
        RecoveryRegistry registry = new RecoveryRegistry();
        registry.register(new RecoveryRegistry.Provider() {
            public String moduleId() { return "alpha"; }
            public List<RecoveryRegistry.Item> inspect(Object context) {
                return List.of(new RecoveryRegistry.Item("a1", "alpha", "Alpha", "Pending", true, true, false, "Hint"));
            }
            public String recover(Object context) { return "Alpha restored"; }
        });
        registry.register(new RecoveryRegistry.Provider() {
            public String moduleId() { return "beta"; }
            public List<RecoveryRegistry.Item> inspect(Object context) {
                return List.of(new RecoveryRegistry.Item("b1", "beta", "Beta", "Pending", true, false, false, "Hint"));
            }
            public String recover(Object context) { throw new IllegalStateException("Shizuku disconnected"); }
        });

        assertTrue(registry.hasPendingOrCorrupted(null));
        List<RecoveryRegistry.RecoveryOutcome> outcomes = registry.recoverAll(null);
        assertEquals(2, outcomes.size());
        assertTrue(outcomes.get(0).success());
        assertFalse(outcomes.get(1).success());
        assertEquals("Shizuku disconnected", outcomes.get(1).message());
    }

    @Test public void sharedResourceRemainsIntactWhileOneOwnerRemains() throws Exception {
        PackageChange change = new PackageChange();
        ResourceManager resources = new ResourceManager(change::isPreparingFor);
        assertNull(resources.acquire("phone-screen", Set.of(ResourceCatalog.DISPLAY_PHONE_POWER)));
        assertNull(resources.acquire("phonemirror", Set.of(ResourceCatalog.OVERLAY_WINDOW)));
        assertNull(resources.acquire("displaycontrol", Set.of(ResourceCatalog.DISPLAY_EXTERNAL_MODE)));

        assertTrue(change.begin());
        change.prepareForOwners(Set.of("displaycontrol"), List.of(() -> {
            assertTrue(change.isPreparingFor("displaycontrol"));
            assertFalse(change.isPreparingFor("phone-screen"));
            assertFalse(change.isPreparingFor("phonemirror"));
            resources.release("displaycontrol");
        }));
        assertEquals("phone-screen", resources.ownerOf(ResourceCatalog.DISPLAY_PHONE_POWER));
        assertEquals("phonemirror", resources.ownerOf(ResourceCatalog.OVERLAY_WINDOW));
        assertNull(resources.ownerOf(ResourceCatalog.DISPLAY_EXTERNAL_MODE));
        change.end();
    }

    @Test public void displayStateSnapshotObserversReceiveUpdates() {
        List<CoreServices.DisplayStateSnapshot> seen = new ArrayList<>();
        AutoCloseable sub = CoreServices.observeDisplayState(seen::add);
        try {
            CoreServices.DisplayStateSnapshot next = new CoreServices.DisplayStateSnapshot(
                    true, 1, new CoreServices.DisplaySignal(2, 1920, 1080, 120f),
                    true, true, false, "ON", "MANAGED", "SAMSUNG_BINDER", "SUPPORTED",
                    false, "EXTERNAL_MONITOR", "MANAGED", false);
            CoreServices.updateDisplayState(next);
            assertEquals(1, seen.size());
            assertEquals(Boolean.TRUE, CoreServices.displayState().wiredDisplayConnected());
        } finally {
            try { sub.close(); } catch (Exception ignored) {}
            CoreServices.updateDisplayState(CoreServices.DisplayStateSnapshot.EMPTY);
        }
    }
}
