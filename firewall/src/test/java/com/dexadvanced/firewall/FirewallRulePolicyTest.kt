package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallRulePolicyTest {

    private fun app(
        pkg: String,
        uid: Int,
        isProtected: Boolean = false,
        foreignRule: Boolean = false,
    ): FirewallAppEntry = FirewallAppEntry(
        packageName = pkg,
        label = pkg,
        uid = uid,
        userId = 0,
        appId = uid,
        protectionReason = if (isProtected) ProtectionReason.CRITICAL_PACKAGE else ProtectionReason.NONE,
        foreignRule = foreignRule,
    )

    @Test
    fun customDuration_enforcesBounds() {
        assertFalse(FirewallRulePolicy.isValidCustomDuration(0))
        assertFalse(FirewallRulePolicy.isValidCustomDuration(-5))
        assertTrue(FirewallRulePolicy.isValidCustomDuration(1))
        assertTrue(FirewallRulePolicy.isValidCustomDuration(60))
        assertTrue(FirewallRulePolicy.isValidCustomDuration(FirewallRulePolicy.MAX_CUSTOM_MINUTES))
        assertFalse(FirewallRulePolicy.isValidCustomDuration(FirewallRulePolicy.MAX_CUSTOM_MINUTES + 1))
    }

    @Test
    fun sourcesForUid_distinguishesManualTempProfileAutomationAndExternal() {
        val profile = FirewallProfile("p1", "Work", setOf("com.a", "com.b"))
        val store = FirewallStoreState(
            manualBlockedUids = setOf(1001),
            tempBlocks = mapOf(
                1001 to TempBlockRule(1001, 0, "com.a", "A", 15, 100L, 1000L, 2000L, "b1"),
            ),
            profiles = listOf(profile),
            activeProfileId = "p1",
            activeProfileAppliedByRoutine = true,
        )

        val sourcesA = FirewallRulePolicy.sourcesForUid(1001, "com.a", store, isForeignRule = false)
        assertEquals(setOf(RuleSource.MANUAL, RuleSource.TEMPORARY, RuleSource.AUTOMATION), sourcesA)

        val sourcesExt = FirewallRulePolicy.sourcesForUid(1099, "com.ext", store, isForeignRule = true)
        assertEquals(setOf(RuleSource.EXTERNAL), sourcesExt)
    }

    @Test
    fun canUnblockAfterRemovingSource_keepsAppBlockedWhenProfileOrManualStillApplies() {
        val profile = FirewallProfile("p1", "Work", setOf("com.social"))
        val temp = TempBlockRule(1020, 0, "com.social", "Social", 30, 100L, 5000L, 5000L, "boot-1")
        val storeWithProfileAndTemp = FirewallStoreState(
            tempBlocks = mapOf(1020 to temp),
            profiles = listOf(profile),
            activeProfileId = "p1",
        )
        // Temp expiry must NOT unblock while Work profile still blocks com.social.
        assertFalse(
            FirewallRulePolicy.canUnblockAfterRemovingSource(1020, "com.social", storeWithProfileAndTemp, RuleSource.TEMPORARY),
        )
        // Removing profile must NOT unblock while temp block is still active.
        assertFalse(
            FirewallRulePolicy.canUnblockAfterRemovingSource(1020, "com.social", storeWithProfileAndTemp, RuleSource.PROFILE),
        )
        // Once only temp remains, expiry CAN unblock.
        val tempOnly = storeWithProfileAndTemp.copy(activeProfileId = null)
        assertTrue(
            FirewallRulePolicy.canUnblockAfterRemovingSource(1020, "com.social", tempOnly, RuleSource.TEMPORARY),
        )
        // Manual + temp: expiring temp keeps manual block active.
        val manualAndTemp = tempOnly.copy(manualBlockedUids = setOf(1020))
        assertFalse(
            FirewallRulePolicy.canUnblockAfterRemovingSource(1020, "com.social", manualAndTemp, RuleSource.TEMPORARY),
        )
    }

    @Test
    fun computeDesiredBlockedUids_respectsPauseProtectedAndForeign() {
        val apps = mapOf(
            "com.a" to app("com.a", 1001),
            "com.sys" to app("com.sys", 1002, isProtected = true),
            "com.ext" to app("com.ext", 1003, foreignRule = true),
        )
        val profile = FirewallProfile("p1", "Night", setOf("com.a", "com.sys", "com.ext"))
        val store = FirewallStoreState(
            manualBlockedUids = setOf(1010),
            tempBlocks = mapOf(
                1011 to TempBlockRule(1011, 0, "com.t", "T", 15, 0L, 900_000L, 900_000L, "b1"),
                1012 to TempBlockRule(1012, 0, "com.exp", "E", 15, 0L, 100L, 100L, "b1", pendingRestore = true),
            ),
            profiles = listOf(profile),
            activeProfileId = "p1",
        )
        assertEquals(setOf(1010, 1011, 1001), FirewallRulePolicy.computeDesiredBlockedUids(store, apps))

        val paused = store.copy(pausedByRoutine = true)
        assertTrue(FirewallRulePolicy.computeDesiredBlockedUids(paused, apps).isEmpty())
    }

    @Test
    fun computeDiff_switchesMinimallyWithoutTouchingForeignUids() {
        val diff = FirewallRulePolicy.computeDiff(
            currentBlockedOwnedUids = setOf(1001, 1002, 1099),
            desiredBlockedUids = setOf(1002, 1003, 1099),
            foreignBlockedUids = setOf(1099),
        )
        assertEquals(setOf(1003), diff.toBlock)
        assertEquals(setOf(1001), diff.toUnblock)
        assertEquals(setOf(1002), diff.retained)
    }

    @Test
    fun evaluateTempBlocks_usesMonotonicClockOnSameBootAndClearsOnReboot() {
        val rule = FirewallRulePolicy.createTempBlockRule(
            app = app("com.chat", 1050),
            durationMinutes = 30,
            bootId = "boot-A",
            nowElapsedMs = 10_000L,
            nowWallMs = 1_700_000_000_000L,
        )
        val map = mapOf(1050 to rule)

        // Wall clock jumps +10 hours forward, monotonic only advanced 5 minutes => still active!
        val afterClockJump = FirewallRulePolicy.evaluateTempBlocks(
            tempBlocks = map,
            currentBootId = "boot-A",
            currentElapsedMs = 10_000L + 5 * 60_000L,
            currentWallMs = 1_700_000_000_000L + 10 * 3_600_000L,
        )
        assertEquals(1, afterClockJump.activeRules.size)
        assertTrue(afterClockJump.expiredRules.isEmpty())
        assertEquals(
            25 * 60_000L,
            FirewallRulePolicy.remainingMs(
                rule, "boot-A", 10_000L + 5 * 60_000L, 1_700_000_000_000L + 10 * 3_600_000L,
            ),
        )

        // Monotonic passes 30 minutes => expired!
        val expired = FirewallRulePolicy.evaluateTempBlocks(
            tempBlocks = map,
            currentBootId = "boot-A",
            currentElapsedMs = 10_000L + 30 * 60_000L,
            currentWallMs = 1_700_000_000_000L,
        )
        assertEquals(1, expired.expiredRules.size)
        assertTrue(expired.activeRules.isEmpty())

        // Boot ID changed => rebootClearedRules (never auto-reblock).
        val rebooted = FirewallRulePolicy.evaluateTempBlocks(
            tempBlocks = map,
            currentBootId = "boot-B",
            currentElapsedMs = 5_000L,
            currentWallMs = 1_700_000_005_000L,
        )
        assertEquals(1, rebooted.rebootClearedRules.size)
        assertTrue(rebooted.expiredRules.isEmpty())
    }

    @Test
    fun formatRemainingCompact_andSanitizeProfileName() {
        assertEquals("1h 15m", FirewallRulePolicy.formatRemainingCompact(75 * 60_000L, isVietnamese = false))
        assertEquals("1g 15p", FirewallRulePolicy.formatRemainingCompact(75 * 60_000L, isVietnamese = true))
        assertEquals("2h", FirewallRulePolicy.formatRemainingCompact(120 * 60_000L, isVietnamese = false))
        assertEquals("2g", FirewallRulePolicy.formatRemainingCompact(120 * 60_000L, isVietnamese = true))
        assertEquals("45s", FirewallRulePolicy.formatRemainingCompact(45_000L, isVietnamese = false))
        assertEquals("Làm việc", FirewallRulePolicy.sanitizeProfileName("  Làm   việc  "))
    }
}
