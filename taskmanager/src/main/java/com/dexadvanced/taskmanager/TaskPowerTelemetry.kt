package com.dexadvanced.taskmanager

import com.chargingdisplay.data.BatteryCurrentMethod
import kotlin.math.abs

/**
 * Pure battery power computation aligned 1:1 with the accepted Bypass module algorithm
 * (`BatteryTelemetryParser.resolvePower`) using shared `charging-data` types without any
 * direct dependency on the Bypass split.
 *
 * Precedence:
 * 1) CHARGE_COUNTER fallback when charging and instant current is missing/zero.
 * 2) CURRENT_NOW (instant).
 * 3) CURRENT_AVERAGE.
 * 4) Source-resolved current from DeviceChargingSource.
 *
 * Unit safety:
 * - Accepts mV or uV voltage (1..25 V range).
 * - Confirms microamps whenever |raw| > 15,000 (sticky across samples).
 * - Treats small unconfirmed values as mA only when allowed (never for positive trickle at
 *   FULL or NOT_CHARGING, and never after microamps have been confirmed on the device).
 * - Preserves sign (+ charging, - discharging) for Task Manager's live chart.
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

    fun resolvePowerReading(
        percent: Int?,
        voltageMv: Int?,
        rawInstant: Long?,
        rawAverage: Long?,
        sourceCurrentUa: Long? = null,
        sourceCurrentMethod: BatteryCurrentMethod? = null,
        temperatureTenthsC: Int? = null,
        plugged: Boolean? = null,
        statusCharging: Boolean = false,
        statusDischarging: Boolean = false,
        statusFull: Boolean = false,
        statusNotCharging: Boolean = false,
        observedMicroamps: Boolean = false,
        assumeMilliamps: Boolean = true,
        timestampMs: Long = 0L,
    ): DeviceBatterySnapshot {
        val safeVoltageMv = normalizeVoltageMv(voltageMv)
        val tempC = temperatureTenthsC?.let { it / 10.0 }?.takeIf { it.isFinite() && it in -40.0..120.0 }
        val safePercent = percent?.takeIf { it in 0..100 }
        if (safeVoltageMv == null) {
            return DeviceBatterySnapshot(
                percent = safePercent,
                voltageMv = null,
                currentUa = null,
                signedPowerWatts = null,
                temperatureC = tempC,
                flowState = PowerFlowState.UNKNOWN,
                plugged = plugged,
                currentMethod = BatteryPowerMethod.NONE,
                timestampMs = timestampMs,
            )
        }

        val voltageVolts = safeVoltageMv / 1_000.0
        val microampConfirmed = observedMicroamps ||
            isMicroampMagnitude(rawInstant) ||
            isMicroampMagnitude(rawAverage)
        val allowPositiveMa = !statusFull && !statusNotCharging

        val currentUa: Long
        val assumedMa: Boolean
        val method: BatteryPowerMethod

        when {
            sourceCurrentMethod == BatteryCurrentMethod.CHARGE_COUNTER &&
                sourceCurrentUa != null &&
                (rawInstant == null || rawInstant == 0L) -> {
                currentUa = sourceCurrentUa
                assumedMa = false
                method = BatteryPowerMethod.CHARGE_COUNTER
            }
            rawInstant != null -> {
                val (scaled, wasMa) = normalizeCurrentToUaBypass(
                    raw = rawInstant,
                    microampConfirmed = microampConfirmed,
                    assumeMilliamps = assumeMilliamps,
                    allowPositiveMilliampAssumption = allowPositiveMa,
                )
                currentUa = scaled
                assumedMa = wasMa
                method = if (wasMa) BatteryPowerMethod.INSTANT_ASSUMED_MA else BatteryPowerMethod.INSTANT
            }
            rawAverage != null -> {
                val (scaled, wasMa) = normalizeCurrentToUaBypass(
                    raw = rawAverage,
                    microampConfirmed = microampConfirmed,
                    assumeMilliamps = assumeMilliamps,
                    allowPositiveMilliampAssumption = allowPositiveMa,
                )
                currentUa = scaled
                assumedMa = wasMa
                method = BatteryPowerMethod.AVERAGE
            }
            sourceCurrentUa != null -> {
                if (sourceCurrentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA ||
                    sourceCurrentMethod == BatteryCurrentMethod.CHARGE_COUNTER
                ) {
                    currentUa = sourceCurrentUa
                    assumedMa = sourceCurrentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA
                    method = if (assumedMa) BatteryPowerMethod.INSTANT_ASSUMED_MA else BatteryPowerMethod.CHARGE_COUNTER
                } else {
                    val (scaled, wasMa) = normalizeCurrentToUaBypass(
                        raw = sourceCurrentUa,
                        microampConfirmed = microampConfirmed,
                        assumeMilliamps = assumeMilliamps,
                        allowPositiveMilliampAssumption = allowPositiveMa,
                    )
                    currentUa = scaled
                    assumedMa = wasMa
                    method = when (sourceCurrentMethod) {
                        BatteryCurrentMethod.AVERAGE -> BatteryPowerMethod.AVERAGE
                        else -> if (wasMa) BatteryPowerMethod.INSTANT_ASSUMED_MA else BatteryPowerMethod.INSTANT
                    }
                }
            }
            else -> {
                return DeviceBatterySnapshot(
                    percent = safePercent,
                    voltageMv = safeVoltageMv,
                    currentUa = null,
                    signedPowerWatts = null,
                    temperatureC = tempC,
                    flowState = PowerFlowState.UNKNOWN,
                    plugged = plugged,
                    currentMethod = BatteryPowerMethod.NONE,
                    timestampMs = timestampMs,
                )
            }
        }

        val absWatts = voltageVolts * (abs(currentUa.toDouble()) / 1_000_000.0)
        if (!absWatts.isFinite() || absWatts < 0.0 || absWatts > MAX_PLAUSIBLE_WATTS) {
            return DeviceBatterySnapshot(
                percent = safePercent,
                voltageMv = safeVoltageMv,
                currentUa = null,
                signedPowerWatts = null,
                temperatureC = tempC,
                flowState = PowerFlowState.UNKNOWN,
                plugged = plugged,
                currentMethod = BatteryPowerMethod.NONE,
                timestampMs = timestampMs,
            )
        }

        val flowState: PowerFlowState
        val signedWatts: Double
        when {
            currentUa == 0L || absWatts < IDLE_THRESHOLD_WATTS -> {
                flowState = if (plugged == true) PowerFlowState.PLUGGED_IDLE else PowerFlowState.IDLE
                signedWatts = 0.0
            }
            currentUa > 0L -> {
                flowState = PowerFlowState.CHARGING
                signedWatts = absWatts
            }
            else -> {
                flowState = PowerFlowState.DISCHARGING
                signedWatts = -absWatts
            }
        }

        return DeviceBatterySnapshot(
            percent = safePercent,
            voltageMv = safeVoltageMv,
            currentUa = currentUa,
            signedPowerWatts = signedWatts,
            temperatureC = tempC,
            flowState = flowState,
            plugged = plugged,
            currentUnitAssumedMa = assumedMa,
            currentMethod = method,
            timestampMs = timestampMs,
        )
    }

    private fun normalizeCurrentToUaBypass(
        raw: Long,
        microampConfirmed: Boolean,
        assumeMilliamps: Boolean,
        allowPositiveMilliampAssumption: Boolean,
    ): Pair<Long, Boolean> {
        if (raw == 0L) return 0L to false
        if (abs(raw) > MAX_ASSUMED_CURRENT_MA) return raw to false
        if (microampConfirmed || !assumeMilliamps) return raw to false
        if (raw > 0L && !allowPositiveMilliampAssumption) return raw to false
        return (raw * 1_000L) to true
    }

    /** Backwards-compatible helper used by tests and callers passing a single raw current. */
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
        allowMilliampFallback: Boolean = true,
        statusNotCharging: Boolean = false,
    ): DeviceBatterySnapshot = resolvePowerReading(
        percent = percent,
        voltageMv = rawVoltage,
        rawInstant = rawCurrent,
        rawAverage = null,
        temperatureTenthsC = temperatureTenthsC,
        plugged = plugged,
        statusCharging = statusCharging,
        statusDischarging = statusDischarging,
        statusFull = statusFull,
        statusNotCharging = statusNotCharging,
        observedMicroamps = observedMicroamps,
        assumeMilliamps = allowMilliampFallback,
        timestampMs = timestampMs,
    )

    const val MAX_HISTORY_WINDOW_MS = 900_000L
    const val MAX_HISTORY_SAMPLES = 900

    /**
     * Appends a real sample, keeping up to [windowMs] and strictly capping count at [maxSamples]
     * so 15-minute ring buffers never grow unbounded or write to disk.
     */
    fun appendHistory(
        existing: List<TimeSeriesPoint>,
        point: TimeSeriesPoint,
        windowMs: Long = MAX_HISTORY_WINDOW_MS,
        maxSamples: Int = MAX_HISTORY_SAMPLES,
    ): List<TimeSeriesPoint> {
        val cutoff = point.timestampMs - windowMs
        val filtered = ArrayList<TimeSeriesPoint>(minOf(existing.size + 1, maxSamples))
        for (item in existing) {
            if (item.timestampMs >= cutoff && item.timestampMs <= point.timestampMs) {
                filtered.add(item)
            }
        }
        filtered.add(point)
        return if (filtered.size > maxSamples) filtered.subList(filtered.size - maxSamples, filtered.size).toList() else filtered
    }

    /** Same as [appendHistory] for dual-series charts (Disk R/W, Network Down/Up). */
    fun appendDualHistory(
        existing: List<DualSeriesPoint>,
        point: DualSeriesPoint,
        windowMs: Long = MAX_HISTORY_WINDOW_MS,
        maxSamples: Int = MAX_HISTORY_SAMPLES,
    ): List<DualSeriesPoint> {
        val cutoff = point.timestampMs - windowMs
        val filtered = ArrayList<DualSeriesPoint>(minOf(existing.size + 1, maxSamples))
        for (item in existing) {
            if (item.timestampMs >= cutoff && item.timestampMs <= point.timestampMs) {
                filtered.add(item)
            }
        }
        filtered.add(point)
        return if (filtered.size > maxSamples) filtered.subList(filtered.size - maxSamples, filtered.size).toList() else filtered
    }

    /** Filters history to [windowMs] and decimates down to at most [maxPoints] while preserving null gaps. */
    fun sliceAndDecimate(points: List<TimeSeriesPoint>, windowMs: Long, maxPoints: Int = 120): List<TimeSeriesPoint> {
        if (points.isEmpty()) return emptyList()
        val endMs = points.maxOf { it.timestampMs }
        val cutoff = endMs - windowMs
        val windowPts = points.filter { it.timestampMs >= cutoff }
        if (windowPts.size <= maxPoints) return windowPts
        val bucketCount = maxPoints.coerceAtLeast(1)
        val out = ArrayList<TimeSeriesPoint>(bucketCount)
        for (i in 0 until bucketCount) {
            val start = (i * windowPts.size) / bucketCount
            val end = (((i + 1) * windowPts.size) / bucketCount).coerceAtLeast(start + 1).coerceAtMost(windowPts.size)
            val slice = windowPts.subList(start, end)
            val gap = slice.firstOrNull { it.value == null }
            out.add(gap ?: slice.last())
        }
        return out
    }

    fun sliceAndDecimateDual(points: List<DualSeriesPoint>, windowMs: Long, maxPoints: Int = 120): List<DualSeriesPoint> {
        if (points.isEmpty()) return emptyList()
        val endMs = points.maxOf { it.timestampMs }
        val cutoff = endMs - windowMs
        val windowPts = points.filter { it.timestampMs >= cutoff }
        if (windowPts.size <= maxPoints) return windowPts
        val bucketCount = maxPoints.coerceAtLeast(1)
        val out = ArrayList<DualSeriesPoint>(bucketCount)
        for (i in 0 until bucketCount) {
            val start = (i * windowPts.size) / bucketCount
            val end = (((i + 1) * windowPts.size) / bucketCount).coerceAtLeast(start + 1).coerceAtMost(windowPts.size)
            val slice = windowPts.subList(start, end)
            val gap = slice.firstOrNull { it.primary == null && it.secondary == null }
            out.add(gap ?: slice.last())
        }
        return out
    }
}
