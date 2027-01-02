package com.dexadvanced.taskmanager;

interface ITaskManagerService {
    String probeCapabilities();
    String readTelemetry(boolean includeMeminfoDump, boolean includeBatteryStats);
    String readAppSnapshot(String packageName, int userId);
    byte[] loadAppIconPng(String packageName, int userId, int sizePx);
    String forceStopPackage(String packageName, int userId, int expectedUid);
    void destroy() = 16777114;
}
