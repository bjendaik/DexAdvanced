package com.dexadvanced.taskmanager;

interface ITaskManagerService {
    String probeCapabilities() = 1;
    String readInstalledApps(int offset, int limit) = 2;
    String readCpuAndProcesses(boolean includeProcesses) = 3;
    String readMeminfoPss(int maxEntries) = 4;
    String readBatteryStatsSummary(int maxEntries) = 5;
    String readResourceStats(boolean includeZram, boolean includeGpu, boolean includeDisk, boolean includeNet) = 6;
    String readAppNetworkStats(int maxEntries) = 7;
    String readAppSnapshot(String packageName, int userId) = 8;
    byte[] loadAppIconPng(String packageName, int userId, int sizePx) = 9;
    String forceStopPackage(String packageName, int userId, int expectedUid) = 10;
    void resetDeltaBaselines() = 11;
    String handshake() = 12;
    void destroy() = 16777114;
}
