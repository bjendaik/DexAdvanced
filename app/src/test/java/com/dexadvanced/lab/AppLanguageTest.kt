package com.dexadvanced.lab

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import com.dexadvanced.notifications.AppLocales
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AppLanguageTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun legacyPreferenceStillLocalizesHostTooltipsAndCoreNotifications() {
        app.getSharedPreferences("language", Context.MODE_PRIVATE).edit().putString("tag", "vi").commit()

        val localized = AppLocales.localizedContext(app)
        assertEquals("vi", AppLocales.currentTag(app))
        assertEquals("Ngôn ngữ", localized.getString(R.string.app_language))
        assertEquals(
            "Hoạt động DeX Advanced",
            localized.getString(com.dexadvanced.notifications.R.string.dex_activity_channel),
        )
    }

    @Test
    @Config(qualifiers = "vi-rVN")
    fun explicitEnglishOverridesVietnameseAndSystemFollowsItAgain() {
        AppLocales.apply(app, "en", null)
        assertEquals("en", AppLocales.currentTag(app))
        assertEquals("Language", AppLocales.localizedContext(app).getString(R.string.app_language))

        AppLocales.apply(app, "", null)
        assertEquals("", AppLocales.currentTag(app))
        assertEquals("Ngôn ngữ", AppLocales.localizedContext(app).getString(R.string.app_language))
    }

    @Test
    @Config(qualifiers = "fr-rFR")
    fun unsupportedSystemLanguageFallsBackToEnglishResources() {
        assertEquals("", AppLocales.currentTag(app))
        assertEquals("Language", AppLocales.localizedContext(app).getString(R.string.app_language))
    }

    @Test
    @Config(sdk = [34], qualifiers = "vi-rVN")
    fun androidAppLanguageRemainsTheSourceOfTruth() {
        AppLocales.apply(app, "en", null)
        val manager = app.getSystemService(LocaleManager::class.java)
        assertEquals("en", manager.applicationLocales.toLanguageTags())
        assertEquals("en", AppLocales.currentTag(app))

        manager.applicationLocales = LocaleList.getEmptyLocaleList()
        assertEquals("", AppLocales.currentTag(app))
    }
}
