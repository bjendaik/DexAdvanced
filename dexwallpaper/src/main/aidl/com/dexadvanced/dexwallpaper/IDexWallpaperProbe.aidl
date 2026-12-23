package com.dexadvanced.dexwallpaper;

interface IDexWallpaperProbe {
    String runReadOnlyProbe(int dexDisplayId) = 1;
    String testWallpaperToken(int dexDisplayId) = 2;
    void destroy() = 16777114;
}
