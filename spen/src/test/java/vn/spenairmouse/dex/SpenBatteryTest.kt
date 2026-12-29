package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpenBatteryTest {
    @Test fun bluetoothBatteryAcceptsOnlyConnectedSpenWithValidRange() {
        assertEquals(85, SpenBatteryParser.validateBluetoothBattery("S Pen", connected = true, rawBatteryLevel = 85))
        assertEquals(100, SpenBatteryParser.validateBluetoothBattery("Galaxy S-Pen Pro", connected = true, rawBatteryLevel = 100))
        assertEquals(0, SpenBatteryParser.validateBluetoothBattery("SPen", connected = true, rawBatteryLevel = 0))

        // Disconnected or invalid levels must be hidden
        assertNull(SpenBatteryParser.validateBluetoothBattery("S Pen", connected = false, rawBatteryLevel = 85))
        assertNull(SpenBatteryParser.validateBluetoothBattery("S Pen", connected = true, rawBatteryLevel = -1))
        assertNull(SpenBatteryParser.validateBluetoothBattery("S Pen", connected = true, rawBatteryLevel = -100))
        assertNull(SpenBatteryParser.validateBluetoothBattery("S Pen", connected = true, rawBatteryLevel = 101))
        assertNull(SpenBatteryParser.validateBluetoothBattery("S Pen", connected = true, rawBatteryLevel = 255))

        // Unrelated Bluetooth devices must never be read as S Pen
        assertNull(SpenBatteryParser.validateBluetoothBattery("Galaxy Buds2 Pro", connected = true, rawBatteryLevel = 90))
        assertNull(SpenBatteryParser.validateBluetoothBattery("Galaxy Watch7", connected = true, rawBatteryLevel = 72))
        assertNull(SpenBatteryParser.validateBluetoothBattery("MX Master 3S", connected = true, rawBatteryLevel = 60))
        assertNull(SpenBatteryParser.validateBluetoothBattery(null, connected = true, rawBatteryLevel = 50))
    }

    @Test fun companionDumpNeverReadsPhoneBatteryLevel() {
        val phoneOnlyDump = """
            Current Battery Service state:
              AC powered: false
              USB powered: true
              status: 2
              health: 2
              present: true
              level: 78
              scale: 100
        """.trimIndent()
        assertNull(SpenBatteryParser.parseCompanionBatteryDump(phoneOnlyDump))
    }

    @Test fun companionDumpExtractsConnectedSpenAndIgnoresOtherAccessories() {
        val dump = """
            Current Battery Service state:
              level: 64
              scale: 100
            DeviceBatteryInfo:
              SemCompanionDeviceBatteryInfo { deviceName=Galaxy Buds3 Pro, batteryLevel=92, connected=true }
              SemCompanionDeviceBatteryInfo { deviceName=S Pen, batteryLevel=80, connected=true }
        """.trimIndent()
        assertEquals(80, SpenBatteryParser.parseCompanionBatteryDump(dump))
    }

    @Test fun dumpParserRejectsDisconnectedSpenEvenWhenDisconnectedFollowsBatteryLine() {
        val disconnectedDump = """
            RemoteSpenService:
              deviceName=S Pen
              batteryLevel=90
              connected=false
        """.trimIndent()
        assertNull(SpenBatteryParser.parseAirCommandDump(disconnectedDump))
    }

    @Test fun airCommandDumpExtractsValidConnectedSpenBattery() {
        val connectedDump = """
            BleSpenManager:
              connectionState=CONNECTED
              mBatteryLevel=95
        """.trimIndent()
        assertEquals(95, SpenBatteryParser.parseAirCommandDump(connectedDump))
    }

    @Test fun batteryThrottlePreventsContinuousPolling() {
        val throttle = SpenBatteryThrottle(minIntervalMillis = 60_000L)
        assertTrue(throttle.shouldQuery(nowMillis = 1_000L))
        assertFalse(throttle.shouldQuery(nowMillis = 2_000L))
        assertFalse(throttle.shouldQuery(nowMillis = 60_999L))
        assertTrue(throttle.shouldQuery(nowMillis = 61_000L))
        assertTrue(throttle.shouldQuery(nowMillis = 61_500L, force = true))
        throttle.reset()
        assertTrue(throttle.shouldQuery(nowMillis = 61_600L))
    }
}
