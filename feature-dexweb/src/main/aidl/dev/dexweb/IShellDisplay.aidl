package dev.dexweb;

import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

interface IShellDisplay {
    Bundle start(in ParcelFileDescriptor output, IBinder lifetime) = 10;
    void input(in Bundle event) = 3;
    void releaseInput() = 4;
    void requestKeyframe() = 5;
    void stop() = 6;
    boolean wirelessDisplayBusy() = 9;
    void destroy() = 16777114;
}
