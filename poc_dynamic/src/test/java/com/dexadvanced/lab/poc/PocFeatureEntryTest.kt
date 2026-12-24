package com.dexadvanced.lab.poc

import com.dexadvanced.sdk.CoreContract
import org.junit.Assert.assertEquals
import org.junit.Test

class PocFeatureEntryTest {
    @Test
    fun entryExposesModuleIdAndCoreContract() {
        val entry = PocFeatureEntry()
        assertEquals("poc_dynamic", entry.id)
        assertEquals(2, CoreContract.CURRENT.apiVersion())
    }
}
