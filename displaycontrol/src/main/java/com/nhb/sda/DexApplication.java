package com.nhb.sda;

import android.content.Context;

/** Process-wide lazy runtime holder inside the displaycontrol split (does not require base Application subclassing). */
public final class DexApplication {
    private static volatile DexApplication instance;

    final Context context;
    final SettingsRepository settings;
    final DisplayProfileManager profiles;
    final ShizukuManager shizuku;
    final DiagnosticsManager diagnostics;
    final DisplayModule display;

    private DexApplication(Context appContext) {
        this.context = appContext;
        settings = new SettingsRepository(appContext);
        profiles = new DisplayProfileManager(appContext);
        diagnostics = new DiagnosticsManager(appContext);
        shizuku = new ShizukuManager(appContext);
        display = new DisplayModule(this);
    }

    public static DexApplication from(Context context) {
        DexApplication current = instance;
        if (current != null) return current;
        synchronized (DexApplication.class) {
            current = instance;
            if (current == null) {
                current = new DexApplication(context.getApplicationContext());
                instance = current;
            }
            return current;
        }
    }
}
