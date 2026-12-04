package com.chargingdisplay.test

import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Assert.assertThrows

class BypassPolicyTest {
    @Test fun displayRemovalEndsOnlyDisplayBoundChargingSessions() {
        assertTrue(BypassMonitorService.wiredSessionEnded(wiredSession = true, connected = false))
        assertFalse(BypassMonitorService.wiredSessionEnded(wiredSession = false, connected = false))
        assertFalse(BypassMonitorService.wiredSessionEnded(wiredSession = true, connected = null))
        assertFalse(BypassMonitorService.wiredSessionEnded(wiredSession = true, connected = true))
    }

    @Test fun batteryProtectionAcceptsAnyWholePercentFrom20To100() {
        for (limit in 20..100) {
            val shell = TestShell()
            var changes = emptyList<ProtectionChange>()
            val lease = BatteryProtectionLease({ changes }, { changes = it })

            assertEquals(limit, lease.enable(shell, limit).appliedLimit)
            assertEquals("1", shell.readProtectionSetting(ProtectionSetting.MODE.id))
            assertEquals(limit.toString(), shell.readProtectionSetting(ProtectionSetting.LIMIT.id))
            assertEquals(minOf(50, limit - 2).toString(), shell.readProtectionSetting(ProtectionSetting.RECHARGE.id))
        }
    }

    @Test fun batteryProtectionRejectsLimitsOutside20To100() {
        val shell = TestShell()
        val lease = BatteryProtectionLease({ emptyList() }, { error("Must not change settings") })
        assertThrows(IllegalArgumentException::class.java) { lease.enable(shell, 19) }
        assertThrows(IllegalArgumentException::class.java) { lease.enable(shell, 101) }
    }

    @Test fun batteryProtectionRestoresTheSettingsOwnedByTheSession() {
        val shell = TestShell()
        var changes = emptyList<ProtectionChange>()
        val lease = BatteryProtectionLease({ changes }, { changes = it })

        lease.enable(shell, 20)
        assertEquals("1", shell.readProtectionSetting(ProtectionSetting.MODE.id))
        assertEquals("20", shell.readProtectionSetting(ProtectionSetting.LIMIT.id))
        assertEquals("18", shell.readProtectionSetting(ProtectionSetting.RECHARGE.id))
        assertEquals(3, changes.size)

        lease.restore(shell)
        assertEquals("2", shell.readProtectionSetting(ProtectionSetting.MODE.id))
        assertEquals("80", shell.readProtectionSetting(ProtectionSetting.LIMIT.id))
        assertEquals("50", shell.readProtectionSetting(ProtectionSetting.RECHARGE.id))
        assertTrue(changes.isEmpty())
    }

    @Test fun restorationPreservesAThresholdChangedOutsideTheSession() {
        val shell = TestShell()
        var changes = emptyList<ProtectionChange>()
        val lease = BatteryProtectionLease({ changes }, { changes = it })

        lease.enable(shell, 40)
        assertTrue(shell.setProtectionSettingIfUnchanged(ProtectionSetting.LIMIT.id, 40, 75))
        lease.restore(shell)

        assertEquals("75", shell.readProtectionSetting(ProtectionSetting.LIMIT.id))
        assertTrue(changes.isEmpty())
    }

    @Test fun anUnreadableSettingRetainsItsRecoveryRecord() {
        val shell = TestShell()
        var changes = emptyList<ProtectionChange>()
        val lease = BatteryProtectionLease({ changes }, { changes = it })
        lease.enable(shell, 40)
        shell.unreadable = ProtectionSetting.LIMIT.id
        assertThrows(IllegalStateException::class.java) { lease.restore(shell) }
        assertEquals(listOf(ProtectionSetting.LIMIT), changes.map { it.setting })
        shell.unreadable = null
        lease.restore(shell)
        assertEquals("80", shell.readProtectionSetting(ProtectionSetting.LIMIT.id))
        assertTrue(changes.isEmpty())
    }

    private class TestShell : IBypassShell {
        var unreadable: Int? = null
        override fun asBinder(): IBinder? = null
        override fun restoreLegacyPassThrough(): Boolean = error("Battery protection must not write pass_through")
        private val protection = mutableMapOf(
            ProtectionSetting.MODE.id to 2,
            ProtectionSetting.LIMIT.id to 80,
            ProtectionSetting.RECHARGE.id to 50,
        )
        override fun readProtectionSetting(settingId: Int): String =
            if (settingId == unreadable) "null" else protection.getValue(settingId).toString()
        override fun setProtectionSettingIfUnchanged(settingId: Int, expected: Int, desired: Int): Boolean {
            if (protection[settingId] != expected) return false
            protection[settingId] = desired
            return true
        }
        override fun destroy() = Unit
    }
}
