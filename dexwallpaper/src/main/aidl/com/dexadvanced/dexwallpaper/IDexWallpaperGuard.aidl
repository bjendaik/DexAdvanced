package com.dexadvanced.dexwallpaper;

interface IDexWallpaperGuard {
    String startGuard(int dexDisplayId) = 1;
    String stopGuard() = 2;
    String readStatus() = 3;
    void destroy() = 16777114;
}
