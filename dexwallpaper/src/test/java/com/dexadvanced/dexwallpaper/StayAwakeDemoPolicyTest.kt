package com.dexadvanced.dexwallpaper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StayAwakeDemoPolicyTest {
    @Test
    fun normalizeAndValidateGlobalValues() {
        assertEquals("null", StayAwakeDemoPolicy.normalizeSettingValue(null))
        assertEquals("null", StayAwakeDemoPolicy.normalizeSettingValue(""))
        assertEquals("null", StayAwakeDemoPolicy.normalizeSettingValue("  NULL \n"))
        assertEquals("0", StayAwakeDemoPolicy.normalizeSettingValue(" 0 "))
        assertEquals("1", StayAwakeDemoPolicy.normalizeSettingValue("1"))

        assertTrue(StayAwakeDemoPolicy.isSafeGlobalValue("0"))
        assertTrue(StayAwakeDemoPolicy.isSafeGlobalValue("1"))
        assertFalse(StayAwakeDemoPolicy.isSafeGlobalValue("null"))
        assertFalse(StayAwakeDemoPolicy.isSafeGlobalValue("1; rm -rf /"))
        assertFalse(StayAwakeDemoPolicy.isSafeGlobalValue(""))
    }

    @Test
    fun planEnableFromNullOrZeroBacksUpAndClaimsOwnershipWithoutOverwritingLater() {
        val fromNull = StayAwakeDemoPolicy.planEnable(StayAwakeJournal(), "null")
        assertTrue(fromNull.shouldWrite)
        assertTrue(fromNull.newlyClaimedOwnership)
        assertTrue(fromNull.updatedJournal.hasBackup)
        assertEquals("null", fromNull.updatedJournal.originalValue)
        assertTrue(fromNull.updatedJournal.owned)

        // Subsequent apply while current is 1 must NOT overwrite original backup ("null")
        val second = StayAwakeDemoPolicy.planEnable(fromNull.updatedJournal, "1")
        assertFalse(second.shouldWrite)
        assertFalse(second.newlyClaimedOwnership)
        assertEquals("null", second.updatedJournal.originalValue)
        assertTrue(second.updatedJournal.owned)

        // Subsequent apply if value drifted back to 0 must re-write 1 and KEEP original backup ("null")
        val drifted = StayAwakeDemoPolicy.planEnable(fromNull.updatedJournal, "0")
        assertTrue(drifted.shouldWrite)
        assertFalse(drifted.newlyClaimedOwnership)
        assertEquals("null", drifted.updatedJournal.originalValue)
        assertTrue(drifted.updatedJournal.owned)

        val fromZero = StayAwakeDemoPolicy.planEnable(StayAwakeJournal(), "0")
        assertTrue(fromZero.shouldWrite)
        assertTrue(fromZero.newlyClaimedOwnership)
        assertEquals("0", fromZero.updatedJournal.originalValue)
        assertTrue(fromZero.updatedJournal.owned)
    }

    @Test
    fun planEnableWhenAlreadyOneDoesNotClaimOwnership() {
        val plan = StayAwakeDemoPolicy.planEnable(StayAwakeJournal(), "1")
        assertFalse(plan.shouldWrite)
        assertFalse(plan.newlyClaimedOwnership)
        assertTrue(plan.updatedJournal.hasBackup)
        assertEquals("1", plan.updatedJournal.originalValue)
        assertFalse(plan.updatedJournal.owned)
        assertEquals("not_owned", plan.updatedJournal.recoveryStatus)
    }

    @Test
    fun planRestoreHandlesDeletePutNotOwnedAndExternalChanges() {
        val ownedNull = StayAwakeJournal(hasBackup = true, originalValue = "null", owned = true)
        val restoreNull = StayAwakeDemoPolicy.planRestore(ownedNull, "1")
        assertEquals(StayAwakeRestoreAction.DeleteGlobal, restoreNull.action)
        assertTrue(StayAwakeDemoPolicy.isRestoreVerified(restoreNull.action, "null"))
        assertFalse(StayAwakeDemoPolicy.isRestoreVerified(restoreNull.action, "1"))

        val ownedZero = StayAwakeJournal(hasBackup = true, originalValue = "0", owned = true)
        val restoreZero = StayAwakeDemoPolicy.planRestore(ownedZero, "1")
        assertEquals(StayAwakeRestoreAction.PutGlobal("0"), restoreZero.action)
        assertTrue(StayAwakeDemoPolicy.isRestoreVerified(restoreZero.action, "0"))
        assertFalse(StayAwakeDemoPolicy.isRestoreVerified(restoreZero.action, "1"))

        // External change away from 1 must NOT be overwritten
        val external = StayAwakeDemoPolicy.planRestore(ownedNull, "0")
        assertEquals(StayAwakeRestoreAction.ClearJournalOnly, external.action)
        assertEquals("skipped_external_change", external.updatedJournal.recoveryStatus)
        assertFalse(external.updatedJournal.owned)

        // Not owned journal must NOT touch global setting
        val notOwned = StayAwakeJournal(hasBackup = true, originalValue = "1", owned = false)
        val noop = StayAwakeDemoPolicy.planRestore(notOwned, "1")
        assertEquals(StayAwakeRestoreAction.ClearJournalOnly, noop.action)
        assertEquals("not_owned", noop.reason)
    }

    @Test
    fun watchdogIsControlledEnabledAndLegacyPidParserExcludesGuardV2() {
        assertTrue(WallpaperLogic.WATCHDOG_ENABLED)
        assertEquals("dwp_guard_v2", DexWallpaperGuardClient.PROCESS_SUFFIX)
        val psOut = """
            PID NAME
            1234 com.dexadvanced.app
            5678 com.dexadvanced.app:dwp_probe
            9012 com.dexadvanced.app:dwp_guard
            9013 com.other.app:dwp_guard
            9014 com.dexadvanced.app:dwp_guard_extra
            9015 com.dexadvanced.app:dwp_guard_v2
        """.trimIndent()
        assertEquals(
            listOf(9012),
            StayAwakeDemoPolicy.parseWatchdogPids(psOut, "com.dexadvanced.app", selfPid = 5678),
        )
    }

    @Test
    fun probeBindPolicyRetriesOnlyTransientFailuresAndFormatsDiagnostics() {
        assertTrue(ProbeBindPolicy.shouldRetry("BIND_TIMEOUT", attempt = 1))
        assertTrue(ProbeBindPolicy.shouldRetry("BIND_DEAD", attempt = 1))
        assertTrue(ProbeBindPolicy.shouldRetry("BIND_DISCONNECTED", attempt = 1))
        assertFalse(ProbeBindPolicy.shouldRetry("BIND_TIMEOUT", attempt = 2))
        assertFalse(ProbeBindPolicy.shouldRetry("BIND_NULL", attempt = 1))
        assertFalse(ProbeBindPolicy.shouldRetry("SHIZUKU_NOT_READY", attempt = 1))

        val formatted = ProbeBindPolicy.formatBindError(
            reason = "BIND_TIMEOUT",
            version = 4,
            attempt = 2,
            elapsedMs = 8001L,
            shizukuStatus = "READY",
            lastEvent = "binding",
        )
        assertEquals(
            "BIND_TIMEOUT(v=4,attempt=2,ms=8001,shizuku=READY,event=binding)",
            formatted,
        )
    }
}
