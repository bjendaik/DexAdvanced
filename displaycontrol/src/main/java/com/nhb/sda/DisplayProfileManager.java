package com.nhb.sda;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

final class DisplayProfileManager {
    private static final String LAST_DISPLAY = "last_saved_display";
    private static final String LAST_CONFIRMED_EVENT = "last_confirmed_event_id";
    private final SharedPreferences prefs;
    private final SharedPreferences eventPrefs;

    record Prepared(String identity, String name, ModeSpec mode) {}
    DisplayProfileManager(Context context) {
        prefs = context.getSharedPreferences("display_profiles", Context.MODE_PRIVATE);
        eventPrefs = context.getSharedPreferences("display_profile_events", Context.MODE_PRIVATE);
    }

    static boolean isStableIdentity(String identity) {
        return identity != null && !identity.isEmpty() && !identity.startsWith("#");
    }

    private static boolean valid(String identity) { return isStableIdentity(identity); }
    ModeSpec mode(String identity) {
        return valid(identity) ? ModeSpec.tryParse(prefs.getString(identity + ".mode", "")) : null;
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
        if (identity != null && identity.startsWith("phone:")) prefs.edit().remove(identity + ".mode").apply();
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
        if (!valid(identity) || mode == null || !mode.isValid()) return;
        String safeName = name == null || name.isEmpty() ? (identity.startsWith("phone:") ? "Màn hình điện thoại" : "Màn hình ngoài") : name;
        var edit = prefs.edit().putString(identity + ".name", safeName).putString(identity + ".mode", mode.encode());
        if (!identity.startsWith("phone:")) edit.putString(LAST_DISPLAY, identity);
        edit.apply();
    }

    String lastConfirmedEventId() {
        return eventPrefs.getString(LAST_CONFIRMED_EVENT, "");
    }

    boolean saveConfirmedEvent(String eventId, String identity, String name, ModeSpec mode) {
        if (eventId == null || eventId.isEmpty() || !valid(identity) || mode == null || !mode.isValid()) {
            return false;
        }
        if (eventId.equals(lastConfirmedEventId())) return false;
        saveMode(identity, name, mode);
        eventPrefs.edit().putString(LAST_CONFIRMED_EVENT, eventId).apply();
        return true;
    }

    static boolean shouldAcceptConfirmedEvent(String eventId, String lastEventId, String identity, ModeSpec mode) {
        return eventId != null && !eventId.isEmpty() && !eventId.equals(lastEventId)
                && isStableIdentity(identity) && mode != null && mode.isValid();
    }

    void saveBrightness(String identity, String name, int percent) {
        if (valid(identity)) prefs.edit().putString(identity + ".name", name)
                .putInt(identity + ".brightness", percent).apply();
    }

    void saveAuto(String identity, boolean value) {
        if (valid(identity)) prefs.edit().putBoolean(identity + ".auto", value).apply();
    }

    String diagnosticSummary() {
        var entries = new java.util.ArrayList<String>();
        for (String key : prefs.getAll().keySet()) {
            if (!key.endsWith(".mode")) continue;
            String id = key.substring(0, key.length() - 5);
            ModeSpec m = mode(id);
            if (m == null) continue;
            String shortId = id.length() > 14 ? id.substring(0, 14) + "…" : id;
            String auto = auto(id) ? "auto=on" : "auto=off";
            entries.add(shortId + "=" + m.width() + "x" + m.height() + "@" + RefreshRateMonitor.hz(m.hz()) + "Hz(" + auto + ")");
        }
        return entries.isEmpty() ? "none" : String.join(", ", entries);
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
            } else if (key.endsWith(".auto") && value instanceof Boolean enabled) {
                editor.putBoolean(key, enabled);
            } else {
                throw new JSONException("Hồ sơ màn hình không hợp lệ");
            }
        }
        return editor;
    }

    private static boolean validStoredMode(String value) {
        var mode = ModeSpec.tryParse(value);
        return mode != null && mode.isValid();
    }

    void clear() { prefs.edit().clear().apply(); }
}
