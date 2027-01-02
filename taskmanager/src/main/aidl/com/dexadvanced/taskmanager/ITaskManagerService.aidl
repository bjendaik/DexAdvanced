package com.dexadvanced.taskmanager;

interface ITaskManagerService {
    String probeCapabilities() = 1;
    String readTelemetry(boolean includeMeminfoDump, boolean includeBatteryStats) = 2;
    String readAppSnapshot(String packageName, int userId) = 3;
    byte[] loadAppIconPng(String packageName, int userId, int sizePx) = 4;
    String forceStopPackage(String packageName, int userId, int expectedUid) = 5;
    void destroy() = 16777114;
}
