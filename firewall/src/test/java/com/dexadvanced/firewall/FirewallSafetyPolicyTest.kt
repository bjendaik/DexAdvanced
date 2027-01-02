package com.dexadvanced.firewall

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirewallSafetyPolicyTest {

    @Test
    fun uidMath_handlesMultiUserRanges() {
        assertEquals(0, FirewallSafetyPolicy.userIdOf(10234))
        assertEquals(10234, FirewallSafetyPolicy.appIdOf(10234))
        assertEquals(150, FirewallSafetyPolicy.userIdOf(15010234))
        assertEquals(10234, FirewallSafetyPolicy.appIdOf(15010234))
        assertTrue(FirewallSafetyPolicy.isStandardAppUid(10234))
        assertTrue(FirewallSafetyPolicy.isStandardAppUid(15010234))
        assertFalse(FirewallSafetyPolicy.isStandardAppUid(1000))
        assertFalse(FirewallSafetyPolicy.isStandardAppUid(2000))
        assertFalse(FirewallSafetyPolicy.isStandardAppUid(99001))
    }

    @Test
    fun evaluateProtection_protectsSelfShizukuSystemCriticalAndSharedUid() {
        assertEquals(
            ProtectionReason.SELF,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.dexadvanced.app",
                uid = 10300,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.dexadvanced.app"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.SHIZUKU,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "moe.shizuku.privileged.api",
                uid = 10301,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("moe.shizuku.privileged.api"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.SYSTEM_UID,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.android.phone",
                uid = 1001,
                userId = 0,
                isPersistent = true,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.android.phone"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.CRITICAL_PACKAGE,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.android.systemui",
                uid = 10050,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.android.systemui"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.CRITICAL_PACKAGE,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.samsung.android.knox.containercore",
                uid = 10099,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.samsung.android.knox.containercore"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.SHARED_UID,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.example.one",
                uid = 10500,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.example.one", "com.example.two"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
    }

    @Test
    fun evaluateProtection_protectsMultiUserWhenUserFlagUnsupported() {
        assertEquals(
            ProtectionReason.MULTI_USER_AMBIGUOUS,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.example.chat",
                uid = 10410,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.example.chat"),
                installedUserIds = listOf(0, 150),
                supportsUserFlag = false,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.NONE,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.example.chat",
                uid = 10410,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.example.chat"),
                installedUserIds = listOf(0, 150),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
    }

    @Test
    fun classifySupportState_blocksActivationOnForeignRulesOrUnreadableMap() {
        val fullHelp = HelpCapabilities(
            hasGetChain3 = true,
            hasSetChain3 = true,
            hasGetPackageNetworking = true,
            hasSetPackageNetworking = true,
        )
        val unreadableTc = TrafficControllerSnapshot(readable = false)
        assertEquals(
            FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE,
            FirewallSafetyPolicy.classifySupportState(2000, fullHelp, false, unreadableTc, emptyMap(), false),
        )

        val tcWithForeign = TrafficControllerSnapshot(
            readable = true,
            hasUidOwnerMap = true,
            blockedUids = setOf(10777),
        )
        assertEquals(
            FirewallSupportState.FOREIGN_RULES_CONFLICT,
            FirewallSafetyPolicy.classifySupportState(2000, fullHelp, false, tcWithForeign, emptyMap(), false),
        )

        val owned = mapOf(10777 to OwnedRule(10777, 0, "com.example.a", "A", true, 1L))
        assertEquals(
            FirewallSupportState.READY,
            FirewallSafetyPolicy.classifySupportState(2000, fullHelp, false, tcWithForeign, owned, false),
        )

        // Non-2000 shell UID must be rejected.
        assertEquals(
            FirewallSupportState.SHIZUKU_UNSUPPORTED_UID,
            FirewallSafetyPolicy.classifySupportState(10234, fullHelp, false, tcWithForeign, owned, false),
        )

        // Missing chain3 commands must disable controls.
        assertEquals(
            FirewallSupportState.COMMANDS_UNSUPPORTED,
            FirewallSafetyPolicy.classifySupportState(2000, HelpCapabilities(hasGetChain3 = true), false, tcWithForeign, emptyMap(), false),
        )

        // Unreadable chain3 state must disable controls.
        assertEquals(
            FirewallSupportState.CHAIN_STATE_UNREADABLE,
            FirewallSafetyPolicy.classifySupportState(2000, fullHelp, null, tcWithForeign, emptyMap(), false),
        )

        // Shizuku disconnected / unsupported states lock controls.
        assertFalse(FirewallSupportState.SHIZUKU_DISCONNECTED.controlsEnabled)
        assertFalse(FirewallSupportState.SERVICE_BIND_FAILED.controlsEnabled)
        assertFalse(FirewallSupportState.COMMANDS_UNSUPPORTED.controlsEnabled)
        assertFalse(FirewallSupportState.TRAFFIC_CONTROLLER_UNREADABLE.controlsEnabled)
        assertFalse(FirewallSupportState.FOREIGN_RULES_CONFLICT.controlsEnabled)
        assertTrue(FirewallSupportState.READY.controlsEnabled)
    }

    @Test
    fun evaluateProtection_protectsPersistentAndNoInternetApps() {
        assertEquals(
            ProtectionReason.PERSISTENT_APP,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.vendor.daemon",
                uid = 10450,
                userId = 0,
                isPersistent = true,
                holdsInternetPermission = true,
                sharedUidPackages = listOf("com.vendor.daemon"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
        assertEquals(
            ProtectionReason.NO_INTERNET_PERMISSION,
            FirewallSafetyPolicy.evaluateProtection(
                packageName = "com.example.offlinecalc",
                uid = 10451,
                userId = 0,
                isPersistent = false,
                holdsInternetPermission = false,
                sharedUidPackages = listOf("com.example.offlinecalc"),
                installedUserIds = listOf(0),
                supportsUserFlag = true,
                isForeignRule = false,
            ),
        )
    }

    @Test
    fun classifyBlockedUids_separatesOwnedUnverifiedSameAppIdAndForeign() {
        val owned = mapOf(
            10234 to OwnedRule(10234, 0, "org.telegram.messenger", "Telegram", true, 1L, true, setOf(10234, 15010234), 10234),
            10235 to OwnedRule(10235, 0, "com.zing.zalo", "Zalo", true, 1L, true, setOf(10235), 10235),
        )
        val bpf = setOf(10234, 15010234, 10235, 15010235, 10999)
        val result = FirewallSafetyPolicy.classifyBlockedUids(bpf, owned)

        assertEquals(setOf(10234, 15010234, 10235), result.ownedUids)
        assertEquals(setOf(15010235), result.unverifiedUids)
        assertEquals(setOf(10999), result.foreignUids)
        assertEquals(setOf(15010235, 10999), FirewallSafetyPolicy.findForeignBlockedUids(bpf, owned))
    }

    @Test
    fun classifyBlockedUids_singleUserAndVerifiedMultiUserHaveNoWarnings() {
        val singleOwned = mapOf(10200 to OwnedRule(10200, 0, "com.example.a", "A", true, 1L))
        val single = FirewallSafetyPolicy.classifyBlockedUids(setOf(10200), singleOwned)
        assertEquals(setOf(10200), single.ownedUids)
        assertTrue(single.unverifiedUids.isEmpty())
        assertTrue(single.foreignUids.isEmpty())

        val multiOwned = mapOf(
            10201 to OwnedRule(10201, 0, "org.telegram.messenger", "Telegram", true, 1L, true, setOf(10201, 15010201), 10201),
            10202 to OwnedRule(10202, 0, "com.zing.zalo", "Zalo", true, 1L, true, setOf(10202, 15010202), 10202),
        )
        val multi = FirewallSafetyPolicy.classifyBlockedUids(setOf(10201, 15010201, 10202, 15010202), multiOwned)
        assertEquals(4, multi.ownedUids.size)
        assertTrue(multi.unverifiedUids.isEmpty())
        assertTrue(multi.foreignUids.isEmpty())
    }

    @Test
    fun extractProvenAffectedUids_onlyClaimsNewlyAddedSameAppIdUidsWhenReadable() {
        val beforeClean = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = emptySet())
        val afterBoth = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(10234, 15010234))
        val both = FirewallSafetyPolicy.extractProvenAffectedUids(10234, 10234, beforeClean, afterBoth)
        assertEquals(setOf(10234, 15010234), both.provenUids)
        assertTrue(both.unexpectedOtherAppIdUids.isEmpty())

        val beforeWithSibling = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(15010234))
        val notClaimed = FirewallSafetyPolicy.extractProvenAffectedUids(10234, 10234, beforeWithSibling, afterBoth)
        assertEquals(setOf(10234), notClaimed.provenUids)
        assertTrue(notClaimed.unexpectedOtherAppIdUids.isEmpty())

        val afterUnexpected = TrafficControllerSnapshot(readable = true, hasUidOwnerMap = true, blockedUids = setOf(10234, 10999))
        val unexpected = FirewallSafetyPolicy.extractProvenAffectedUids(10234, 10234, beforeClean, afterUnexpected)
        assertEquals(setOf(10234), unexpected.provenUids)
        assertEquals(setOf(10999), unexpected.unexpectedOtherAppIdUids)

        val unreadableBefore = TrafficControllerSnapshot(readable = false)
        val safeFallback = FirewallSafetyPolicy.extractProvenAffectedUids(10234, 10234, unreadableBefore, afterBoth)
        assertEquals(setOf(10234), safeFallback.provenUids)

        val unreadableAfter = TrafficControllerSnapshot(readable = false)
        assertTrue(FirewallSafetyPolicy.extractProvenAffectedUids(10234, 10234, beforeClean, unreadableAfter).provenUids.isEmpty())
    }

    @Test
    fun hasUnownedSameAppIdBlocked_detectsUnverifiedSiblingAndIgnoresOwned() {
        assertTrue(FirewallSafetyPolicy.hasUnownedSameAppIdBlocked(10234, 10234, setOf(15010234), emptyMap()))
        val owned = mapOf(10234 to OwnedRule(10234, 0, "org.telegram.messenger", "Telegram", true, 1L, true, setOf(10234, 15010234), 10234))
        assertFalse(FirewallSafetyPolicy.hasUnownedSameAppIdBlocked(10234, 10234, setOf(10234, 15010234), owned))
        assertFalse(FirewallSafetyPolicy.hasUnownedSameAppIdBlocked(10234, 10234, setOf(10999), emptyMap()))
    }
}
