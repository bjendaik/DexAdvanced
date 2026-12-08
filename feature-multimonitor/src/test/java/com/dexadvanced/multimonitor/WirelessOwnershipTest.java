package com.dexadvanced.multimonitor;

import org.junit.Test;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

public final class WirelessOwnershipTest {
    private static final String ADDRESS = "12:34:56:78:90:ab";
    private static final MiracastPlatform.Screen TV = screen(4, "wifi:" + ADDRESS);
    private static final MiracastPlatform.Status CONNECTED = status(2, ADDRESS);

    @Test public void claimsOnlyNewMatchingWifiDisplayAfterCallback() {
        assertSame(TV, WirelessOwnership.match(ADDRESS, true, Set.of("local:1"), CONNECTED, List.of(TV)));
        assertNull(WirelessOwnership.match(ADDRESS, false, Set.of(), CONNECTED, List.of(TV)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(TV.uniqueId()), CONNECTED, List.of(TV)));
    }

    @Test public void rejectsOtherReceiverAndAmbiguousDisplay() {
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), status(2, "00:00:00:00:00:00"), List.of(TV)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), CONNECTED, List.of(TV, screen(5, TV.uniqueId()))));
    }

    @Test public void rejectsConnectingReceiverAndUnmatchedUniqueId() {
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), status(1, ADDRESS), List.of(TV)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), CONNECTED, List.of(screen(4, "wifi:other"))));
    }

    @Test public void recognizesSamsungDesktopDisplayWithoutWeakeningOwnershipChecks() {
        var desktop = screen(40, "wifi:desktop:" + ADDRESS);
        assertSame(desktop, WirelessOwnership.match(ADDRESS, true, Set.of("local:1"), CONNECTED, List.of(desktop)));
        assertNull(WirelessOwnership.match(ADDRESS, false, Set.of(), CONNECTED, List.of(desktop)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(desktop.uniqueId().toUpperCase(Locale.ROOT)),
                CONNECTED, List.of(desktop)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), CONNECTED, List.of(TV, desktop)));
        assertNull(WirelessOwnership.match(ADDRESS, true, Set.of(), CONNECTED,
                List.of(screen(40, "wifi:other:" + ADDRESS))));
    }

    private static MiracastPlatform.Screen screen(int id, String uniqueId) {
        return new MiracastPlatform.Screen(id, uniqueId, "TV", 3, id, 1920, 1080, 160, 60, 2, 0, 0);
    }

    private static MiracastPlatform.Status status(int state, String address) {
        return new MiracastPlatform.Status(3, 0, state,
                new MiracastPlatform.Receiver(address, "TV", true, true), List.of());
    }
}
