package com.chargingdisplay.test

import com.chargingdisplay.data.BatteryCurrentMethod
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PowerFlowState {
    CHARGING,
    DISCHARGING,
    IDLE,
    UNAVAILABLE,
}

enum class CycleSource {
    ANDROID_EXTRA,
    SAMSUNG_BATTERY_CYCLE,
    SAMSUNG_SAVED_USAGE,
}

enum class SohSource {
    ANDROID_PROPERTY,
    SAMSUNG_BSOH,
    DUMPSYS_SOH,
    SAMSUNG_ASOC,
}

data class BatteryPowerReading(
    val flow: PowerFlowState,
    val watts: Double?,
    val currentUa: Long?,
    val unitAssumedMilliamps: Boolean = false,
) {
    val valueText: String
        get() = when (flow) {
            PowerFlowState.CHARGING,
            PowerFlowState.DISCHARGING -> watts?.let { String.format(Locale.US, "%.1f W", it) } ?: BatteryTelemetrySnapshot.DASH
            PowerFlowState.IDLE -> "0.0 W"
            PowerFlowState.UNAVAILABLE -> BatteryTelemetrySnapshot.DASH
        }
}

data class SamsungBatteryDump(
    val cycleCount: Int? = null,
    val cycleSource: CycleSource? = null,
    val sohPercent: Int? = null,
    val sohSource: SohSource? = null,
)

data class BatteryTelemetrySnapshot(
    val power: BatteryPowerReading = BatteryPowerReading(PowerFlowState.UNAVAILABLE, null, null),
    val batteryPercent: Int? = null,
    val temperatureC: Double? = null,
    val voltageVolts: Double? = null,
    val cycleCount: Int? = null,
    val cycleSource: CycleSource? = null,
    val sohPercent: Int? = null,
    val sohSource: SohSource? = null,
) {
    val percentText: String
        get() = batteryPercent?.takeIf { it in 0..100 }?.let { "$it%" } ?: DASH

    val temperatureText: String
        get() = temperatureC?.takeIf { it.isFinite() && it in MIN_TEMP_C..MAX_TEMP_C }
            ?.let { String.format(Locale.US, "%.1f °C", it) } ?: DASH

    val voltageText: String
        get() = voltageVolts?.takeIf { it.isFinite() && it in MIN_VOLTAGE_V..MAX_VOLTAGE_V }
            ?.let { String.format(Locale.US, "%.2f V", it) } ?: DASH

    val cycleCountText: String
        get() = cycleCount?.takeIf { it in 0..MAX_CYCLE_COUNT }?.toString() ?: DASH

    val sohValueText: String
        get() = sohPercent?.takeIf { it in 1..100 }?.let { "SOH $it%" } ?: DASH

    companion object {
        const val DASH = "—"
        internal const val MIN_TEMP_C = -40.0
        internal const val MAX_TEMP_C = 120.0
        internal const val MIN_VOLTAGE_V = 1.0
        internal const val MAX_VOLTAGE_V = 25.0
        internal const val MAX_CYCLE_COUNT = 50_000
    }
}

internal object BatteryTelemetryParser {
    // Upper bound for interpreting small raw current integers as mA on Samsung kernels.
    const val MAX_ASSUMED_CURRENT_MA = 15_000L
    const val IDLE_POWER_THRESHOLD_WATTS = 0.05
    private const val MAX_PLAUSIBLE_WATTS = 250.0
    private const val MAX_SAVED_BATTERY_USAGE = 1_000_000L

    private val bsohRegex = Regex(
        """^\s*mSavedBatteryBsoh\s*[:=]\s*\[?\s*([+-]?\d+(?:\.\d+)?)\s*%?\s*]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val dumpsysSohRegex = Regex(
        """^\s*(?:state[\s_]+of[\s_]+health|battery[\s_]+soh|soh)\s*[:=]\s*\[?\s*([+-]?\d+(?:\.\d+)?)\s*%?\s*]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val asocRegex = Regex(
        """^\s*mSavedBatteryAsoc\s*[:=]\s*\[?\s*([+-]?\d+(?:\.\d+)?)\s*%?\s*]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val explicitCycleRegex = Regex(
        """^\s*(?:battery[\s_]+cycle|cycle[\s_]+count|mBatteryCycle)\s*[:=]\s*\[?\s*([+-]?\d+)\s*]?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val savedUsageRegex = Regex(
        """^\s*mSavedBatteryUsage\s*[:=]\s*\[?\s*([+-]?\d+)\s*]?\s*$""",
        RegexOption.IGNORE_CASE,
    )

    fun parseVoltageVolts(rawVoltage: Int?): Double? {
        if (rawVoltage == null || rawVoltage <= 0) return null
        val volts = when {
            rawVoltage in 1_000..25_000 -> rawVoltage / 1_000.0
            rawVoltage in 1_000_000..25_000_000 -> rawVoltage / 1_000_000.0
            else -> return null
        }
        return volts.takeIf { it.isFinite() && it in BatteryTelemetrySnapshot.MIN_VOLTAGE_V..BatteryTelemetrySnapshot.MAX_VOLTAGE_V }
    }

    fun isMicroampMagnitude(rawCurrent: Long?): Boolean =
        rawCurrent != null && abs(rawCurrent) > MAX_ASSUMED_CURRENT_MA

    /**
     * Resolves real battery power P = U * |I| and flow direction from battery current sign:
     * positive = charging, negative = discharging, zero (or < 0.05 W floor) = idle.
     */
    fun resolvePower(
        voltageMv: Int?,
        rawInstant: Long?,
        rawAverage: Long?,
        sourceCurrentUa: Long? = null,
        sourceCurrentMethod: BatteryCurrentMethod? = null,
        observedMicroamps: Boolean = false,
        assumeMilliamps: Boolean = true,
        allowPositiveMilliampAssumption: Boolean = true,
    ): BatteryPowerReading {
        val voltageVolts = parseVoltageVolts(voltageMv)
            ?: return BatteryPowerReading(PowerFlowState.UNAVAILABLE, null, null)

        val microampConfirmed = observedMicroamps ||
            isMicroampMagnitude(rawInstant) ||
            isMicroampMagnitude(rawAverage)

        val currentUa: Long
        val assumedMa: Boolean

        when {
            sourceCurrentMethod == BatteryCurrentMethod.CHARGE_COUNTER &&
                sourceCurrentUa != null &&
                (rawInstant == null || rawInstant == 0L) -> {
                currentUa = sourceCurrentUa
                assumedMa = false
            }
            rawInstant != null -> {
                val (scaled, wasAssumedMa) = normalizeCurrentToUa(
                    raw = rawInstant,
                    microampConfirmed = microampConfirmed,
                    assumeMilliamps = assumeMilliamps,
                    allowPositiveMilliampAssumption = allowPositiveMilliampAssumption,
                )
                currentUa = scaled
                assumedMa = wasAssumedMa
            }
            rawAverage != null -> {
                val (scaled, wasAssumedMa) = normalizeCurrentToUa(
                    raw = rawAverage,
                    microampConfirmed = microampConfirmed,
                    assumeMilliamps = assumeMilliamps,
                    allowPositiveMilliampAssumption = allowPositiveMilliampAssumption,
                )
                currentUa = scaled
                assumedMa = wasAssumedMa
            }
            sourceCurrentUa != null -> {
                if (sourceCurrentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA ||
                    sourceCurrentMethod == BatteryCurrentMethod.CHARGE_COUNTER
                ) {
                    currentUa = sourceCurrentUa
                    assumedMa = sourceCurrentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA
                } else {
                    val (scaled, wasAssumedMa) = normalizeCurrentToUa(
                        raw = sourceCurrentUa,
                        microampConfirmed = microampConfirmed,
                        assumeMilliamps = assumeMilliamps,
                        allowPositiveMilliampAssumption = allowPositiveMilliampAssumption,
                    )
                    currentUa = scaled
                    assumedMa = wasAssumedMa
                }
            }
            else -> return BatteryPowerReading(PowerFlowState.UNAVAILABLE, null, null)
        }

        val watts = voltageVolts * (abs(currentUa.toDouble()) / 1_000_000.0)
        if (!watts.isFinite() || watts < 0.0 || watts > MAX_PLAUSIBLE_WATTS) {
            return BatteryPowerReading(PowerFlowState.UNAVAILABLE, null, null)
        }

        return when {
            currentUa == 0L || watts < IDLE_POWER_THRESHOLD_WATTS ->
                BatteryPowerReading(PowerFlowState.IDLE, 0.0, currentUa, assumedMa)
            currentUa > 0L ->
                BatteryPowerReading(PowerFlowState.CHARGING, watts, currentUa, assumedMa)
            else ->
                BatteryPowerReading(PowerFlowState.DISCHARGING, watts, currentUa, assumedMa)
        }
    }

    private fun normalizeCurrentToUa(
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

    fun parseSamsungBatteryDump(dumpText: String): SamsungBatteryDump {
        var bsoh: Int? = null
        var dumpsysSoh: Int? = null
        var asoc: Int? = null
        var explicitCycle: Int? = null
        var savedUsageCycles: Int? = null

        dumpText.lineSequence().forEach { line ->
            if (bsoh == null) {
                bsohRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.let { raw ->
                    bsoh = parseValidPercentage(raw)
                }
            }
            if (dumpsysSoh == null) {
                dumpsysSohRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.let { raw ->
                    dumpsysSoh = parseValidPercentage(raw)
                }
            }
            if (asoc == null) {
                asocRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.let { raw ->
                    asoc = parseValidPercentage(raw)
                }
            }
            if (explicitCycle == null) {
                explicitCycleRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
                    if (raw in 1..BatteryTelemetrySnapshot.MAX_CYCLE_COUNT.toLong()) {
                        explicitCycle = raw.toInt()
                    }
                }
            }
            if (savedUsageCycles == null) {
                savedUsageRegex.matchEntire(line)?.groupValues?.getOrNull(1)?.toLongOrNull()?.let { raw ->
                    if (raw in 0..MAX_SAVED_BATTERY_USAGE) {
                        savedUsageCycles = (raw / 100L).toInt()
                    }
                }
            }
        }

        val (cycleCount, cycleSource) = when {
            explicitCycle != null -> explicitCycle to CycleSource.SAMSUNG_BATTERY_CYCLE
            savedUsageCycles != null -> savedUsageCycles to CycleSource.SAMSUNG_SAVED_USAGE
            else -> null to null
        }

        val (sohPercent, sohSource) = when {
            bsoh != null -> bsoh to SohSource.SAMSUNG_BSOH
            dumpsysSoh != null -> dumpsysSoh to SohSource.DUMPSYS_SOH
            asoc != null -> asoc to SohSource.SAMSUNG_ASOC
            else -> null to null
        }

        return SamsungBatteryDump(
            cycleCount = cycleCount,
            cycleSource = cycleSource,
            sohPercent = sohPercent,
            sohSource = sohSource,
        )
    }

    fun mergeCycleCount(androidExtraCycle: Int?, dump: SamsungBatteryDump?): Pair<Int?, CycleSource?> {
        val androidValid = androidExtraCycle?.takeIf { it in 1..BatteryTelemetrySnapshot.MAX_CYCLE_COUNT }
        if (androidValid != null) return androidValid to CycleSource.ANDROID_EXTRA
        val dumpValid = dump?.cycleCount?.takeIf { it in 0..BatteryTelemetrySnapshot.MAX_CYCLE_COUNT }
        if (dumpValid != null) return dumpValid to dump.cycleSource
        return null to null
    }

    fun mergeSohPercent(androidSohProperty: Int?, dump: SamsungBatteryDump?): Pair<Int?, SohSource?> {
        val androidValid = androidSohProperty?.takeIf { it in 1..100 }
        if (androidValid != null) return androidValid to SohSource.ANDROID_PROPERTY
        val dumpValid = dump?.sohPercent?.takeIf { it in 1..100 }
        if (dumpValid != null) return dumpValid to dump.sohSource
        return null to null
    }

    private fun parseValidPercentage(raw: String): Int? {
        val value = raw.toDoubleOrNull() ?: return null
        if (!value.isFinite() || value < 1.0 || value > 100.0) return null
        return value.roundToInt().coerceIn(1, 100)
    }
}
