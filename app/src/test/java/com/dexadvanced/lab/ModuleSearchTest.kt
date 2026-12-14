package com.dexadvanced.lab

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleSearchTest {
    @Test fun matchesVietnameseTitleWithoutAccents() {
        assertTrue(matchesModuleSearch("  dieu khien  ", "Điều khiển màn hình"))
    }

    @Test fun matchesModuleIdWhenTitleDoesNotMatch() {
        assertTrue(matchesModuleSearch("DEXWEB", "DeX Web", "dexweb"))
    }

    @Test fun blankQueryKeepsCardsAndUnrelatedQueryHidesThem() {
        assertTrue(matchesModuleSearch(" ", "DexAdvanced Core"))
        assertFalse(matchesModuleSearch("pin", "DexAdvanced Core"))
    }
}
