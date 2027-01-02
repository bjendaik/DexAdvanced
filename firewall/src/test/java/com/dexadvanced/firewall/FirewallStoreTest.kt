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
                allowFirewallShortcut = true,
                disabledProfileIds = setOf("prof-1"),
                shortcutToken = "tok-abc",
                lastActionSummary = "firewall_stop:paused",
                lastActionAtMs = 1_700_000_002_000L,
            ),
            firewallRoutineActive = true,
            activeProfileRoutineStack = listOf("prof-1"),
            preRoutineProfileId = "prof-1",
            preRoutinePaused = true,
            routinePendingReconcile = true,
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
        assertEquals(FirewallStoreState.CURRENT_SCHEMA_VERSION, decoded.schemaVersion)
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
        assertTrue(decoded.firewallRoutineActive)
        assertEquals(listOf("prof-1"), decoded.activeProfileRoutineStack)
        assertEquals("prof-1", decoded.preRoutineProfileId)
        assertTrue(decoded.preRoutinePaused)
        assertTrue(decoded.routinePendingReconcile)
        assertEquals("tok-abc", decoded.routineConfig.shortcutToken)
        assertTrue(decoded.routineConfig.allowFirewallShortcut)
        assertEquals(setOf("prof-1"), decoded.routineConfig.disabledProfileIds)
        assertEquals("firewall_stop:paused", decoded.routineConfig.lastActionSummary)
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
    fun decode_migratesDev6V2WithoutAutoClaimingSiblingUidsAndRoundTripsMultiUid() {
        val v2Json = """
            {
              "schemaVersion": 2,
              "bootId": "boot-dev6",
              "initialChain3Enabled": false,
              "moduleActivatedChain3": true,
              "ownedRules": {
                "10234": {
                  "uid": 10234,
                  "userId": 0,
                  "packageName": "org.telegram.messenger",
                  "label": "Telegram",
                  "initialEnabled": true,
                  "appliedAtMs": 1700000000000,
                  "verified": true
                }
              },
              "manualBlockedUids": [10234],
              "tempBlocks": {},
              "profiles": [],
              "events": []
            }
        """.trimIndent()

        val migrated = FirewallStore.decode(v2Json)
        assertFalse(migrated.corrupted)
        assertEquals(6, migrated.schemaVersion)
        assertEquals(setOf(10234), migrated.ownedRules[10234]?.allOwnedUids)
        assertEquals(10234, migrated.ownedRules[10234]?.effectiveAppId)
        // Sibling 15010234 from Secure Folder is NOT auto-claimed on migration.
        assertEquals(
            setOf(15010234),
            FirewallSafetyPolicy.classifyBlockedUids(setOf(10234, 15010234), migrated.ownedRules).unverifiedUids,
        )

        // Once explicitly recorded by DEV7 diff, affectedUids persists across save/load.
        val withMulti = migrated.copy(
            ownedRules = mapOf(
                10234 to migrated.ownedRules[10234]!!.copy(affectedUids = setOf(10234, 15010234), sourceAppId = 10234),
            ),
        )
        val roundTripped = FirewallStore.decode(FirewallStore.encode(withMulti).toString())
        assertEquals(setOf(10234, 15010234), roundTripped.ownedRules[10234]?.allOwnedUids)
        assertTrue(
            FirewallSafetyPolicy.classifyBlockedUids(setOf(10234, 15010234), roundTripped.ownedRules).unverifiedUids.isEmpty(),
        )
    }

    @Test
    fun decode_migratesDev7V3ToDev11V6PreservingMultiUidRulesProfilesAndToken() {
        val v3Json = """
            {
              "schemaVersion": 3,
              "bootId": "boot-dev7",
              "initialChain3Enabled": false,
              "moduleActivatedChain3": true,
              "ownedRules": {
                "10234": {
                  "uid": 10234,
                  "userId": 0,
                  "packageName": "org.telegram.messenger",
                  "label": "Telegram",
                  "initialEnabled": true,
                  "appliedAtMs": 1700000000000,
                  "verified": true,
                  "affectedUids": [10234, 15010234],
                  "sourceAppId": 10234
                }
              },
              "manualBlockedUids": [10234],
              "tempBlocks": {},
              "profiles": [
                {
                  "id": "prof-work",
                  "name": "Work",
                  "blockedPackages": ["com.game"],
                  "createdAtMs": 1700000000000,
                  "updatedAtMs": 1700000000000
                }
              ],
              "routineConfig": {
                "enabled": true,
                "shortcutToken": "legacy-tok-99",
                "allowEnableResume": true,
                "allowPause": true,
                "allowRestorePrevious": true,
                "allowRestoreAll": true,
                "enabledProfileIds": ["prof-work"]
              },
              "events": []
            }
        """.trimIndent()

        val migrated = FirewallStore.decode(v3Json)
        assertFalse(migrated.corrupted)
        assertEquals(6, migrated.schemaVersion)
        assertEquals(setOf(10234, 15010234), migrated.ownedRules[10234]?.allOwnedUids)
        assertEquals(setOf(10234), migrated.manualBlockedUids)
        assertEquals(1, migrated.profiles.size)
        assertEquals("prof-work", migrated.profiles[0].id)
        assertNull(migrated.profiles[0].dnsConfig)
        assertTrue(migrated.routineConfig.enabled)
        assertEquals("legacy-tok-99", migrated.routineConfig.shortcutToken)
        assertTrue(migrated.routineConfig.allowFirewallShortcut)
        assertTrue(migrated.routineConfig.disabledProfileIds.isEmpty())
        assertTrue(migrated.routineConfig.dnsShortcuts.isEmpty())
        assertFalse(migrated.dnsJournal.owned)
        assertFalse(migrated.autoDnsConfig.enabled)
        assertTrue(migrated.autoDnsConfig.rules.isEmpty())
        assertFalse(migrated.firewallRoutineActive)
        assertTrue(migrated.activeProfileRoutineStack.isEmpty())
        assertFalse(migrated.routinePendingReconcile)
    }

    @Test
    fun encodeDecode_roundTripsProfileDnsDnsShortcutsDnsJournalAndAutoDns() {
        val state = FirewallStoreState(
            profiles = listOf(
                FirewallProfile(
                    id = "p-game",
                    name = "Game",
                    blockedPackages = setOf("com.chat"),
                    dnsConfig = PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE),
                ),
                FirewallProfile(
                    id = "p-keep",
                    name = "Default DNS",
                    blockedPackages = setOf("com.social"),
                    dnsConfig = null,
                ),
            ),
            routineConfig = RoutineIntegrationConfig(
                enabled = true,
                shortcutToken = "tok-v5",
                dnsShortcuts = listOf(
                    DnsShortcutEntry("cloudflare", PrivateDnsConfig(PrivateDnsPreset.CLOUDFLARE), enabled = true),
                    DnsShortcutEntry("nextdns", PrivateDnsConfig(PrivateDnsPreset.NEXTDNS, "abc123.dns.nextdns.io"), enabled = false),
                ),
            ),
            dnsJournal = PrivateDnsJournal(
                owned = true,
                previousMode = "opportunistic",
                previousSpecifier = null,
                appliedMode = "hostname",
                appliedSpecifier = "one.one.one.one",
                ownerStack = listOf(PrivateDnsLease("profile:p-game", "hostname", "one.one.one.one")),
                pendingRestore = true,
                externalConflictDetected = false,
                updatedAtMs = 1_700_000_010_000L,
            ),
            autoDnsConfig = AutoDnsConfig(
                enabled = true,
                defaultDnsConfig = PrivateDnsConfig(PrivateDnsPreset.AUTOMATIC),
                rules = listOf(
                    AutoDnsRule("org.telegram.messenger", 0, "Telegram", PrivateDnsConfig(PrivateDnsPreset.QUAD9)),
                    AutoDnsRule("com.android.chrome", 150, "Chrome SF", PrivateDnsConfig(PrivateDnsPreset.ADGUARD)),
                ),
            ),
        )
        val decoded = FirewallStore.decode(FirewallStore.encode(state).toString())
        assertFalse(decoded.corrupted)
        assertEquals(6, decoded.schemaVersion)
        assertEquals(PrivateDnsPreset.CLOUDFLARE, decoded.profiles[0].dnsConfig?.preset)
        assertNull(decoded.profiles[1].dnsConfig)
        assertEquals(2, decoded.routineConfig.dnsShortcuts.size)
        assertTrue(decoded.routineConfig.dnsShortcuts[0].enabled)
        assertEquals("abc123.dns.nextdns.io", decoded.routineConfig.dnsShortcuts[1].config.customHostname)
        assertTrue(decoded.dnsJournal.owned)
        assertEquals("opportunistic", decoded.dnsJournal.previousMode)
        assertEquals("one.one.one.one", decoded.dnsJournal.appliedSpecifier)
        assertTrue(decoded.dnsJournal.pendingRestore)
        assertEquals(1, decoded.dnsJournal.ownerStack.size)
        assertTrue(decoded.autoDnsConfig.enabled)
        assertEquals(PrivateDnsPreset.AUTOMATIC, decoded.autoDnsConfig.defaultDnsConfig?.preset)
        assertEquals(2, decoded.autoDnsConfig.rules.size)
        assertEquals("150:com.android.chrome", decoded.autoDnsConfig.rules[1].id)
    }

    @Test
    fun decode_flagsCorruptJsonInsteadOfSilentlyDiscarding() {
        val corrupt = FirewallStore.decode("{not-valid-json")
        assertTrue(corrupt.corrupted)
    }
}
