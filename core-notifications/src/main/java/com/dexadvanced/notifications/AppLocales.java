package com.dexadvanced.notifications;

import android.app.Activity;
import android.app.LocaleManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.os.LocaleList;

import java.util.Locale;

/**
 * Centralized app locale management shared across the Host, Core, feature splits,
 * background services and notifications. Android resolves the system language list against
 * the installed resources, whose default is English.
 */
public final class AppLocales {
    public static final String TAG_SYSTEM = "";
    public static final String TAG_VI = "vi";
    public static final String TAG_EN = "en";

    // Keep the preference used by Lab before RC2 on Android 12/12L.
    private static final String PREFS = "language";
    private static final String KEY_TAG = "tag";

    private AppLocales() {}

    public static String normalizeTag(String tag) {
        if (tag == null) return TAG_SYSTEM;
        String lower = tag.trim().toLowerCase(Locale.ROOT);
        if (lower.equals(TAG_VI) || lower.startsWith("vi-")) return TAG_VI;
        if (lower.equals(TAG_EN) || lower.startsWith("en-")) return TAG_EN;
        return TAG_SYSTEM;
    }

    public static String currentTag(Context context) {
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = context.getSystemService(LocaleManager.class);
            LocaleList locales = manager.getApplicationLocales();
            return locales.isEmpty() ? TAG_SYSTEM : normalizeTag(locales.get(0).toLanguageTag());
        }
        return normalizeTag(preferences(context).getString(KEY_TAG, TAG_SYSTEM));
    }

    public static Context localizedContext(Context context) {
        if (Build.VERSION.SDK_INT >= 33) return context;
        String tag = currentTag(context);
        if (TAG_SYSTEM.equals(tag)) return context;
        Locale locale = Locale.forLanguageTag(tag);
        LocaleList locales = context.getResources().getConfiguration().getLocales();
        if (locales.size() == 1 && locale.equals(locales.get(0))) return context;
        // Override only the locale; the base still receives resize/density changes.
        Configuration override = new Configuration();
        override.setLocale(locale);
        return context.createConfigurationContext(override);
    }

    public static void apply(Context context, String tag, Activity activity) {
        String normalized = normalizeTag(tag);
        if (normalized.equals(currentTag(context))) return;
        if (Build.VERSION.SDK_INT >= 33) {
            LocaleManager manager = context.getSystemService(LocaleManager.class);
            manager.setApplicationLocales(LocaleList.forLanguageTags(normalized));
        } else {
            preferences(context).edit().putString(KEY_TAG, normalized).apply();
            if (activity != null) activity.recreate();
        }
    }

    private static SharedPreferences preferences(Context context) {
        Context app = context.getApplicationContext();
        return (app != null ? app : context).getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
