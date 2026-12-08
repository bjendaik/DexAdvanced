package com.dexadvanced.multimonitor;

import java.util.List;
import java.util.Set;

final class WirelessOwnership {
    private WirelessOwnership() {}

    static MiracastPlatform.Screen match(String address, boolean acknowledged, Set<String> baseline,
                                        MiracastPlatform.Status status, List<MiracastPlatform.Screen> screens) {
        if (!acknowledged || status.activeState() != MiracastPlatform.WFD_CONNECTED || status.active() == null
                || !address.equalsIgnoreCase(status.active().address())) return null;

        String wifiId = "wifi:" + address;
        String desktopId = "wifi:desktop:" + address;
        MiracastPlatform.Screen match = null;
        for (var screen : screens) {
            String id = screen.uniqueId();
            if (screen.type() != MiracastPlatform.TYPE_WIFI
                    || !(wifiId.equalsIgnoreCase(id) || desktopId.equalsIgnoreCase(id))
                    || baseline.stream().anyMatch(previous -> id.equalsIgnoreCase(previous))) continue;
            if (match != null) return null;
            match = screen;
        }
        return match;
    }
}
