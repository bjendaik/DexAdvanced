package com.dexadvanced.shizuku;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.hardware.display.VirtualDisplayConfig;
import android.os.Process;

/** Creates a display in the Shizuku shell; the caller controls flags, surface, and lifetime. */
public final class ShellVirtualDisplays {
    private ShellVirtualDisplays() {}

    public static DisplayManager manager(Context context) throws PackageManager.NameNotFoundException {
        if (Process.myUid() != 2000) throw new SecurityException("Requires Shizuku shell");
        DisplayManager manager = context.createPackageContext("com.android.shell", 0).getSystemService(DisplayManager.class);
        if (manager == null) throw new IllegalStateException("DisplayManager unavailable");
        return manager;
    }

    @TargetApi(34)
    public static VirtualDisplay create(Context context, VirtualDisplayConfig config) throws PackageManager.NameNotFoundException {
        VirtualDisplay display = manager(context).createVirtualDisplay(config);
        if (display == null) throw new IllegalStateException("DisplayManager rejected the virtual display");
        return display;
    }
}
