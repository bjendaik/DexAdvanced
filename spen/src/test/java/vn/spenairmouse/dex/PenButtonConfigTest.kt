package vn.spenairmouse.dex

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PenButtonConfigTest {
    @Test fun defaultBindingsMatchSpecification() {
        val prefs = InMemorySharedPreferences()
        val settings = MouseSettings(prefs)
        val defaults = settings.buttonBindings
        assertEquals(PenButtonAction.LEFT_CLICK, defaults.singleClick)
        assertEquals(PenButtonAction.DOUBLE_CLICK, defaults.doubleClick)
        assertEquals(PenButtonAction.TOGGLE_SCROLL, defaults.tripleClick)
        assertEquals(PenButtonAction.RIGHT_CLICK, defaults.longPress)
        assertTrue(defaults.isDefault())
    }

    @Test fun changesPersistAcrossSettingsInstancesAndResetToDefaults() {
        val prefs = InMemorySharedPreferences()
        val writer = MouseSettings(prefs)
        writer.setButtonAction(PenButtonTrigger.SINGLE_CLICK, PenButtonAction.MIDDLE_CLICK)
        writer.setButtonAction(PenButtonTrigger.DOUBLE_CLICK, PenButtonAction.BACK)
        writer.setButtonAction(PenButtonTrigger.TRIPLE_CLICK, PenButtonAction.FORWARD)
        writer.setButtonAction(PenButtonTrigger.LONG_PRESS, PenButtonAction.NONE)

        // Simulate reload / reconnect / OTA restart reading same SharedPreferences
        val reloaded = MouseSettings(prefs)
        assertEquals(PenButtonAction.MIDDLE_CLICK, reloaded.buttonAction(PenButtonTrigger.SINGLE_CLICK))
        assertEquals(PenButtonAction.BACK, reloaded.buttonAction(PenButtonTrigger.DOUBLE_CLICK))
        assertEquals(PenButtonAction.FORWARD, reloaded.buttonAction(PenButtonTrigger.TRIPLE_CLICK))
        assertEquals(PenButtonAction.NONE, reloaded.buttonAction(PenButtonTrigger.LONG_PRESS))
        assertFalse(reloaded.buttonBindings.isDefault())

        // Reset restores defaults
        reloaded.resetButtonBindings()
        assertEquals(PenButtonBindings.DEFAULT, MouseSettings(prefs).buttonBindings)
        assertTrue(MouseSettings(prefs).buttonBindings.isDefault())
    }

    @Test fun corruptedPreferenceFallsBackSafelyToTriggerDefault() {
        val prefs = InMemorySharedPreferences()
        prefs.edit()
            .putString(PenButtonTrigger.SINGLE_CLICK.prefKey, "unknown_action_xyz")
            .putString(PenButtonTrigger.TRIPLE_CLICK.prefKey, "")
            .apply()
        val settings = MouseSettings(prefs)
        assertEquals(PenButtonAction.LEFT_CLICK, settings.buttonAction(PenButtonTrigger.SINGLE_CLICK))
        assertEquals(PenButtonAction.TOGGLE_SCROLL, settings.buttonAction(PenButtonTrigger.TRIPLE_CLICK))
    }

    @Test fun spenConfigurationExportsAndRestoresButtonBindingsAndExistingSettings() {
        val sourcePrefs = InMemorySharedPreferences()
        val sourceSettings = MouseSettings(sourcePrefs)
        sourcePrefs.edit()
            .putBoolean("autoPenSession", false)
            .putInt("sensitivity", 240)
            .putFloat("biasX", 0.02f)
            .apply()
        sourceSettings.setButtonAction(PenButtonTrigger.SINGLE_CLICK, PenButtonAction.LEFT_CLICK)
        sourceSettings.setButtonAction(PenButtonTrigger.DOUBLE_CLICK, PenButtonAction.BACK)
        sourceSettings.setButtonAction(PenButtonTrigger.TRIPLE_CLICK, PenButtonAction.TOGGLE_SCROLL)
        sourceSettings.setButtonAction(PenButtonTrigger.LONG_PRESS, PenButtonAction.MIDDLE_CLICK)

        val exported = SpenConfiguration(sourcePrefs).exportMap()
        assertEquals("back", exported[PenButtonTrigger.DOUBLE_CLICK.prefKey])
        assertEquals("middle_click", exported[PenButtonTrigger.LONG_PRESS.prefKey])

        val targetPrefs = InMemorySharedPreferences()
        SpenConfiguration(targetPrefs).prepareRestoreMap(exported).apply()
        val restored = MouseSettings(targetPrefs)
        assertFalse(restored.autoPenSession)
        assertEquals(240, restored.sensitivityPercent)
        assertEquals(0.02f, restored.biasX, 0.0001f)
        assertEquals(PenButtonAction.BACK, restored.buttonAction(PenButtonTrigger.DOUBLE_CLICK))
        assertEquals(PenButtonAction.MIDDLE_CLICK, restored.buttonAction(PenButtonTrigger.LONG_PRESS))
    }

    @Test fun spenConfigurationRestoreAcceptsLegacyBackupWithoutButtonKeys() {
        val targetPrefs = InMemorySharedPreferences()
        MouseSettings(targetPrefs).setButtonAction(PenButtonTrigger.DOUBLE_CLICK, PenButtonAction.FORWARD)

        val legacyData = mapOf(
            "autoPenSession" to true,
            "sensitivity" to 150,
        )
        SpenConfiguration(targetPrefs).prepareRestoreMap(legacyData).apply()

        val restored = MouseSettings(targetPrefs)
        assertEquals(150, restored.sensitivityPercent)
        assertEquals(PenButtonBindings.DEFAULT, restored.buttonBindings)
    }

    @Test(expected = IllegalArgumentException::class)
    fun spenConfigurationRejectsInvalidButtonActionOnRestore() {
        val targetPrefs = InMemorySharedPreferences()
        val badData = mapOf(PenButtonTrigger.SINGLE_CLICK.prefKey to "invalid_action")
        SpenConfiguration(targetPrefs).prepareRestoreMap(badData)
    }
}

private class InMemorySharedPreferences : SharedPreferences {
    private val map = LinkedHashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(map)
    override fun getString(key: String, defValue: String?): String? = map[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: MutableSet<String>?): MutableSet<String>? =
        (map[key] as? Set<String>)?.toMutableSet() ?: defValues
    override fun getInt(key: String, defValue: Int): Int = map[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long): Long = map[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = map[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
    override fun contains(key: String): Boolean = key in map
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private val removals = LinkedHashSet<String>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { pending[key] = values }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { pending[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { pending[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key); pending.remove(key) }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true; pending.clear(); removals.clear() }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            if (clearAll) map.clear()
            removals.forEach { map.remove(it) }
            pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
        }
    }
}
