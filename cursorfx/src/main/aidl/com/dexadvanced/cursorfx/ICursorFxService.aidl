package com.dexadvanced.cursorfx;

import android.os.IBinder;

interface ICursorFxService {
    String probeStatus(int dexDisplayId);
    String probeExtendedApis(int dexDisplayId);
    String probeCapabilities(int dexDisplayId);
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
    float[] readCursorFrameFast(int dexDisplayId, boolean usePhysical);
    float[] readDualCursorCoordsFast(int dexDisplayId);
    String beginFullOverlayLease(
        String sessionId,
        long leaseMs,
        long hardMaxDurationMs,
        int dexDisplayId,
        IBinder clientToken
    );
    boolean renewFullOverlayLease(String sessionId, long leaseMs);
    boolean setFullOverlayNativeHidden(String sessionId, boolean hide);
    String readSystemPopupRegions(int dexDisplayId);
    String setHybridNativeFallbackIcon(
        in byte[] pngBytes,
        float hotspotX,
        float hotspotY,
        int toolType,
        int dexDisplayId,
        IBinder clientToken
    );
    boolean setSamsungPointerSizeStep(int step);
    boolean setClickMonitorEnabled(boolean enabled, int dexDisplayId);
    String readDisplayTopology();
    boolean updateFullOverlayLeaseDisplay(String sessionId, int newDexDisplayId);
    boolean setHandoffNativeVisible(String sessionId, boolean nativeVisible);
    boolean setMultiDisplayDragMonitorEnabled(boolean enabled);
    float[] readCursorFrameMultiDisplayFast(int requestedDisplayId, boolean usePhysical, boolean probeOtherDisplays);
    String endFullOverlayLease(String sessionId, String reason);
    String testNativeCursorHideTimed(int durationSec);
    String emergencyRestoreAll(String reason);
    void destroy();
}
