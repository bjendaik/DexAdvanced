package com.dexadvanced.shizuku;

import android.os.Bundle;

interface IDexSessionScale {
    Bundle applyScale(int displayId, String expectedDisplay, int width, int height, int density, IBinder shizuku) = 0;
    boolean reconcile(IBinder shizuku, boolean restoreNow) = 1;
    void destroy() = 16777114;
}
