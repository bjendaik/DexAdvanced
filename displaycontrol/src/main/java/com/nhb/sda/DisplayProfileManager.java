package com.nhb.sda;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

final class DisplayProfileManager {
    private static final String LAST_DISPLAY = "last_saved_display";
    private final SharedPreferences prefs;

    record Prepared(String identity, String name, ModeSpec mode) {}
    DisplayProfileManager(Context context) {
        prefs = context.getSharedPreferences("display_profiles", Context.MODE_PRIVATE);
    }

    private static boolean valid(String identity) { return identity != null && !identity.isEmpty(); }
    ModeSpec mode(String identity) {
        return valid(identity) ? ModeSpec.parse(prefs.getString(identity + ".mode", "")) : null;
    }

    String savedPhoneTiming(android.os.Bundle snapshot) {
        for (var screen : RefreshRateMonitor.screens(snapshot)) {
            String physical = screen.getString("physical", "");
            if (screen.getInt("id") == android.view.Display.DEFAULT_DISPLAY && !physical.isEmpty()
                    && screen.getInt("type") == DisplayDetectionManager.INTERNAL) {
                ModeSpec saved = mode("phone:" + physical);
                return saved == null ? "" : saved.encode();
            }
        }
        return "";
    }

    void forgetPhoneMode(String identity) {
        if (identity.startsWith("phone:")) prefs.edit().remove(identity + ".mode").apply();
    }

    Prepared prepared() {
        String identity = prefs.getString(LAST_DISPLAY, "");
        if (identity.isEmpty()) {
            var known = prefs.getAll().keySet().stream().filter(key -> key.endsWith(".mode") && !key.startsWith("phone:"))
                    .collect(java.util.stream.Collectors.toList());
            if (known.size() == 1) identity = known.get(0).substring(0, known.get(0).length() - 5);
        }
        ModeSpec timing = mode(identity);
        return timing == null ? null : new Prepared(identity,
                prefs.getString(identity + ".name", "Màn hình ngoài"), timing);
    }

    int brightness(String identity) {
        return valid(identity) ? prefs.getInt(identity + ".brightness", -1) : -1;
    }

    boolean auto(String identity) {
        return !valid(identity) || prefs.getBoolean(identity + ".auto", true);
    }

    boolean adaptive(String identity) {
        return valid(identity) && prefs.getBoolean(identity + ".adaptive", false);
    }

    void saveMode(String identity, String name, ModeSpec mode) {
        if (!valid(identity)) return;
        var edit = prefs.edit().putString(identity + ".name", name).putString(identity + ".mode", mode.encode());
        if (!identity.startsWith("phone:")) edit.putString(LAST_DISPLAY, identity);
        edit.apply();
    }

    void saveBrightness(String identity, String name, int percent) {
        if (valid(identity)) prefs.edit().putString(identity + ".name", name)
                .putInt(identity + ".brightness", percent).apply();
    }

    void saveAuto(String identity, boolean value) {
        if (valid(identity)) prefs.edit().putBoolean(identity + ".auto", value).apply();
    }

    void saveAdaptive(String identity, String name, boolean enabled) {
        if (!valid(identity) || identity.startsWith("phone:")) return;
        var edit = prefs.edit().putBoolean(identity + ".adaptive", enabled);
        if (name != null && !name.isEmpty()) edit.putString(identity + ".name", name);
        edit.apply();
    }

    JSONObject exportConfig() { return new JSONObject(prefs.getAll()); }

    SharedPreferences.Editor prepareRestore(JSONObject data) throws JSONException {
        var editor = prefs.edit().clear();
        var keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = data.get(key);
            if ((key.equals(LAST_DISPLAY) || key.endsWith(".name")) && value instanceof String text) {
                editor.putString(key, text);
            } else if (key.endsWith(".mode") && value instanceof String mode && validStoredMode(mode)) {
                editor.putString(key, mode);
            } else if (key.endsWith(".brightness") && value instanceof Integer percent && percent >= 0 && percent <= 100) {
                editor.putInt(key, percent);
            } else if ((key.endsWith(".auto") || key.endsWith(".adaptive")) && value instanceof Boolean enabled) {
                editor.putBoolean(key, enabled);
            } else {
                throw new JSONException("Hồ sơ màn hình không hợp lệ");
            }
        }
        return editor;
    }

    private static boolean validStoredMode(String value) {
        var mode = ModeSpec.parse(value);
        return mode != null && mode.width() > 0 && mode.height() > 0
                && Float.isFinite(mode.hz()) && mode.hz() > 0;
    }

    void clear() { prefs.edit().clear().apply(); }
}
