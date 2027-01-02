package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TaskManagerSafetyPolicyTest {

    @Test
    fun protectsCoreSystemSelfShizukuDexAndLauncherPackages() {
        assertEquals(
            ProtectionReason.SELF,
            TaskManagerSafetyPolicy.evaluateProtection("com.dexadvanced.app", 10200, 0, false, listOf("com.dexadvanced.app")),
        )
        assertEquals(
            ProtectionReason.SHIZUKU,
            TaskManagerSafetyPolicy.evaluateProtection("moe.shizuku.privileged.api", 10201, 0, false, emptyList()),
        )
        assertEquals(
            ProtectionReason.CRITICAL_PACKAGE,
            TaskManagerSafetyPolicy.evaluateProtection("com.android.systemui", 10050, 0, false, emptyList()),
        )
        assertEquals(
            ProtectionReason.CRITICAL_PACKAGE,
            TaskManagerSafetyPolicy.evaluateProtection("com.android.settings", 1000, 0, false, emptyList()),
        )
        assertEquals(
            ProtectionReason.SAMSUNG_DEX,
            TaskManagerSafetyPolicy.evaluateProtection("com.samsung.android.desktopsystemui", 10100, 0, false, emptyList()),
        )
        assertEquals(
            ProtectionReason.LAUNCHER,
            TaskManagerSafetyPolicy.evaluateProtection("com.custom.launcher", 10210, 0, false, emptyList(), launcherPackages = setOf("com.custom.launcher")),
        )
        assertEquals(
            ProtectionReason.SYSTEM_UID,
            TaskManagerSafetyPolicy.evaluateProtection("com.example.sys", 1000, 0, false, emptyList()),
        )
        assertEquals(
            ProtectionReason.PERSISTENT_APP,
            TaskManagerSafetyPolicy.evaluateProtection("com.example.persist", 10220, 0, true, emptyList()),
        )
    }

    @Test
    fun protectsSharedUidAndUnverifiedMultiUser() {
        assertEquals(
            ProtectionReason.SHARED_UID,
            TaskManagerSafetyPolicy.evaluateProtection(
                packageName = "com.example.app",
                uid = 10250,
                userId = 0,
                isPersistent = false,
                sharedUidPackages = listOf("com.example.app", "com.example.helper"),
            ),
        )
        assertEquals(
            ProtectionReason.MULTI_USER_UNVERIFIED,
            TaskManagerSafetyPolicy.evaluateProtection(
                packageName = "com.example.app",
                uid = 15010250,
                userId = 150,
                isPersistent = false,
                sharedUidPackages = listOf("com.example.app"),
                userVerified = false,
                supportsUserFlag = true,
            ),
        )
        assertEquals(
            ProtectionReason.NONE,
            TaskManagerSafetyPolicy.evaluateProtection(
                packageName = "com.example.app",
                uid = 10250,
                userId = 0,
                isPersistent = false,
                sharedUidPackages = listOf("com.example.app"),
            ),
        )
    }

    @Test
    fun buildForceStopCommandRejectsInvalidPackagesAndNegativeUsers() {
        assertNull(TaskManagerSafetyPolicy.buildForceStopCommand("com.example.app", -1))
        assertNull(TaskManagerSafetyPolicy.buildForceStopCommand("com.example.app; rm -rf /", 0))
        assertNull(TaskManagerSafetyPolicy.buildForceStopCommand("invalid", 0))
        val cmd = TaskManagerSafetyPolicy.buildForceStopCommand("com.example.app", 0)
        assertNotNull(cmd)
        assertEquals(listOf("/system/bin/am", "force-stop", "--user", "0", "com.example.app"), cmd)
    }

    @Test
    fun batchStopSummaryCategorizesAllOutcomes() {
        val a = AppTaskEntry("com.a", "A", 10200, 0)
        val b = AppTaskEntry("com.b", "B", 10201, 0)
        val c = AppTaskEntry("com.c", "C", 10202, 0, protectionReason = ProtectionReason.SELF)
        val d = AppTaskEntry("com.d", "D", 10203, 0)
        val e = AppTaskEntry("com.e", "E", 10204, 0)
        val summary = BatchStopSummary(
            listOf(
                BatchStopItemResult(a, ForceStopResult("com.a", 0, ForceStopStatus.SUCCESS_VERIFIED)),
                BatchStopItemResult(b, ForceStopResult("com.b", 0, ForceStopStatus.FAILED)),
                BatchStopItemResult(c, ForceStopResult("com.c", 0, ForceStopStatus.PROTECTED_SKIPPED)),
                BatchStopItemResult(d, ForceStopResult("com.d", 0, ForceStopStatus.UNVERIFIED)),
                BatchStopItemResult(e, ForceStopResult("com.e", 0, ForceStopStatus.SHIZUKU_DISCONNECTED)),
            ),
        )
        assertEquals(1, summary.succeededCount)
        assertEquals(2, summary.failedCount)
        assertEquals(1, summary.skippedProtectedCount)
        assertEquals(1, summary.unverifiedCount)
    }
}
