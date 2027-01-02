package com.dexadvanced.taskmanager

import kotlin.math.abs

/**
 * Pure battery power computation and 60-second live history ring buffer helpers.
 * Uses strict unit conversion (mV -> V, uA -> A, P = U * I) and preserves signed flow:
 * positive = charging, negative = discharging.
 */
object TaskPowerTelemetry {
    const val HISTORY_WINDOW_MS = 60_000L
    const val MAX_ASSUMED_CURRENT_MA = 15_000L
    const val IDLE_THRESHOLD_WATTS = 0.05
    private const val MAX_PLAUSIBLE_WATTS = 250.0

    fun normalizeVoltageMv(rawVoltage: Int?): Int? {
        if (rawVoltage == null || rawVoltage <= 0) return null
        return when {
            rawVoltage in 1_000..25_000 -> rawVoltage
            rawVoltage in 1_000_000..25_000_000 -> rawVoltage / 1_000
            else -> null
        }
    }

    fun isMicroampMagnitude(rawCurrent: Long?): Boolean =
        rawCurrent != null && abs(rawCurrent) > MAX_ASSUMED_CURRENT_MA

    fun normalizeCurrentUa(
        rawCurrent: Long?,
        observedMicroamps: Boolean,
        isPlugged: Boolean?,
        isChargingStatus: Boolean,
    ): Pair<Long?, Boolean> {
        if (rawCurrent == null) return null to false
        if (rawCurrent == 0L) return 0L to false
        if (observedMicroamps || isMicroampMagnitude(rawCurrent)) {
            return rawCurrent to false
        }
        // Small non-zero values on some Samsung kernels are reported in mA instead of uA.
        val plausibleMa = abs(rawCurrent) in 1L..MAX_ASSUMED_CURRENT_MA
        return if (plausibleMa && (isPlugged != null || isChargingStatus)) {
            (rawCurrent * 1_000L) to true
        } else {
            rawCurrent to false
        }
    }

    fun computeBatterySnapshot(
        percent: Int?,
        rawVoltage: Int?,
        rawCurrent: Long?,
        temperatureTenthsC: Int?,
        plugged: Boolean?,
        statusCharging: Boolean,
        statusDischarging: Boolean,
        statusFull: Boolean,
        observedMicroamps: Boolean,
        timestampMs: Long,
    ): DeviceBatterySnapshot {
        val voltageMv = normalizeVoltageMv(rawVoltage)
        val (currentUa, assumedMa) = normalizeCurrentUa(
            rawCurrent = rawCurrent,
            observedMicroamps = observedMicroamps,
            isPlugged = plugged,
            isChargingStatus = statusCharging,
        )
        val tempC = temperatureTenthsC?.let { it / 10.0 }?.takeIf { it in -40.0..120.0 }
        val safePercent = percent?.takeIf { it in 0..100 }

        val signedWatts = if (voltageMv != null && currentUa != null) {
            val w = (voltageMv.toDouble() / 1_000.0) * (currentUa.toDouble() / 1_000_000.0)
            w.takeIf { it.isFinite() && abs(it) <= MAX_PLAUSIBLE_WATTS }
        } else {
            null
        }

        val flowState = when {
            signedWatts != null && signedWatts > IDLE_THRESHOLD_WATTS -> PowerFlowState.CHARGING
            signedWatts != null && signedWatts < -IDLE_THRESHOLD_WATTS -> PowerFlowState.DISCHARGING
            plugged == true && (statusFull || (signedWatts != null && abs(signedWatts) <= IDLE_THRESHOLD_WATTS)) ->
                PowerFlowState.PLUGGED_IDLE
            statusCharging -> PowerFlowState.CHARGING
            statusDischarging -> PowerFlowState.DISCHARGING
            else -> PowerFlowState.UNKNOWN
        }

        return DeviceBatterySnapshot(
            percent = safePercent,
            voltageMv = voltageMv,
            currentUa = currentUa,
            signedPowerWatts = signedWatts,
            temperatureC = tempC,
            flowState = flowState,
            plugged = plugged,
            currentUnitAssumedMa = assumedMa,
            timestampMs = timestampMs,
        )
    }

    /**
     * Appends a real sample and trims entries older than [windowMs].
     * Never synthesizes fake intermediate points.
     */
    fun appendHistory(
        existing: List<TimeSeriesPoint>,
        point: TimeSeriesPoint,
        windowMs: Long = HISTORY_WINDOW_MS,
    ): List<TimeSeriesPoint> {
        val cutoff = point.timestampMs - windowMs
        return buildList(existing.size + 1) {
            for (item in existing) {
                if (item.timestampMs >= cutoff && item.timestampMs <= point.timestampMs) {
                    add(item)
                }
            }
            add(point)
        }
    }
}
