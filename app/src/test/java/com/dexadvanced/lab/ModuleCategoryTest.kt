package com.dexadvanced.lab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ModuleCategoryTest {
    @Test
    fun realModulesAreGroupedByPurpose() {
        val expected = mapOf(
            "displaycontrol" to ModuleCategory.DISPLAY,
            "phonemirror" to ModuleCategory.DISPLAY,
            "multimonitor" to ModuleCategory.DISPLAY,
            "dexweb" to ModuleCategory.DISPLAY,
            "displayinventory" to ModuleCategory.DISPLAY,
            "bypass" to ModuleCategory.BATTERY,
            "batterymonitor" to ModuleCategory.BATTERY,
            "spen" to ModuleCategory.PEN,
            "camera" to ModuleCategory.OTHER,
        )
        for ((id, category) in expected) {
            assertEquals(id, category, ModuleCategory.of(id))
        }
        for (spec in ModuleRegistry.REAL_SPECS) {
            assertNotEquals(spec.id, ModuleCategory.ALL, ModuleCategory.of(spec.id))
        }
    }

    @Test
    fun unknownModuleFallsBackToOther() {
        assertEquals(ModuleCategory.OTHER, ModuleCategory.of("testmodule"))
        assertEquals(ModuleCategory.OTHER, ModuleCategory.of("unknown"))
    }
}
