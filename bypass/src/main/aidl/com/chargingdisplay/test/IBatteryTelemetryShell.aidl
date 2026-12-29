package com.chargingdisplay.test;

interface IBatteryTelemetryShell {
    String dumpBattery() = 1;
    void destroy() = 16777114;
}
