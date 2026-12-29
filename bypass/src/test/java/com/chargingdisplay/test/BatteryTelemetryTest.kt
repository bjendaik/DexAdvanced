package com.chargingdisplay.test

import com.chargingdisplay.data.BatteryCurrentMethod
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryTelemetryTest {
    @Test fun chargingPowerMicroampsCalculatesExactWatts() {
        val reading = BatteryTelemetryParser.resolvePower(
            voltageMv = 4200,
            rawInstant = 4_428_571L,
            rawAverage = 4_400_000L,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.CHARGING, reading.flow)
        assertEquals("18.6 W", reading.valueText)
        assertFalse(reading.unitAssumedMilliamps)
    }

    @Test fun chargingPowerSamsungMilliampsCalculatesExactWatts() {
        val reading = BatteryTelemetryParser.resolvePower(
            voltageMv = 4200,
            rawInstant = 4429L,
            rawAverage = 4400L,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.CHARGING, reading.flow)
        assertEquals("18.6 W", reading.valueText)
        assertTrue(reading.unitAssumedMilliamps)
    }

    @Test fun dischargingPowerMicroampsAndSamsungMilliamps() {
        val microamp = BatteryTelemetryParser.resolvePower(
            voltageMv = 4000,
            rawInstant = -1_050_000L,
            rawAverage = null,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.DISCHARGING, microamp.flow)
        assertEquals("4.2 W", microamp.valueText)

        val samsungMilliamp = BatteryTelemetryParser.resolvePower(
            voltageMv = 4000,
            rawInstant = -1050L,
            rawAverage = -1000L,
            observedMicroamps = false,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.DISCHARGING, samsungMilliamp.flow)
        assertEquals("4.2 W", samsungMilliamp.valueText)
        assertTrue(samsungMilliamp.unitAssumedMilliamps)
    }

    @Test fun pluggedInWhileBatteryActuallyDischargingShowsDischarging() {
        // Negative battery current overrides plugged state and reports discharging power.
        val reading = BatteryTelemetryParser.resolvePower(
            voltageMv = 4120,
            rawInstant = -850_000L,
            rawAverage = -800_000L,
            observedMicroamps = true,
            assumeMilliamps = true,
            allowPositiveMilliampAssumption = true,
        )
        assertEquals(PowerFlowState.DISCHARGING, reading.flow)
        assertEquals("3.5 W", reading.valueText)
    }

    @Test fun zeroCurrentAndNearZeroPowerShowIdleNeutral() {
        val zero = BatteryTelemetryParser.resolvePower(
            voltageMv = 4120,
            rawInstant = 0L,
            rawAverage = 1_500_000L,
            observedMicroamps = true,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.IDLE, zero.flow)
        assertEquals("0.0 W", zero.valueText)

        // Confirmed microamp device trickling at 5 mA (0.02 W) must not be multiplied to 5 A.
        val trickleConfirmedUa = BatteryTelemetryParser.resolvePower(
            voltageMv = 4120,
            rawInstant = 5_000L,
            rawAverage = 5_000L,
            observedMicroamps = true,
            assumeMilliamps = true,
        )
        assertEquals(PowerFlowState.IDLE, trickleConfirmedUa.flow)
        assertEquals("0.0 W", trickleConfirmedUa.valueText)
        assertFalse(trickleConfirmedUa.unitAssumedMilliamps)

        // Unconfirmed device at FULL/NOT_CHARGING with small positive trickle must not jump to amps.
        val trickleFull = BatteryTelemetryParser.resolvePower(
            voltageMv = 4200,
            rawInstant = 4_000L,
            rawAverage = null,
            observedMicroamps = false,
            assumeMilliamps = true,
            allowPositiveMilliampAssumption = false,
        )
        assertEquals(PowerFlowState.IDLE, trickleFull.flow)
        assertEquals("0.0 W", trickleFull.valueText)
    }

    @Test fun invalidOrMissingPowerInputsDisplayDash() {
        val noVoltage = BatteryTelemetryParser.resolvePower(
            voltageMv = null,
            rawInstant = 2_000_000L,
            rawAverage = null,
        )
        assertEquals(PowerFlowState.UNAVAILABLE, noVoltage.flow)
        assertEquals("—", noVoltage.valueText)

        val noCurrent = BatteryTelemetryParser.resolvePower(
            voltageMv = 4120,
            rawInstant = null,
            rawAverage = null,
            sourceCurrentUa = null,
        )
        assertEquals(PowerFlowState.UNAVAILABLE, noCurrent.flow)
        assertEquals("—", noCurrent.valueText)

        val zeroVoltage = BatteryTelemetryParser.resolvePower(
            voltageMv = 0,
            rawInstant = 1_000_000L,
            rawAverage = null,
        )
        assertEquals(PowerFlowState.UNAVAILABLE, zeroVoltage.flow)
        assertEquals("—", zeroVoltage.valueText)
    }

    @Test fun chargeCounterFallbackUsedWhenInstantIsZero() {
        val reading = BatteryTelemetryParser.resolvePower(
            voltageMv = 4100,
            rawInstant = 0L,
            rawAverage = null,
            sourceCurrentUa = 3_000_000L,
            sourceCurrentMethod = BatteryCurrentMethod.CHARGE_COUNTER,
        )
        assertEquals(PowerFlowState.CHARGING, reading.flow)
        assertEquals("12.3 W", reading.valueText)
    }

    @Test fun voltageConversionAndFormatting() {
        assertEquals(4.12, BatteryTelemetryParser.parseVoltageVolts(4120)!!, 0.0001)
        assertEquals(4.12, BatteryTelemetryParser.parseVoltageVolts(4_120_000)!!, 0.0001)
        assertNull(BatteryTelemetryParser.parseVoltageVolts(0))
        assertNull(BatteryTelemetryParser.parseVoltageVolts(-1))
        assertNull(BatteryTelemetryParser.parseVoltageVolts(500))

        val snapshot = BatteryTelemetrySnapshot(
            batteryPercent = 68,
            temperatureC = 32.5,
            voltageVolts = 4.12,
            cycleCount = 284,
            sohPercent = 96,
        )
        assertEquals("68%", snapshot.percentText)
        assertEquals("32.5 °C", snapshot.temperatureText)
        assertEquals("4.12 V", snapshot.voltageText)
        assertEquals("284", snapshot.cycleCountText)
        assertEquals("SOH 96%", snapshot.sohValueText)

        val empty = BatteryTelemetrySnapshot()
        assertEquals("—", empty.percentText)
        assertEquals("—", empty.temperatureText)
        assertEquals("—", empty.voltageText)
        assertEquals("—", empty.cycleCountText)
        assertEquals("—", empty.sohValueText)
    }

    @Test fun parsesSamsungDumpsysBsohAndSavedUsage() {
        val dump = """
            Current Battery Service state:
              status: 2
              health: 2
              level: 68
              voltage: 4120
              temperature: 325
              mSavedBatteryAsoc: [99]
              mSavedBatteryUsage: [28450]
              mSavedBatteryBsoh: 96.00
              FEATURE_SAVE_BATTERY_CYCLE: true
        """.trimIndent()

        val parsed = BatteryTelemetryParser.parseSamsungBatteryDump(dump)
        assertEquals(284, parsed.cycleCount)
        assertEquals(CycleSource.SAMSUNG_SAVED_USAGE, parsed.cycleSource)
        assertEquals(96, parsed.sohPercent)
        assertEquals(SohSource.SAMSUNG_BSOH, parsed.sohSource)
    }

    @Test fun fallsBackToAsocWhenBsohMissingOrNegativeAndNeverUsesHealthEnumOrSoc() {
        val dumpWithAsocOnly = """
            Current Battery Service state:
              health: 2
              level: 68
              mSavedBatteryBsoh: -1
              mSavedBatteryAsoc: 95
              battery_cycle: 312
        """.trimIndent()

        val parsed = BatteryTelemetryParser.parseSamsungBatteryDump(dumpWithAsocOnly)
        assertEquals(312, parsed.cycleCount)
        assertEquals(CycleSource.SAMSUNG_BATTERY_CYCLE, parsed.cycleSource)
        assertEquals(95, parsed.sohPercent)
        assertEquals(SohSource.SAMSUNG_ASOC, parsed.sohSource)

        val dumpWithoutSohOrCycle = """
            Current Battery Service state:
              health: 2
              level: 68
              status: 2
              mSavedBatteryBsoh: -1
              mSavedBatteryAsoc: -1
              cycle_count: 0
        """.trimIndent()

        val empty = BatteryTelemetryParser.parseSamsungBatteryDump(dumpWithoutSohOrCycle)
        assertNull(empty.cycleCount)
        assertNull(empty.cycleSource)
        assertNull(empty.sohPercent)
        assertNull(empty.sohSource)
    }

    @Test fun mergesAndroidApisAndSamsungDumpWithSafePrecedence() {
        val dump = SamsungBatteryDump(
            cycleCount = 284,
            cycleSource = CycleSource.SAMSUNG_SAVED_USAGE,
            sohPercent = 96,
            sohSource = SohSource.SAMSUNG_BSOH,
        )

        // Positive Android EXTRA_CYCLE_COUNT wins; unpopulated 0 falls back to Samsung dump.
        assertEquals(301 to CycleSource.ANDROID_EXTRA, BatteryTelemetryParser.mergeCycleCount(301, dump))
        assertEquals(284 to CycleSource.SAMSUNG_SAVED_USAGE, BatteryTelemetryParser.mergeCycleCount(0, dump))
        assertEquals(284 to CycleSource.SAMSUNG_SAVED_USAGE, BatteryTelemetryParser.mergeCycleCount(null, dump))
        assertEquals(null to null, BatteryTelemetryParser.mergeCycleCount(0, null))

        // Valid Android STATE_OF_HEALTH wins; unavailable falls back to Samsung BSOH/ASOC.
        assertEquals(97 to SohSource.ANDROID_PROPERTY, BatteryTelemetryParser.mergeSohPercent(97, dump))
        assertEquals(96 to SohSource.SAMSUNG_BSOH, BatteryTelemetryParser.mergeSohPercent(null, dump))
        assertEquals(96 to SohSource.SAMSUNG_BSOH, BatteryTelemetryParser.mergeSohPercent(0, dump))
        assertEquals(null to null, BatteryTelemetryParser.mergeSohPercent(-1, null))
    }
}
