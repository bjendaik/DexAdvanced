package com.dexadvanced.app

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import java.util.Locale

internal enum class AppLanguage(val tag: String, val nativeName: String) {
    VIETNAMESE("vi", "Tiếng Việt"),
    ENGLISH("en", "English");

    companion object {
        fun current(context: Context): AppLanguage =
            if (context.resources.configuration.locales[0]?.language == ENGLISH.tag) ENGLISH else VIETNAMESE

        fun localized(context: Context): Context {
            if (Build.VERSION.SDK_INT >= 33) return context
            val tag = context.getSharedPreferences("language", Context.MODE_PRIVATE).getString("tag", null)
                ?: return context
            val localized = Configuration(context.resources.configuration)
            localized.setLocale(Locale.forLanguageTag(tag))
            return context.createConfigurationContext(localized)
        }
    }

    fun apply(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags(tag)
        } else {
            activity.getSharedPreferences("language", Context.MODE_PRIVATE).edit().putString("tag", tag).apply()
            activity.recreate()
        }
    }
}
