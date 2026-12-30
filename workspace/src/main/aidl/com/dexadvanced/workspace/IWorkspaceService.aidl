package com.dexadvanced.workspace;

interface IWorkspaceService {
    String probeCapabilities(int targetDisplayId);
    String listLaunchableApps();
    byte[] loadAppIconPng(String packageName, String className, int sizePx);
    String listDisplays();
    String listActiveTasks(int displayId);
    String launchAndPlaceApp(String requestJson);
    void destroy();
}
