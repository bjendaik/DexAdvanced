package com.nhb.sda;

final class WirelessDexController {
    private WirelessDexController() {}
    static boolean canTarget(DisplayDetectionManager.Screen screen) {
        return screen.wireless() && screen.physical.isEmpty() && !screen.identity.isEmpty();
    }
}
