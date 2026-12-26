package com.dexadvanced.cursorfx;

import android.os.IBinder;

interface ICursorFxService {
    String probeStatus(int dexDisplayId);
    String probeExtendedApis(int dexDisplayId);
    String applyCustomCursor(
        in byte[] pngBytes,
        float hotspotX,
        float hotspotY,
        int toolType,
        int dexDisplayId,
        long autoRestoreMs,
        IBinder clientToken
    );
    String applyAnimatedCursor(
        in byte[] aniBytes,
        String appearanceJson,
        int toolType,
        int dexDisplayId,
        long autoRestoreMs,
        IBinder clientToken
    );
    String restoreOriginalCursor(String reason, boolean forceRestore);
    String readActiveState();
    float[] readCursorPositionFast(int dexDisplayId);
    void destroy();
}
