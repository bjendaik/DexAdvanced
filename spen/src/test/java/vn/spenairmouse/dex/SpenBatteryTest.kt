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

    @Test fun serviceDiscoveryFindsBatteryAndSpenServicesWhileExcludingStats() {
        val list = """
            Currently running services:
              DeviceBatteryInfoService
              activity
              battery
              batteryproperties
              batterystats
              bluetooth_manager
              spengestureservice
              window
        """.trimIndent()
        val found = SpenBatteryParser.filterCandidateSystemServices(list)
        assertEquals(listOf("DeviceBatteryInfoService", "battery", "spengestureservice"), found)
    }

    @Test fun inputDeviceBatteryValidatesStylusPresenceAndRange() {
        assertEquals(84, SpenBatteryParser.validateInputDeviceBattery("sec_e-pen", true, true, 0.84f))
        assertEquals(100, SpenBatteryParser.validateInputDeviceBattery("S Pen", true, true, 1.0f))
        assertNull(SpenBatteryParser.validateInputDeviceBattery("sec_e-pen", true, false, 0.84f))
        assertNull(SpenBatteryParser.validateInputDeviceBattery("Wacom Intuos", true, true, 0.50f))
        assertNull(SpenBatteryParser.validateInputDeviceBattery("sec_e-pen", true, true, Float.NaN))
        assertNull(SpenBatteryParser.validateInputDeviceBattery("sec_e-pen", true, true, -0.1f))
    }

    @Test fun bluetoothManagerDumpReadsConnectedSpenAndIgnoresOthers() {
        val dump = """
            BluetoothDevice { deviceName=Galaxy Buds3 Pro, mBatteryLevel=90, connected=true }
            BluetoothDevice { deviceName=S Pen, mBatteryLevel=73, connected=true }
        """.trimIndent()
        assertEquals(73, SpenBatteryParser.parseBluetoothManagerDump(dump))

        val disconnected = """
            BluetoothDevice { deviceName=S Pen, mBatteryLevel=73, state=DISCONNECTED }
        """.trimIndent()
        assertNull(SpenBatteryParser.parseBluetoothManagerDump(disconnected))
    }

    @Test fun sanitizerRedactsMacAddressesAndHexIdentifiers() {
        val raw = "S Pen addr=AA:BB:CC:DD:EE:FF id=0123456789ABCDEF level=85"
        val clean = SpenBatterySanitizer.redact(raw)
        assertFalse(clean.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(clean.contains("0123456789ABCDEF"))
        assertTrue(clean.contains("[MAC]"))
        assertTrue(clean.contains("[HEX]"))
    }

    @Test fun probeReportRoundTripsAndMergesLocalWithShizukuDiagnostics() {
        val local = SpenBatteryProbeReport(
            percent = null,
            source = null,
            spenFound = false,
            supportedSources = listOf("bluetooth", "input_device"),
            reason = "spen_not_found",
            probeDetails = listOf("bt=no_spen(bonded=2,gatt=0)"),
        )
        val remote = SpenBatteryProbeReport(
            percent = 88,
            source = "companion_dump:DeviceBatteryInfoService",
            spenFound = true,
            supportedSources = listOf("companion_dump:DeviceBatteryInfoService"),
            reason = "ok",
            discoveredServices = listOf("DeviceBatteryInfoService", "spengestureservice"),
            probeDetails = listOf("svc:DeviceBatteryInfoService=ok(88%)"),
        )
        val roundTripped = SpenBatteryProbeReport.deserialize(remote.serialize())
        assertEquals(remote, roundTripped)

        val merged = SpenBatteryProbeReport.merge(local, roundTripped)
        assertEquals(88, merged.percent)
        assertEquals("companion_dump:DeviceBatteryInfoService", merged.source)
        assertTrue(merged.spenFound)
        assertEquals("ok", merged.reason)
        assertTrue(merged.diagnosticLines().any { it.contains("88%") && it.contains("spenFound=true") })
    }
}
