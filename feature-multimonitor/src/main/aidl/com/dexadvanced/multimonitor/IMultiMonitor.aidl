package com.dexadvanced.multimonitor;

import android.os.Bundle;

interface IMultiMonitor {
    Bundle snapshot() = 0;
    void scan(boolean experimentalDualDex) = 1;
    void connect(String address, boolean experimentalDualDex) = 2;
    void disconnect() = 3;
    String report() = 4;
    void restoreWirelessDisplay() = 5;
    void applyPointerLayout(String revision, int movedDisplayId, float x, float y) = 7;
    void setPhonePointerEnabled(boolean enabled) = 8;
    String connectionBaseline() = 9;
    void destroy() = 16777114;
}
