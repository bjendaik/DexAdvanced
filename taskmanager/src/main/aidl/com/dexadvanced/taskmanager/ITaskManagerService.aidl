package com.dexadvanced.taskmanager;

interface ITaskManagerService {
    String probeCapabilities() = 1;
    String readInstalledApps(int offset, int limit) = 2;
    String readCpuAndProcesses(boolean includeProcesses) = 3;
    String readMeminfoPss(int maxEntries) = 4;
    String readBatteryStatsSummary(int maxEntries) = 5;
    String readAppSnapshot(String packageName, int userId) = 6;
    byte[] loadAppIconPng(String packageName, int userId, int sizePx) = 7;
    String forceStopPackage(String packageName, int userId, int expectedUid) = 8;
    void destroy() = 16777114;
}
