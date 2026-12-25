package com.dexadvanced.dexwallpaper;

interface IDexWallpaperProbe {
    String runReadOnlyProbe(int dexDisplayId) = 1;
    String testWallpaperToken(int dexDisplayId) = 2;
    String testDexWallpaperPermissionGate(int dexDisplayId) = 3;
    String testLiveComponentOnDex(int dexDisplayId, String componentFlat) = 4;
    String testNativeVideoOnDex(int dexDisplayId, String videoPath) = 5;
    String restoreDexWallpaper(int backupKey) = 6;
    String applyActiveVideo(int dexDisplayId, String stagingPath, boolean forceReapply) = 7;
    String clearActiveVideo(boolean onlyIfOwned) = 8;
    String readActiveVideoState() = 9;
    String recoverActiveVideo(int dexDisplayId, boolean preferNoClear) = 10;
    String readGlobalSetting(String key) = 11;
    String writeGlobalSetting(String key, String value) = 12;
    String deleteGlobalSetting(String key) = 13;
    String stopLegacyWatchdog(String hostPackage) = 14;
    void destroy() = 16777114;
}
