package com.dexadvanced.multimonitor;

import android.os.Bundle;

interface IMultiMonitor {
    Bundle snapshot() = 0;
    void scan(boolean experimentalDualDex) = 1;
    void connect(String address, boolean experimentalDualDex) = 2;
    void disconnect() = 3;
    String report() = 4;
    void restoreWirelessDisplay() = 5;
    void arrangePointerDisplays(int wiredId, String wiredKey, int wirelessId, String wirelessKey,
                                String side, float alignment) = 6;
    void destroy() = 16777114;
}
