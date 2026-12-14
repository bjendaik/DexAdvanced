package dev.dexweb;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

interface IShellDisplay {
    Bundle start(in ParcelFileDescriptor output, IBinder lifetime, int virtualWidth, int virtualHeight, int virtualDpi) = 14;
    void input(in Bundle event) = 3;
    void releaseInput() = 4;
    void requestKeyframe() = 5;
    void stop() = 6;
    boolean resizeVirtual(int width, int height, int dpi) = 15;
    boolean awaitStopped() = 16;
    boolean wirelessDisplayBusy() = 9;
    void destroy() = 16777114;
}
