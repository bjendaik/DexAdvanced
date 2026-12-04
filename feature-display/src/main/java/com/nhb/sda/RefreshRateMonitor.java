package com.nhb.sda;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.view.Display;
import java.util.ArrayList;
import java.util.Locale;

final class RefreshRateMonitor {
    private RefreshRateMonitor() {}

    static Display display(Context context, int id) {
        return context.getSystemService(DisplayManager.class).getDisplay(id);
    }

    static float reported(Display display) {
        if (display == null || !display.isValid()) return Float.NaN;
        float rate = display.getRefreshRate();
        return Float.isFinite(rate) && rate > 0 ? rate : Float.NaN;
    }

    static String hz(float rate) {
        if (!Float.isFinite(rate) || rate <= 0) return "—";
        String format = Math.abs(rate - Math.round(rate)) < 0.015f ? "%.0f" : "%.2f";
        return String.format(Locale.forLanguageTag("vi-VN"), format, rate);
    }

    static String resolution(Display.Mode mode) {
        return mode == null ? "—" : mode.getPhysicalWidth() + " × " + mode.getPhysicalHeight();
    }

    static Display.Mode active(Bundle screen) {
        if (screen == null) return null;
        return androidx.core.os.BundleCompat.getParcelable(screen, "active", Display.Mode.class);
    }

    static Display.Mode[] modes(Bundle screen) {
        android.os.Parcelable[] parcelables = screen == null ? null : screen.getParcelableArray("modes");
        if (parcelables == null) return new Display.Mode[0];
        Display.Mode[] modes = new Display.Mode[parcelables.length];
        for (int i = 0; i < modes.length; i++) modes[i] = (Display.Mode) parcelables[i];
        return modes;
    }

    static ArrayList<Bundle> screens(Bundle snapshot) {
        ArrayList<Bundle> list = androidx.core.os.BundleCompat.getParcelableArrayList(snapshot, "displays", Bundle.class);
        return list == null ? new ArrayList<>() : list;
    }

    static boolean external(Bundle screen) {
        int type = screen.getInt("type");
        return screen.getInt("id") > 0 && (type == DisplayDetectionManager.EXTERNAL
                || type == DisplayDetectionManager.WIFI);
    }

    static boolean supportedLink(Bundle screen, SettingsRepository settings) {
        return external(screen) && settings.on(screen.getInt("type") == DisplayDetectionManager.WIFI
                ? SettingsRepository.WIRELESS : SettingsRepository.WIRED);
    }
}
