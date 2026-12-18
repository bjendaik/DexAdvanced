package com.nhb.sda;

import android.content.Context;
import android.content.SharedPreferences;

final class SettingsRepository {
    static final String AUTO = "auto_unlock";
    static final String RESOLUTION = "resolution_unlock";
    static final String PHONE = "preserve_phone";
    static final String WIRED = "wired";
    static final String WIRELESS = "wireless";
    static final String CONNECT = "apply_on_connect";
    private static final String CONNECT_PAUSED = "apply_on_connect_paused_for_removal";
    private volatile boolean manualSessionPaused;
    static final String REMEMBER = "remember";
    static final String RUN = "background";
    static final String OVERLAY = "overlay";
    static final String LOCK = "overlay_lock";
    static final String THROUGH = "overlay_touch_through";
    static final String INTERVAL = "overlay_interval";

    final SharedPreferences prefs;
    SettingsRepository(Context context) {
        prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    boolean on(String key) {
        return prefs.getBoolean(key, AUTO.equals(key) || PHONE.equals(key) || WIRED.equals(key)
                || WIRELESS.equals(key) || CONNECT.equals(key) || REMEMBER.equals(key) || RUN.equals(key));
    }

    void put(String key, boolean value) { prefs.edit().putBoolean(key, value).apply(); }
    boolean autoApply() { return !manualSessionPaused && on(CONNECT) && !prefs.getBoolean(CONNECT_PAUSED, false); }
    void setAutoApply(boolean enabled) {
        manualSessionPaused = false;
        prefs.edit().putBoolean(CONNECT, enabled).remove(CONNECT_PAUSED).apply();
    }
    void pauseAutoApplyTemporarily() {
        manualSessionPaused = true;
    }
    void resumeAutoApplyAfterPackageChange() {
        manualSessionPaused = false;
        prefs.edit().remove(CONNECT_PAUSED).apply();
    }
    void pauseAutoApplyForRemoval() {
        manualSessionPaused = true;
        if (on(CONNECT) && !prefs.edit().putBoolean(CONNECT_PAUSED, true).commit()) {
            throw new IllegalStateException("Could not pause automatic display profiles");
        }
    }
    int interval() { return prefs.getInt(INTERVAL, 0); }
    void interval(int value) { prefs.edit().putInt(INTERVAL, value).apply(); }

    void reset() {
        prefs.edit().clear().putBoolean(AUTO, false).putBoolean(CONNECT, false).apply();
    }
}
