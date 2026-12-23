package com.dexadvanced.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleDataPolicyTest {
    @Test
    fun displayControlRemovalWipesDisplayPrefsAndPreservesSharedWhenPhoneMirrorInstalled() {
        assertEquals(
            listOf("settings", "display_profiles"),
            ModuleDataPolicy.ownedPrefsToClear("displaycontrol", setOf("phonemirror")),
        )
        assertEquals(
            listOf("settings", "display_profiles", "phonemirror_prefs"),
            ModuleDataPolicy.ownedPrefsToClear("displaycontrol", emptySet()),
        )
    }

    @Test
    fun phoneMirrorRemovalPreservesSharedScreenPowerOnlyWhenDisplayControlInstalled() {
        assertEquals(emptyList<String>(), ModuleDataPolicy.ownedPrefsToClear("phonemirror", setOf("displaycontrol")))
        assertTrue(ModuleDataPolicy.shouldPreserveSharedScreenPowerKeys("phonemirror", setOf("displaycontrol")))
        assertEquals(listOf("phonemirror_prefs"), ModuleDataPolicy.ownedPrefsToClear("phonemirror", emptySet()))
        assertFalse(ModuleDataPolicy.shouldPreserveSharedScreenPowerKeys("phonemirror", emptySet()))
    }

    @Test
    fun otherModulesMapStrictlyToTheirOwnPreferences() {
        assertEquals(listOf("charging_preferences"), ModuleDataPolicy.ownedPrefsToClear("bypass", emptySet()))
        assertEquals(listOf("dev.dexweb.MainActivity"), ModuleDataPolicy.ownedPrefsToClear("dexweb", emptySet()))
        assertEquals(listOf("mouse"), ModuleDataPolicy.ownedPrefsToClear("spen", emptySet()))
        assertEquals(listOf("camera_viewer_prefs"), ModuleDataPolicy.ownedPrefsToClear("camera", emptySet()))
        assertEquals(emptyList<String>(), ModuleDataPolicy.ownedPrefsToClear("unknown_module", emptySet()))
    }

    @Test
    fun freshInstallDetectionNeverTriggersOnUpgradesOrExistingData() {
        assertTrue(ModuleDataPolicy.isFreshInstall(hasInstallMarker = false, lastUpdateTime = 100L, firstInstallTime = 100L, hasAnyExistingPrefs = false))
        assertFalse(ModuleDataPolicy.isFreshInstall(hasInstallMarker = true, lastUpdateTime = 100L, firstInstallTime = 100L, hasAnyExistingPrefs = false))
        assertFalse(ModuleDataPolicy.isFreshInstall(hasInstallMarker = false, lastUpdateTime = 200L, firstInstallTime = 100L, hasAnyExistingPrefs = false))
        assertFalse(ModuleDataPolicy.isFreshInstall(hasInstallMarker = false, lastUpdateTime = 100L, firstInstallTime = 100L, hasAnyExistingPrefs = true))
    }
}
