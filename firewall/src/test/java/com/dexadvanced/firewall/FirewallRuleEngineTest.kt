package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallRuleEngineTest {

    private val fullHelp = HelpCapabilities(
        hasGetChain3 = true,
        hasSetChain3 = true,
        hasGetPackageNetworking = true,
        hasSetPackageNetworking = true,
        supportsUserFlag = true,
    )

    private fun normalApp(pkg: String = "com.example.browser", uid: Int = 10200) = FirewallAppEntry(
        packageName = pkg,
        label = "Browser",
        uid = uid,
        userId = 0,
        appId = uid,
        holdsInternetPermission = true,
        sharedUidPackages = listOf(pkg),
        installedUserIds = listOf(0),
        protectionReason = ProtectionReason.NONE,
        networkState = NetworkAccessState.ALLOWED,
    )

    @Test
    fun planBlockApp_enablesChain3WhenDisabledAndNoForeignRules() {
        val probe = FirewallProbeResult(
            supportState = FirewallSupportState.READY,
            shellUid = 2000,
            help = fullHelp,
            chain3Enabled = false,
            trafficController = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = emptySet()),
        )
        val decision = FirewallRuleEngine.planBlockApp(normalApp(), probe, FirewallStoreState(), wantBlocked = true)
        assertTrue(decision.allowed)
        assertTrue(decision.needsEnableChain3)
    }

    @Test
    fun planBlockApp_refusesToClearForeignRule() {
        val probe = FirewallProbeResult(
            supportState = FirewallSupportState.READY,
            shellUid = 2000,
            help = fullHelp,
            chain3Enabled = true,
            trafficController = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(10200)),
        )
        val decision = FirewallRuleEngine.planBlockApp(normalApp(), probe, FirewallStoreState(), wantBlocked = false)
        assertFalse(decision.allowed)
        assertEquals("foreign_rule_not_owned", decision.reason)
    }

    @Test
    fun verifyEffectiveState_requiresAgreementBetweenCmdAndBpfMap() {
        val tcBlocked = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(10200))
        val verifiedBlocked = FirewallRuleEngine.verifyEffectiveState(10200, true, false, tcBlocked)
        assertTrue(verifiedBlocked.verified)
        assertEquals(NetworkAccessState.BLOCKED, verifiedBlocked.state)

        // Mismatch: cmd says disabled (blocked) but BPF map does not contain UID -> UNVERIFIED!
        val tcEmpty = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = emptySet())
        val mismatch = FirewallRuleEngine.verifyEffectiveState(10200, true, false, tcEmpty)
        assertFalse(mismatch.verified)
        assertEquals(NetworkAccessState.UNVERIFIED, mismatch.state)

        // Unreadable trafficcontroller -> UNVERIFIED!
        val unreadable = FirewallRuleEngine.verifyEffectiveState(
            10200, true, false, TrafficControllerSnapshot(readable = false),
        )
        assertFalse(unreadable.verified)
        assertEquals(NetworkAccessState.UNVERIFIED, unreadable.state)
    }

    @Test
    fun planRestoreAll_disablesChain3OnlyWhenModuleActivatedAndNoForeignRules() {
        val owned = mapOf(10200 to OwnedRule(10200, 0, "com.example.browser", "Browser", true, 100L))
        val storeOwned = FirewallStoreState(
            bootId = "boot-1",
            initialChain3Enabled = false,
            moduleActivatedChain3 = true,
            ownedRules = owned,
        )

        val cleanRestore = FirewallRuleEngine.planRestoreAll(storeOwned, bpfBlockedUids = setOf(10200))
        assertTrue(cleanRestore.disableChain3AfterRestore)
        assertEquals(1, cleanRestore.rulesToRestore.size)

        // If an external rule exists, keep chain3 enabled!
        val withForeign = FirewallRuleEngine.planRestoreAll(storeOwned, bpfBlockedUids = setOf(10200, 10999))
        assertFalse(withForeign.disableChain3AfterRestore)

        // If chain3 was already enabled before module ran, keep it enabled!
        val preEnabled = storeOwned.copy(initialChain3Enabled = true, moduleActivatedChain3 = false)
        assertFalse(FirewallRuleEngine.planRestoreAll(preEnabled, setOf(10200)).disableChain3AfterRestore)
    }

    @Test
    fun isPostRebootReset_detectsClearedRulesOnNewBoot() {
        val owned = mapOf(10200 to OwnedRule(10200, 0, "com.example.browser", "Browser", true, 100L))
        val store = FirewallStoreState(bootId = "boot-aaa", ownedRules = owned)
        assertFalse(FirewallRuleEngine.isPostRebootReset(store, "boot-aaa", true, setOf(10200)))
        assertTrue(FirewallRuleEngine.isPostRebootReset(store, "boot-bbb", false, emptySet()))
        assertTrue(FirewallRuleEngine.isPostRebootReset(store, "boot-bbb", true, emptySet()))
    }

    @Test
    fun planBlockApp_rejectsWhenShizukuDisconnectedOrJournalCorrupted() {
        val disconnected = FirewallProbeResult(
            supportState = FirewallSupportState.SHIZUKU_DISCONNECTED,
            help = fullHelp,
        )
        val resDisconnected = FirewallRuleEngine.planBlockApp(normalApp(), disconnected, FirewallStoreState(), true)
        assertFalse(resDisconnected.allowed)

        val ready = FirewallProbeResult(
            supportState = FirewallSupportState.READY,
            shellUid = 2000,
            help = fullHelp,
            chain3Enabled = false,
            trafficController = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true),
        )
        val resCorrupt = FirewallRuleEngine.planBlockApp(
            normalApp(), ready, FirewallStoreState(corrupted = true), true,
        )
        assertFalse(resCorrupt.allowed)
        assertEquals("journal_corrupted", resCorrupt.reason)
    }

    @Test
    fun recordRuleAppliedAndRemoved_preservesInitialChain3AcrossMultipleApps() {
        val app1 = normalApp("com.example.one", 10201)
        val app2 = normalApp("com.example.two", 10202)
        val s1 = FirewallRuleEngine.recordRuleApplied(
            FirewallStoreState(), "boot-1", initialChain3BeforeAction = false,
            moduleJustActivatedChain3 = true, app = app1, initialPackageEnabled = true, nowMs = 10L,
        )
        assertEquals(false, s1.initialChain3Enabled)
        assertTrue(s1.moduleActivatedChain3)

        val s2 = FirewallRuleEngine.recordRuleApplied(
            s1, "boot-1", initialChain3BeforeAction = true,
            moduleJustActivatedChain3 = false, app = app2, initialPackageEnabled = true, nowMs = 20L,
        )
        assertEquals(false, s2.initialChain3Enabled)
        assertTrue(s2.moduleActivatedChain3)
        assertEquals(2, s2.ownedRules.size)

        val s3 = FirewallRuleEngine.recordRuleRemoved(s2, 10201, app1.packageName, 30L)
        assertEquals(1, s3.ownedRules.size)
        assertFalse(s3.ownedRules.containsKey(10201))
        assertTrue(s3.ownedRules.containsKey(10202))
    }

    @Test
    fun planBlockApp_rejectsWhenUnownedSameAppIdBlockedWithoutUserFlag() {
        val noUserFlagHelp = fullHelp.copy(supportsUserFlag = false)
        val probe = FirewallProbeResult(
            supportState = FirewallSupportState.READY,
            shellUid = 2000,
            help = noUserFlagHelp,
            chain3Enabled = true,
            trafficController = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(15010200)),
        )
        val res = FirewallRuleEngine.planBlockApp(normalApp("org.telegram.messenger", 10200), probe, FirewallStoreState(), true)
        assertFalse(res.allowed)
        assertEquals("same_appid_unverified_rule_exists", res.reason)
    }

    @Test
    fun recordRuleAppliedAndRestore_handlesSecureFolderMultiUidAndPartialRemaining() {
        val tg = normalApp("org.telegram.messenger", 10200)
        val applied = FirewallRuleEngine.recordRuleApplied(
            store = FirewallStoreState(),
            bootId = "boot-1",
            initialChain3BeforeAction = false,
            moduleJustActivatedChain3 = true,
            app = tg,
            initialPackageEnabled = true,
            nowMs = 100L,
            affectedUids = setOf(10200, 15010200, 10999), // 10999 has wrong appId and MUST be ignored
        )
        val storedRule = applied.ownedRules[10200]!!
        assertEquals(setOf(10200, 15010200), storedRule.allOwnedUids)

        // All blocked UIDs belong to module => chain3 CAN be disabled on full restore.
        assertTrue(FirewallRuleEngine.planRestoreAll(applied, setOf(10200, 15010200)).disableChain3AfterRestore)
        // If an unverified sibling for ANOTHER app remains => chain3 must NOT be disabled.
        assertFalse(FirewallRuleEngine.planRestoreAll(applied, setOf(10200, 15010200, 15010555)).disableChain3AfterRestore)

        // Reboot reset checks ALL owned UIDs, not only primary.
        assertFalse(FirewallRuleEngine.isPostRebootReset(applied, "boot-2", true, setOf(15010200)))
        assertTrue(FirewallRuleEngine.isPostRebootReset(applied, "boot-2", false, emptySet()))

        // Partial unblock keeps the still-blocked sibling UID in affectedUids and marks unverified.
        val partial = FirewallRuleEngine.recordRulePartialRemaining(
            applied, storedRule, setOf(15010200), 200L, "sibling_still_blocked:15010200@u150",
        )
        assertEquals(setOf(15010200), partial.ownedRules[10200]?.affectedUids)
        assertFalse(partial.ownedRules[10200]!!.verified)
    }

    @Test
    fun planBlockApp_refusesUnblockWhenUnownedSameAppIdSiblingBlockedWithoutUserFlag() {
        val noUserFlagHelp = fullHelp.copy(supportsUserFlag = false)
        // Primary UID 10200 is owned, but Secure Folder sibling 15010200 is NOT proven owned!
        val legacyOwned = mapOf(
            10200 to OwnedRule(10200, 0, "org.telegram.messenger", "Telegram", true, 100L, true, setOf(10200), 10200),
        )
        val store = FirewallStoreState(ownedRules = legacyOwned)
        val probe = FirewallProbeResult(
            supportState = FirewallSupportState.READY,
            shellUid = 2000,
            help = noUserFlagHelp,
            chain3Enabled = true,
            trafficController = TrafficControllerSnapshot(
                readable = true,
                hasUidOwnerMap = true,
                blockedUids = setOf(10200, 15010200),
            ),
        )

        val unblockDecision = FirewallRuleEngine.planBlockApp(
            normalApp("org.telegram.messenger", 10200), probe, store, wantBlocked = false,
        )
        assertFalse(unblockDecision.allowed)
        assertEquals("same_appid_unverified_rule_exists", unblockDecision.reason)

        // When BOTH 10200 and 15010200 are proven owned in affectedUids, unblocking IS allowed.
        val provenOwned = mapOf(
            10200 to OwnedRule(10200, 0, "org.telegram.messenger", "Telegram", true, 100L, true, setOf(10200, 15010200), 10200),
        )
        val provenDecision = FirewallRuleEngine.planBlockApp(
            normalApp("org.telegram.messenger", 10200), probe, FirewallStoreState(ownedRules = provenOwned), wantBlocked = false,
        )
        assertTrue(provenDecision.allowed)
    }

    @Test
    fun planRestoreAll_skipsOwnedRuleWhenUnownedSameAppIdSiblingExistsWithoutUserFlag() {
        val owned = mapOf(
            10200 to OwnedRule(10200, 0, "org.telegram.messenger", "Telegram", true, 100L, true, setOf(10200), 10200),
            10201 to OwnedRule(10201, 0, "com.example.safe", "Safe", true, 100L, true, setOf(10201), 10201),
        )
        val store = FirewallStoreState(
            bootId = "boot-1",
            initialChain3Enabled = false,
            moduleActivatedChain3 = true,
            ownedRules = owned,
        )
        // 15010200 shares appId 10200 with Telegram, NOT proven owned.
        val plan = FirewallRuleEngine.planRestoreAll(
            store = store,
            bpfBlockedUids = setOf(10200, 15010200, 10201),
            supportsUserFlag = false,
        )
        assertEquals(listOf(10201), plan.rulesToRestore.map { it.uid })
        assertEquals(mapOf(10200 to "same_appid_unverified_rule_exists"), plan.skippedUnsafeRules)
        assertFalse(plan.disableChain3AfterRestore)
    }

    @Test
    fun checkPackageMutationGuard_rejectsUnreadableBpfAndUnownedRulesBeforeExecution() {
        val unreadable = TrafficControllerSnapshot(readable = false)
        assertEquals(
            "trafficcontroller_unreadable",
            FirewallRuleEngine.checkPackageMutationGuard(10200, 10200, wantBlocked = false, useUserFlag = false, unreadable, emptyMap()),
        )

        val tcWithUnownedSibling = TrafficControllerSnapshot(
            readable = true,
            hasUidOwnerMap = true,
            blockedUids = setOf(10200, 15010200),
        )
        val ownedOnlyPrimary = mapOf(
            10200 to OwnedRule(10200, 0, "org.telegram.messenger", "Telegram", true, 100L, true, setOf(10200), 10200),
        )
        assertEquals(
            "same_appid_unverified_rule_exists",
            FirewallRuleEngine.checkPackageMutationGuard(10200, 10200, wantBlocked = false, useUserFlag = false, tcWithUnownedSibling, ownedOnlyPrimary),
        )
        // Passing --user flag scopes mutation to single user, so sibling in another user is unaffected.
        assertEquals(
            null,
            FirewallRuleEngine.checkPackageMutationGuard(10200, 10200, wantBlocked = false, useUserFlag = true, tcWithUnownedSibling, ownedOnlyPrimary),
        )
        // Unowned primary UID cannot be unblocked even with --user flag.
        assertEquals(
            "foreign_rule_not_owned",
            FirewallRuleEngine.checkPackageMutationGuard(10200, 10200, wantBlocked = false, useUserFlag = true, tcWithUnownedSibling, emptyMap()),
        )
    }
}
