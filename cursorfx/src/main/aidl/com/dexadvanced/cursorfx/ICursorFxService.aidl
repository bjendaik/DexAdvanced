package com.dexadvanced.cursorfx;

import android.os.IBinder;

interface ICursorFxService {
    String probeStatus(int dexDisplayId);
    String applyCustomCursor(
        in byte[] pngBytes,
        float hotspotX,
        float hotspotY,
        int toolType,
        int dexDisplayId,
        long autoRestoreMs,
        IBinder clientToken
    );
    String restoreOriginalCursor(String reason, boolean forceRestore);
    String readActiveState();
    void destroy();
}
