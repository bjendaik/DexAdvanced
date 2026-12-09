package com.dexadvanced.multimonitor;

import android.net.wifi.WifiManager;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class ReceiverSelectionTest {
    private static final String TARGET = "02:aa:bb:cc:dd:01";
    private static final String OTHER = "02:aa:bb:cc:dd:02";

    @Test public void searchCanStartWifiButDiscoveryWaitsForWirelessDisplay() {
        var disabled = new MiracastPlatform.Status(MiracastPlatform.WFD_DISABLED, 0, 0, null, List.of());
        assertTrue(disabled.canSearch(WifiManager.WIFI_STATE_DISABLED));
        assertTrue(disabled.canSearch(WifiManager.WIFI_STATE_ENABLING));
        assertFalse(disabled.canDiscover());
        assertFalse(disabled.canSearch(WifiManager.WIFI_STATE_ENABLED));

        var off = new MiracastPlatform.Status(MiracastPlatform.WFD_OFF, 0, 0, null, List.of());
        assertTrue(off.canSearch(WifiManager.WIFI_STATE_ENABLED));
        assertTrue(off.canDiscover());
        assertTrue(status(0).canSearch(WifiManager.WIFI_STATE_ENABLED));

        var unavailable = new MiracastPlatform.Status(0, 0, 0, null, List.of());
        assertFalse(unavailable.canSearch(WifiManager.WIFI_STATE_DISABLED));
    }

    @Test public void reconnectChecksTheSelectedAddressAgainstLiveDiscovery() {
        var other = new MiracastPlatform.Receiver(OTHER, "Other display", true, true);
        var offline = new MiracastPlatform.Receiver(TARGET, "Laptop", false, false, true);
        var busy = new MiracastPlatform.Receiver(TARGET, "Laptop", true, false, true);
        var ready = new MiracastPlatform.Receiver("02:AA:BB:CC:DD:01", "Laptop", true, true, true);

        assertNull(status(0, ready).connectableReceiver(TARGET));
        assertNull(status(1, other, offline).connectableReceiver(TARGET));
        assertNull(status(1, other, busy).connectableReceiver(TARGET));
        assertEquals(ready, status(1, other, ready).connectableReceiver(TARGET));
    }

    @Test public void keepsResultsAfterScanningStopsAndMergesLaterResults() {
        var discovery = new ReceiverDiscovery();
        var first = new MiracastPlatform.Receiver(TARGET, "Laptop", true, true);
        var second = new MiracastPlatform.Receiver(OTHER, "Other display", true, true);

        discovery.observe(status(1, first));
        discovery.observe(status(0, second));
        assertEquals(List.of(TARGET), List.copyOf(discovery.results().keySet()));
        discovery.observe(status(1, second));
        assertEquals(List.of(TARGET, OTHER), List.copyOf(discovery.results().keySet()));
    }

    @Test public void newSearchClearsOldResultsAndDropsTheFrameworksStaleReceiver() {
        var discovery = new ReceiverDiscovery();
        var old = new MiracastPlatform.Receiver(TARGET, "Laptop", true, true);
        var fresh = new MiracastPlatform.Receiver(OTHER, "TV", true, true);
        discovery.observe(status(1, old));

        discovery.beginRound(status(0, old));
        assertTrue(discovery.results().isEmpty());
        discovery.observe(status(1, old, fresh));
        discovery.observe(status(1, fresh));
        discovery.observe(status(0));
        assertEquals(List.of(OTHER), List.copyOf(discovery.results().keySet()));
    }

    @Test public void importsRememberedMiracastDisplaysAndSkipsDeXWebIdentities() {
        assertTrue(ReceiverHistory.isPreviouslyConnected(
                new MiracastPlatform.Receiver(TARGET, "Laptop", false, false, true)));
        assertFalse(ReceiverHistory.isPreviouslyConnected(
                new MiracastPlatform.Receiver(TARGET, "New receiver", true, true)));
        assertFalse(ReceiverHistory.isPreviouslyConnected(
                new MiracastPlatform.Receiver("02:a1:b2:c3:d4:e5", "DeX Web a1b2c3d4e5", false, false, true)));
        assertFalse(ReceiverHistory.isPreviouslyConnected(
                new MiracastPlatform.Receiver("00:11:22:33:44:55", "DeXter", false, false, true)));
        assertFalse(ReceiverHistory.isPreviouslyConnected(
                new MiracastPlatform.Receiver("", "Invalid", false, false, true)));
    }

    private static MiracastPlatform.Status status(int scan, MiracastPlatform.Receiver... receivers) {
        return new MiracastPlatform.Status(MiracastPlatform.WFD_ON, scan, MiracastPlatform.WFD_IDLE,
                null, List.of(receivers));
    }
}
