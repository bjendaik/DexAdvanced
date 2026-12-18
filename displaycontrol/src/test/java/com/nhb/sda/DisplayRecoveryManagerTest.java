package com.nhb.sda;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class DisplayRecoveryManagerTest {
    private static DisplayDetectionManager.Screen externalScreen(int id, String identity) {
        var s = new DisplayDetectionManager.Screen();
        s.id = id;
        s.type = DisplayDetectionManager.EXTERNAL;
        s.identity = identity;
        return s;
    }

    private static RecoveryJournal.Scale sampleScale(int w, int h, int dpi) {
        var info = new DexScaleController.Info(1920, 1080, w, h, 213, dpi);
        return new RecoveryJournal.Scale(0, new DexScaleController.Info(1920, 1080, 1920, 1080, 213, 213), info, info);
    }

    private static DisplayRestoreOwnership.Snapshot idleOwnership(boolean scaledDisplays) {
        return new DisplayRestoreOwnership.Snapshot(
                false, false, false, false, false, false, false,
                false, false, false, false, false, scaledDisplays, false, false);
    }

    @Test public void duplicateIdentityConnectedDisplayIsNeverMisclassifiedAsOffline() throws Exception {
        var screens = List.of(
                externalScreen(2, "dup-monitor"),
                externalScreen(3, "dup-monitor")
        );
        assertTrue(DisplayRecoveryManager.hasConnectedExternal(screens, "dup-monitor"));
        assertNull(DisplayRecoveryManager.uniqueConnectedExternal(screens, "dup-monitor"));
        assertEquals(Integer.valueOf(2), DisplayRecoveryManager.externalIdentityCounts(screens).get("dup-monitor"));

        Map<String, RecoveryJournal.Scale> memory = new LinkedHashMap<>();
        memory.put("dup-monitor", sampleScale(2560, 1440, 240));
        memory.put("offline-monitor", sampleScale(1600, 900, 180));
        Map<String, RecoveryJournal.Scale> disk = new LinkedHashMap<>(memory);

        var store = new DisplayRecoveryManager.ScaleStore() {
            @Override public Map<String, RecoveryJournal.Scale> read() { return new LinkedHashMap<>(disk); }
            @Override public void write(Map<String, RecoveryJournal.Scale> scales) {
                disk.clear();
                disk.putAll(scales);
            }
            @Override public boolean hasFile() { return !disk.isEmpty(); }
        };

        var res = DisplayRecoveryManager.clearDisconnectedScalesInStore(
                store, memory, screens, idleOwnership(true), false, false, Map.of(), "");

        assertEquals(1, res.removedCount());
        assertEquals(1, res.skippedAmbiguousCount());
        assertEquals(0, res.skippedConnectedCount());
        assertEquals(1, res.remainingCount());
        assertTrue(memory.containsKey("dup-monitor"));
        assertFalse(memory.containsKey("offline-monitor"));
        assertTrue(disk.containsKey("dup-monitor"));
        assertFalse(disk.containsKey("offline-monitor"));
        assertEquals(0, res.state().disconnectedScaleCount());
        assertEquals(1, res.state().connectedScaleCount());
    }

    @Test public void clearsAllOfflineScalesAndVerifiesDiskDeletion() throws Exception {
        Map<String, RecoveryJournal.Scale> memory = new LinkedHashMap<>();
        memory.put("offline-1", sampleScale(2560, 1440, 240));
        memory.put("offline-2", sampleScale(3840, 2160, 320));
        Map<String, RecoveryJournal.Scale> disk = new LinkedHashMap<>(memory);

        var store = new DisplayRecoveryManager.ScaleStore() {
            @Override public Map<String, RecoveryJournal.Scale> read() { return new LinkedHashMap<>(disk); }
            @Override public void write(Map<String, RecoveryJournal.Scale> scales) {
                disk.clear();
                disk.putAll(scales);
            }
            @Override public boolean hasFile() { return !disk.isEmpty(); }
        };

        var res = DisplayRecoveryManager.clearDisconnectedScalesInStore(
                store, memory, List.of(), idleOwnership(true), false, false, Map.of(), "");

        assertEquals(2, res.removedCount());
        assertEquals(0, res.remainingCount());
        assertTrue(memory.isEmpty());
        assertTrue(disk.isEmpty());
        assertFalse(res.state().hasAnyRecovery());
        assertFalse(res.state().hasOwnedChanges());
        assertEquals(0, res.state().disconnectedScaleCount());
        assertEquals(0, res.state().scaledDisplayCount());
    }

    @Test public void throwsWhenStorageVerificationDetectsLeftoverFile() {
        Map<String, RecoveryJournal.Scale> memory = new LinkedHashMap<>();
        memory.put("offline-1", sampleScale(2560, 1440, 240));
        Map<String, RecoveryJournal.Scale> disk = new LinkedHashMap<>(memory);

        var brokenStore = new DisplayRecoveryManager.ScaleStore() {
            @Override public Map<String, RecoveryJournal.Scale> read() { return new LinkedHashMap<>(disk); }
            @Override public void write(Map<String, RecoveryJournal.Scale> scales) {
                disk.clear();
                disk.putAll(scales);
            }
            @Override public boolean hasFile() { return true; } // Simulates leftover file on storage.
        };

        try {
            DisplayRecoveryManager.clearDisconnectedScalesInStore(
                    brokenStore, memory, List.of(), idleOwnership(true), false, false, Map.of(), "");
            fail("Expected storage verification failure");
        } catch (Exception expected) {
            assertTrue(expected.getMessage().contains("external-scale.json"));
        }
    }

    @Test public void distinguishesOtaUpdateVsRemovalTeardownRequirements() {
        var offlineScaleState = new DisplayRecoveryManager.RecoveryState(
                true, false, false, 1, 0, 1, 0, 0, "", "1 nhật ký Scale màn hình ngoại tuyến");
        assertTrue(DisplayLifecycleManager.isTeardownComplete(offlineScaleState, false));
        assertFalse(DisplayLifecycleManager.isTeardownComplete(offlineScaleState, true));

        var settlingState = new DisplayRecoveryManager.RecoveryState(
                true, true, true, 0, 0, 0, 0, 0, "", "đang khôi phục thay đổi hệ thống");
        assertFalse(DisplayLifecycleManager.isTeardownComplete(settlingState, false));
        assertFalse(DisplayLifecycleManager.isTeardownComplete(settlingState, true));

        var cleanState = DisplayRecoveryManager.RecoveryState.empty();
        assertTrue(DisplayLifecycleManager.isTeardownComplete(cleanState, false));
        assertTrue(DisplayLifecycleManager.isTeardownComplete(cleanState, true));
    }
}
