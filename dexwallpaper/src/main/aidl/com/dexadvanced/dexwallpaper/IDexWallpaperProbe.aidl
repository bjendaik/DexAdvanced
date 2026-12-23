package com.dexadvanced.dexwallpaper;

interface IDexWallpaperProbe {
    String runReadOnlyProbe(int dexDisplayId) = 1;
    String testWallpaperToken(int dexDisplayId) = 2;
    String testDexWallpaperPermissionGate(int dexDisplayId) = 3;
    void destroy() = 16777114;
}
