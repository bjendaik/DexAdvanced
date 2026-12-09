package com.dexadvanced.multimonitor;

import android.os.Bundle;

interface IMultiMonitor {
    Bundle snapshot() = 0;
    void scan() = 10;
    void connect(String address) = 11;
    void disconnect(String address) = 12;
    void removeSavedReceiver(String address) = 13;
    String report() = 4;
    void restoreWirelessDisplay() = 5;
    void applyPointerLayout(String revision, int movedDisplayId, float x, float y) = 7;
    String connectionBaseline() = 9;
    void destroy() = 16777114;
}
