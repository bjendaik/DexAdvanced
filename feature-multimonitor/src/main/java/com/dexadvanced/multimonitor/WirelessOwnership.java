package com.dexadvanced.multimonitor;

import java.util.List;
import java.util.Set;

final class WirelessOwnership {
    private WirelessOwnership() {}

    static MiracastPlatform.Screen match(String address, boolean acknowledged, Set<String> baseline,
                                        MiracastPlatform.Status status, List<MiracastPlatform.Screen> screens) {
        if (!acknowledged || status.active() == null || !address.equalsIgnoreCase(status.active().address())) return null;
        return findActive(status, screens, baseline, false);
    }

    static MiracastPlatform.Screen findActive(MiracastPlatform.Status status, List<MiracastPlatform.Screen> screens,
                                              Set<String> baseline, boolean allowWebDisplayName) {
        if (status.activeState() != MiracastPlatform.WFD_CONNECTED || status.active() == null) return null;
        String address = status.active().address();
        String wifiId = "wifi:" + address;
        String desktopId = "wifi:desktop:" + address;
        String name = status.active().name();
        boolean localWeb = allowWebDisplayName && name != null && name.matches("DeX Web [0-9a-f]{10}");
        MiracastPlatform.Screen match = null;
        for (var screen : screens) {
            String id = screen.uniqueId();
            boolean wifi = screen.type() == MiracastPlatform.TYPE_WIFI
                    && (wifiId.equalsIgnoreCase(id) || desktopId.equalsIgnoreCase(id));
            boolean web = localWeb && name.equals(screen.name()) && screen.id() > 0 && !screen.wired();
            if ((!wifi && !web) || id == null || id.isEmpty()
                    || baseline.stream().anyMatch(id::equalsIgnoreCase)) continue;
            if (match != null) return null;
            match = screen;
        }
        return match;
    }
}
