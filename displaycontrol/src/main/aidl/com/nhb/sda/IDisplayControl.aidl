package com.nhb.sda;
import android.os.Bundle;
import android.os.IBinder;

interface IDisplayControl {
    Bundle status(boolean diagnostics) = 0;
    Bundle tryMode(int displayId, String identity, int modeId) = 1;
    Bundle finishTrial(String token, boolean keep) = 2;
    Bundle brightness(int displayId, String identity, int percent, boolean probe) = 3;
    Bundle restore() = 4;
    void watchShizuku(in IBinder binder) = 5;
    Bundle enableSamsungHighRefresh(int displayId, String identity) = 6;
    Bundle appPacing(String identity, String timing, boolean savedProfile, String savedPhoneTiming) = 7;
    Bundle disableSamsungHighRefresh() = 8;
    Bundle scaleDisplay(int displayId, String identity, int width, int height, int density) = 9;
    Bundle prepareForPackageChange() = 10;
    Bundle setAdaptive(String identity, boolean enabled, int targetHz) = 11;
    void notifyUserActivity() = 12;
    Bundle clearDisconnectedScales() = 13;
    const int DESTROY_TRANSACTION = 16777114;
    void destroy() = 16777114;
}
