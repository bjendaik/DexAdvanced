package com.chargingdisplay.test

import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BypassFeatureTest {
    @Test fun wiredSessionEndsOnlyWhenExplicitlyDisconnected() {
        assertFalse(BypassMonitorService.wiredSessionEnded(false, false))
        assertFalse(BypassMonitorService.wiredSessionEnded(true, null))
        assertFalse(BypassMonitorService.wiredSessionEnded(true, true))
        assertTrue(BypassMonitorService.wiredSessionEnded(true, false))
    }

    @Test fun savedLimitMapsLegacyModesAndClampsRange() {
        assertEquals(20, ChargingFeature.savedLimit(80, "LIMIT_20"))
        assertEquals(40, ChargingFeature.savedLimit(80, "LIMIT_40"))
        assertEquals(20, ChargingFeature.savedLimit(5, "BATTERY_PROTECTION"))
        assertEquals(100, ChargingFeature.savedLimit(150, "BATTERY_PROTECTION"))
        assertEquals(65, ChargingFeature.savedLimit(65, "BATTERY_PROTECTION"))
    }

    @Test fun powerBatteryProtectionResourceArbitrationPreventsDoubleLease() {
        val resources = CoreServices.resources()
        try {
            assertNull(resources.acquire("bypass", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION)))
            val conflict = resources.acquire("other_module", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION))
            assertTrue(conflict != null && conflict.contains("bypass"))
        } finally {
            resources.release("bypass")
            resources.release("other_module")
        }
    }
}
