package com.dexadvanced.taskmanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskPowerTelemetryTest {

    @Test
    fun computesSignedChargingDischargingAndBypassIdle() {
        val charging = TaskPowerTelemetry.computeBatterySnapshot(
            percent = 50,
            rawVoltage = 4_200,
            rawCurrent = 2_000_000L, // +2 A in uA
            temperatureTenthsC = 345,
            plugged = true,
            statusCharging = true,
            statusDischarging = false,
            statusFull = false,
            observedMicroamps = true,
            timestampMs = 1_000L,
        )
        assertEquals(PowerFlowState.CHARGING, charging.flowState)
        assertEquals(8.4, charging.signedPowerWatts!!, 0.01)
        assertEquals(34.5, charging.temperatureC!!, 0.01)
        assertFalse(charging.isPluggedZeroFlowNoteNeeded)

        val discharging = TaskPowerTelemetry.computeBatterySnapshot(
            percent = 70,
            rawVoltage = 4_000,
            rawCurrent = -500_000L, // -0.5 A in uA
            temperatureTenthsC = 310,
            plugged = false,
            statusCharging = false,
            statusDischarging = true,
            statusFull = false,
            observedMicroamps = true,
            timestampMs = 2_000L,
        )
        assertEquals(PowerFlowState.DISCHARGING, discharging.flowState)
        assertEquals(-2.0, discharging.signedPowerWatts!!, 0.01)
        assertFalse(discharging.isPluggedZeroFlowNoteNeeded)

        // Plugged in with 0 W net battery flow (full or bypass charging) triggers explicit note.
        val bypass = TaskPowerTelemetry.computeBatterySnapshot(
            percent = 80,
            rawVoltage = 4_100,
            rawCurrent = 0L,
            temperatureTenthsC = 320,
            plugged = true,
            statusCharging = false,
            statusDischarging = false,
            statusFull = false,
            observedMicroamps = true,
            timestampMs = 3_000L,
        )
        assertEquals(PowerFlowState.PLUGGED_IDLE, bypass.flowState)
        assertEquals(0.0, bypass.signedPowerWatts!!, 0.001)
        assertTrue(bypass.isPluggedZeroFlowNoteNeeded)
    }

    @Test
    fun assumesMilliampsForSmallSamsungValuesWhenMicroampsNotObserved() {
        val snap = TaskPowerTelemetry.computeBatterySnapshot(
            percent = 60,
            rawVoltage = 4_000,
            rawCurrent = 1_500L, // 1500 mA
            temperatureTenthsC = 300,
            plugged = true,
            statusCharging = true,
            statusDischarging = false,
            statusFull = false,
            observedMicroamps = false,
            timestampMs = 100L,
            allowMilliampFallback = true,
        )
        assertTrue(snap.currentUnitAssumedMa)
        assertEquals(6.0, snap.signedPowerWatts!!, 0.01)
    }

    @Test
    fun historyTrimsBeyond60SecondsAndPreservesNullGaps() {
        var history = emptyList<TimeSeriesPoint>()
        history = TaskPowerTelemetry.appendHistory(history, TimeSeriesPoint(1_000L, 10.0), windowMs = TaskPowerTelemetry.HISTORY_WINDOW_MS)
        history = TaskPowerTelemetry.appendHistory(history, TimeSeriesPoint(30_000L, null), windowMs = TaskPowerTelemetry.HISTORY_WINDOW_MS)
        history = TaskPowerTelemetry.appendHistory(history, TimeSeriesPoint(65_000L, 25.0), windowMs = TaskPowerTelemetry.HISTORY_WINDOW_MS)
        assertEquals(2, history.size)
        assertNull(history[0].value)
        assertEquals(25.0, history[1].value!!, 0.01)
    }

    @Test
    fun formatsMissingValuesAsDashNeverZero() {
        assertEquals(TaskFormat.DASH, TaskFormat.percent(null))
        assertEquals(TaskFormat.DASH, TaskFormat.bytes(null))
        assertEquals(TaskFormat.DASH, TaskFormat.watts(null))
        assertEquals(TaskFormat.DASH, TaskFormat.milliwatts(null))
        assertEquals(TaskFormat.DASH, TaskFormat.milliAmpHours(null))
        assertEquals(TaskFormat.DASH, TaskFormat.voltageVolts(null))
        assertEquals(TaskFormat.DASH, TaskFormat.currentMilliamps(null))
        assertEquals(TaskFormat.DASH, TaskFormat.temperatureC(null))
        assertEquals("1.50 GB", TaskFormat.bytes((1.5 * 1024 * 1024 * 1024).toLong()))
        assertEquals("512 MB", TaskFormat.bytes(512L * 1024 * 1024))
        assertEquals("1.25 W", TaskFormat.milliwatts(1250.0))
        assertEquals("420 mW", TaskFormat.milliwatts(420.0))
        assertEquals("1h 05m", TaskFormat.duration(3_900_000L))
    }
}
