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
    }
}
