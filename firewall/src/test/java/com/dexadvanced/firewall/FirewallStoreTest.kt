package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallStoreTest {

    @Test
    fun encodeDecode_roundTripsJournalAndEvents() {
        val initial = FirewallStoreState(
            bootId = "boot-xyz",
            initialChain3Enabled = false,
            moduleActivatedChain3 = true,
            ownedRules = mapOf(
                10200 to OwnedRule(
                    uid = 10200,
                    userId = 0,
                    packageName = "com.example.browser",
                    label = "Browser",
                    initialEnabled = true,
                    appliedAtMs = 1_700_000_000_000L,
                    verified = true,
                ),
            ),
            events = listOf(
                FirewallAuditEvent(
                    timestampMs = 1_700_000_000_000L,
                    action = "BLOCK",
                    packageName = "com.example.browser",
                    uid = 10200,
                    result = "VERIFIED",
                    detail = "chain3_activated=true",
                ),
            ),
        )

        val decoded = FirewallStore.decode(FirewallStore.encode(initial).toString())
        assertFalse(decoded.corrupted)
        assertEquals("boot-xyz", decoded.bootId)
        assertEquals(false, decoded.initialChain3Enabled)
        assertTrue(decoded.moduleActivatedChain3)
        assertEquals(1, decoded.ownedRules.size)
        assertEquals("com.example.browser", decoded.ownedRules[10200]?.packageName)
        assertEquals(1, decoded.events.size)
        assertEquals("VERIFIED", decoded.events[0].result)
    }

    @Test
    fun decode_flagsCorruptJsonInsteadOfSilentlyDiscarding() {
        val corrupt = FirewallStore.decode("{not-valid-json")
        assertTrue(corrupt.corrupted)
    }
}
