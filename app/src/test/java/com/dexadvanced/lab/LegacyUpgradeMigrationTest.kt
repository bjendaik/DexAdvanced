package com.dexadvanced.lab

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LegacyUpgradeMigrationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun freshInstallDoesNotTriggerBatchMigrationPrompt() {
        context.getSharedPreferences("modular_migration", Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(LegacyUpgradeMigration.shouldPromptBatchRestore(
            isAppUpdate = false,
            installedSplits = emptySet(),
            hasLegacyPrefs = false,
        ))
        LegacyUpgradeMigration.initialize(context)
        assertFalse(LegacyUpgradeMigration.isPending(context, emptySet()))
    }

    @Test
    fun upgradeFromMonolithic0428PreservesUserConfigsAndSurvivesRestartUntilSixSplitsInstalled() {
        context.getSharedPreferences("modular_migration", Context.MODE_PRIVATE).edit().clear().commit()
        // Seed 0.4.28 user preferences, journals, and old updater state.
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().putString("theme", "DARK").commit()
        context.getSharedPreferences("display_profiles", Context.MODE_PRIVATE).edit().putString("hdmi", "1080p").commit()
        context.getSharedPreferences("usb_bypass_journal", Context.MODE_PRIVATE).edit().putInt("limit", 80).commit()
        context.getSharedPreferences("app_updates", Context.MODE_PRIVATE).edit().putString("available", "0.4.29").commit()

        LegacyUpgradeMigration.initialize(context)

        // Legacy user configs and journals are preserved; old updater prefs are cleaned.
        assertEquals("DARK", context.getSharedPreferences("appearance", Context.MODE_PRIVATE).getString("theme", null))
        assertEquals("1080p", context.getSharedPreferences("display_profiles", Context.MODE_PRIVATE).getString("hdmi", null))
        assertEquals(80, context.getSharedPreferences("usb_bypass_journal", Context.MODE_PRIVATE).getInt("limit", 0))
        assertTrue(context.getSharedPreferences("app_updates", Context.MODE_PRIVATE).all.isEmpty())

        // Remains pending after cancellation, network drop, or partial install until all 6 are present.
        assertTrue(LegacyUpgradeMigration.isPending(context, emptySet()))
        assertEquals(6, LegacyUpgradeMigration.missingModules(emptySet()).size)
        assertTrue(LegacyUpgradeMigration.isPending(context, setOf("bypass", "displaycontrol")))
        assertEquals(
            listOf("phonemirror", "multimonitor", "dexweb", "spen"),
            LegacyUpgradeMigration.missingModules(setOf("bypass", "displaycontrol")),
        )

        // Automatically clears once all 6 Stable splits are installed.
        val allSix = LegacyUpgradeMigration.TARGET_MODULES.toSet()
        assertFalse(LegacyUpgradeMigration.isPending(context, allSix))
    }

    @Test
    fun backupImportAcceptsLegacyDisplayKeyForDisplayControl() {
        val legacyBackup = JSONObject().put("display", JSONObject().put("highRefresh", true))
        val payload = LegacyUpgradeMigration.backupPayloadFor(legacyBackup, "displaycontrol")
        assertNotNull(payload)
        assertTrue(payload!!.getBoolean("highRefresh"))

        val modernBackup = JSONObject()
            .put("display", JSONObject().put("highRefresh", false))
            .put("displaycontrol", JSONObject().put("highRefresh", true))
        assertTrue(LegacyUpgradeMigration.backupPayloadFor(modernBackup, "displaycontrol")!!.getBoolean("highRefresh"))
        assertNull(LegacyUpgradeMigration.backupPayloadFor(legacyBackup, "bypass"))
    }
}
