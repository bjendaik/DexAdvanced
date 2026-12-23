package com.dexadvanced.dexwallpaper;

interface IDexWallpaperProbe {
    String runReadOnlyProbe(int dexDisplayId) = 1;
    String testWallpaperToken(int dexDisplayId) = 2;
    String testDexWallpaperPermissionGate(int dexDisplayId) = 3;
    String testLiveComponentOnDex(int dexDisplayId, String componentFlat) = 4;
    String testNativeVideoOnDex(int dexDisplayId, String videoPath) = 5;
    String restoreDexWallpaper(int backupKey) = 6;
    void destroy() = 16777114;
}
