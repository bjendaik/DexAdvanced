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

    RefreshMode refreshMode(String identity) {
        if (!valid(identity)) return RefreshMode.STANDARD;
        return resolveRefreshMode(prefs.getString(identity + ".refreshMode", ""), mode(identity));
    }

    static RefreshMode resolveRefreshMode(String explicitWire, ModeSpec savedMode) {
        RefreshMode explicit = RefreshMode.parseNullable(explicitWire);
        if (explicit != null) return explicit;
        // Migrate legacy v1.0.x profiles without discarding saved mode, brightness, or scale data.
        return savedMode != null && savedMode.hz() > 60.5f ? RefreshMode.HIGH : RefreshMode.STANDARD;
    }

    int customHz(String identity) {
        if (!valid(identity)) return 120;
        return resolveCustomHz(prefs.getInt(identity + ".customHz", -1), mode(identity));
    }

    static int resolveCustomHz(int storedHz, ModeSpec savedMode) {
        if (storedHz >= RenderRateCapability.CUSTOM_MIN_HZ && storedHz <= RenderRateCapability.CUSTOM_MAX_HZ) {
            return storedHz;
        }
        if (savedMode != null && Float.isFinite(savedMode.hz()) && savedMode.hz() >= RenderRateCapability.CUSTOM_MIN_HZ) {
            return Math.min(RenderRateCapability.CUSTOM_MAX_HZ, Math.round(savedMode.hz()));
        }
        return 120;
    }

    void saveRefreshMode(String identity, String name, RefreshMode refreshMode, ModeSpec mode, int customHz) {
        if (!valid(identity) || refreshMode == null) return;
        var edit = prefs.edit().putString(identity + ".refreshMode", refreshMode.name());
        if (name != null && !name.isEmpty()) edit.putString(identity + ".name", name);
        if (mode != null) edit.putString(identity + ".mode", mode.encode());
        if (customHz >= RenderRateCapability.CUSTOM_MIN_HZ && customHz <= RenderRateCapability.CUSTOM_MAX_HZ) {
            edit.putInt(identity + ".customHz", customHz);
        }
        if (!identity.startsWith("phone:")) edit.putString(LAST_DISPLAY, identity);
        edit.apply();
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

    JSONObject exportConfig() { return new JSONObject(prefs.getAll()); }

    SharedPreferences.Editor prepareRestore(JSONObject data) throws JSONException {
        var editor = prefs.edit().clear();
        var keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = data.get(key);
            if (!applyBackupEntry(editor, key, value)) {
                throw new JSONException("Hồ sơ màn hình không hợp lệ");
            }
        }
        return editor;
    }

    static boolean isSupportedBackupEntry(String key, Object value) {
        if ((key.equals(LAST_DISPLAY) || key.endsWith(".name")) && value instanceof String) return true;
        if (key.endsWith(".mode") && value instanceof String mode && validStoredMode(mode)) return true;
        if (key.endsWith(".brightness") && value instanceof Integer percent && percent >= 0 && percent <= 100) return true;
        if (key.endsWith(".auto") && value instanceof Boolean) return true;
        if (key.endsWith(".refreshMode") && value instanceof String modeText && RefreshMode.parseNullable(modeText) != null) return true;
        return key.endsWith(".customHz") && value instanceof Integer hz
                && hz >= RenderRateCapability.CUSTOM_MIN_HZ && hz <= RenderRateCapability.CUSTOM_MAX_HZ;
    }

    private static boolean applyBackupEntry(SharedPreferences.Editor editor, String key, Object value) {
        if (!isSupportedBackupEntry(key, value)) return false;
        if ((key.equals(LAST_DISPLAY) || key.endsWith(".name")) && value instanceof String text) {
            editor.putString(key, text);
        } else if (key.endsWith(".mode") && value instanceof String mode) {
            editor.putString(key, mode);
        } else if (key.endsWith(".brightness") && value instanceof Integer percent) {
            editor.putInt(key, percent);
        } else if (key.endsWith(".auto") && value instanceof Boolean enabled) {
            editor.putBoolean(key, enabled);
        } else if (key.endsWith(".refreshMode") && value instanceof String modeText) {
            editor.putString(key, RefreshMode.parseNullable(modeText).name());
        } else if (key.endsWith(".customHz") && value instanceof Integer hz) {
            editor.putInt(key, hz);
        }
        return true;
    }

    private static boolean validStoredMode(String value) {
        var mode = ModeSpec.parse(value);
        return mode != null && mode.width() > 0 && mode.height() > 0
                && Float.isFinite(mode.hz()) && mode.hz() > 0;
    }

    void clear() { prefs.edit().clear().apply(); }
}
