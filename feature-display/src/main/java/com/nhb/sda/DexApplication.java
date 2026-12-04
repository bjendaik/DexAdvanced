package com.nhb.sda;

import android.app.Application;
import android.content.Context;

public final class DexApplication extends Application {
    SettingsRepository settings;
    DisplayProfileManager profiles;
    ShizukuManager shizuku;
    DiagnosticsManager diagnostics;
    DisplayModule display;

    @Override public void onCreate() {
        super.onCreate();
        settings = new SettingsRepository(this);
        profiles = new DisplayProfileManager(this);
        diagnostics = new DiagnosticsManager(this);
        shizuku = new ShizukuManager(this);
        display = new DisplayModule(this);
    }

    static DexApplication from(Context context) { return (DexApplication) context.getApplicationContext(); }
}
