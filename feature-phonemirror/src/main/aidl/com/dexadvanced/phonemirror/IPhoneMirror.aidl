package com.dexadvanced.phonemirror;

import android.os.Bundle;
import android.os.IBinder;
import android.view.KeyEvent;
import android.view.Surface;

interface IPhoneMirror {
    Bundle startMirror(in Surface surface, int width, int height, int dpi, boolean preferScreenshot, IBinder lifetime) = 1;
    boolean resizeMirror(int width, int height, int dpi) = 2;
    void stopMirror() = 3;
    Bundle getPhoneDisplayInfo() = 4;
    void injectTouch(int action, float x, float y) = 5;
    void injectScroll(float x, float y, float hScroll, float vScroll) = 6;
    void injectKeyEvent(in KeyEvent event) = 7;
    void sendNavAction(int action) = 8;
    Bundle setPhysicalScreenOff(boolean off) = 9;
    String launchOnDisplay(int displayId) = 10;
    boolean allowOverlayPermission(String packageName) = 11;
    Bundle setDexAlwaysScreenOff(boolean enabled) = 12;
    void destroy() = 16777114;
}
