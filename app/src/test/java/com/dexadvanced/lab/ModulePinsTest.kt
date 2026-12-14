package com.dexadvanced.lab

import org.junit.Assert.assertEquals
import org.junit.Test

class ModulePinsTest {
    private val pins = listOf("displaycontrol", "bypass", "dexweb", "spen")

    @Test fun newlyInstalledModulesAreAppendedInInstallationOrder() {
        val firstInstall = ModulePins.append(pins, "multimonitor")
        val secondInstall = ModulePins.append(firstInstall, "phonemirror")
        assertEquals(pins + listOf("multimonitor", "phonemirror"), secondInstall)
    }

    @Test fun duplicateInstallResultKeepsExistingPinInPlace() {
        assertEquals(pins, ModulePins.append(pins, "bypass"))
    }

    @Test fun movesPinnedModuleInEitherDirection() {
        assertEquals(
            listOf("bypass", "dexweb", "spen", "displaycontrol"),
            ModulePins.reorder(pins, "displaycontrol", "spen"),
        )
        assertEquals(
            listOf("spen", "displaycontrol", "bypass", "dexweb"),
            ModulePins.reorder(pins, "spen", "displaycontrol"),
        )
    }

    @Test fun fixedNavigationItemsCannotBeDraggedOrUsedAsTargets() {
        assertEquals(pins, ModulePins.reorder(pins, "overview", "bypass"))
        assertEquals(pins, ModulePins.reorder(pins, "dexweb", "overview"))
        assertEquals(pins, ModulePins.reorder(pins, "dexweb", "modules"))
        assertEquals(pins, ModulePins.reorder(pins, "settings", "spen"))
    }
}
