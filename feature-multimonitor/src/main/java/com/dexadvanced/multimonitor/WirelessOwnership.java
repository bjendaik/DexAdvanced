package com.dexadvanced.multimonitor;

import java.util.List;
import java.util.Set;

final class WirelessOwnership {
    private WirelessOwnership() {}

    static MiracastPlatform.Screen match(String address, boolean acknowledged, Set<String> baseline,
                                        MiracastPlatform.Status status, List<MiracastPlatform.Screen> screens) {
        if (!acknowledged || status.activeState() != MiracastPlatform.WFD_CONNECTED || status.active() == null
                || !address.equalsIgnoreCase(status.active().address())) return null;

        MiracastPlatform.Screen match = null;
        for (var screen : screens) {
            if (screen.type() != MiracastPlatform.TYPE_WIFI
                    || !("wifi:" + address).equalsIgnoreCase(screen.uniqueId())
                    || baseline.contains(screen.uniqueId())) continue;
            if (match != null) return null;
            match = screen;
        }
        return match;
    }
}
