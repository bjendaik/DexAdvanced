package com.dexadvanced.multimonitor;

import android.os.Bundle;

interface IMultiMonitor {
    Bundle snapshot() = 0;
    void scan() = 1;
    void connect(String address, boolean experimentalDualDex) = 2;
    void disconnect() = 3;
    String report() = 4;
    void destroy() = 16777114;
}
