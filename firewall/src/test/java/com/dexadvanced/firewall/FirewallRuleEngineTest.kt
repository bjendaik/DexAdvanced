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
}
