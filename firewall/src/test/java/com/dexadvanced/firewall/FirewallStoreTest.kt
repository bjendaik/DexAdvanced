package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallStoreTest {

    @Test
    fun encodeDecode_roundTripsJournalProfilesTempBlocksAndRoutines() {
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
            manualBlockedUids = setOf(10200),
            tempBlocks = mapOf(
                10201 to TempBlockRule(
                    uid = 10201,
                    userId = 0,
                    packageName = "com.example.video",
                    label = "Video",
                    durationMinutes = 30,
                    startedAtElapsedMs = 5_000L,
                    expiresAtElapsedMs = 1_805_000L,
                    expiresAtWallMs = 1_700_001_800_000L,
                    bootId = "boot-xyz",
                    pendingRestore = true,
                ),
            ),
            profiles = listOf(
                FirewallProfile(
                    id = "prof-1",
                    name = "Làm việc",
                    blockedPackages = setOf("com.example.game"),
                    createdAtMs = 1_700_000_000_000L,
                    updatedAtMs = 1_700_000_001_000L,
                ),
            ),
            activeProfileId = "prof-1",
            previousProfileId = null,
            activeProfileAppliedByRoutine = true,
            pausedByRoutine = true,
            routineConfig = RoutineIntegrationConfig(
                enabled = true,
                shortcutToken = "tok-abc",
                allowEnableResume = true,
                allowPause = true,
                allowRestorePrevious = false,
                allowRestoreAll = true,
                enabledProfileIds = setOf("prof-1"),
                lastActionSummary = "pause:OK",
                lastActionAtMs = 1_700_000_002_000L,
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
        assertEquals(setOf(10200), decoded.manualBlockedUids)
        assertEquals(1, decoded.tempBlocks.size)
        assertEquals(true, decoded.tempBlocks[10201]?.pendingRestore)
        assertEquals(30, decoded.tempBlocks[10201]?.durationMinutes)
        assertEquals(1, decoded.profiles.size)
        assertEquals("Làm việc", decoded.profiles[0].name)
        assertEquals("prof-1", decoded.activeProfileId)
        assertNull(decoded.previousProfileId)
        assertTrue(decoded.activeProfileAppliedByRoutine)
        assertTrue(decoded.pausedByRoutine)
        assertEquals("tok-abc", decoded.routineConfig.shortcutToken)
        assertEquals(setOf("prof-1"), decoded.routineConfig.enabledProfileIds)
        assertEquals("pause:OK", decoded.routineConfig.lastActionSummary)
        assertEquals(1, decoded.events.size)
        assertEquals("VERIFIED", decoded.events[0].result)
    }

    @Test
    fun decode_migratesV1OwnedRulesToManualBlockedUids() {
        val v1Json = """
            {
              "schemaVersion": 1,
              "bootId": "boot-v1",
              "initialChain3Enabled": false,
              "moduleActivatedChain3": true,
              "ownedRules": {
                "10300": {
                  "uid": 10300,
                  "userId": 0,
                  "packageName": "com.example.legacy",
                  "label": "Legacy",
                  "initialEnabled": true,
                  "appliedAtMs": 1700000000000,
                  "verified": true
                }
              },
              "events": []
            }
        """.trimIndent()

        val decoded = FirewallStore.decode(v1Json)
        assertFalse(decoded.corrupted)
        assertEquals(setOf(10300), decoded.manualBlockedUids)
        assertEquals(1, decoded.ownedRules.size)
        assertTrue(decoded.profiles.isEmpty())
        assertTrue(decoded.tempBlocks.isEmpty())
        assertFalse(decoded.routineConfig.enabled)
    }

    @Test
    fun decode_flagsCorruptJsonInsteadOfSilentlyDiscarding() {
        val corrupt = FirewallStore.decode("{not-valid-json")
        assertTrue(corrupt.corrupted)
    }
}
