package com.chargingdisplay.data

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class ChargingSample(
    val watts: Double?,
    val batteryPercent: Int?,
    val temperatureC: Double?,
    val chargingLabel: String,
    val minutesRemaining: Int?,
    val isTest: Boolean,
    val batteryElectrical: BatteryElectrical? = null,
) {
    val wattText: String get() {
        val power = watts ?: return "— W"
        if (!isTest && power > 0 && power < LOW_BATTERY_POWER_WATTS) {
            val milliwatts = power * 1_000
            return if (milliwatts < 0.1) "< 0.1 mW" else String.format(Locale.US, "%.1f mW", milliwatts)
        }
        return String.format(Locale.US, "%.1f W", power)
    }
    val title: String get() = if (watts == null) "$chargingLabel · $wattText" else "$chargingLabel — $wattText"
    val sourceLabel: String get() = when {
        isTest -> "TEST"
        batteryElectrical?.currentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA -> "Ước tính tại pin · giả định mA"
        else -> "Ước tính tại pin"
    }
    val details: String get() = listOfNotNull(
        batteryPercent?.let { "Pin $it%" },
        minutesRemaining?.let { "Còn $it phút" },
    ).joinToString(" · ")
    val displayDetails: String get() = listOfNotNull(
        sourceLabel,
        when (batteryElectrical?.currentMethod) {
            BatteryCurrentMethod.AVERAGE -> "Dòng trung bình"
            BatteryCurrentMethod.CHARGE_COUNTER -> "Qua điện lượng"
            else -> null
        },
        details.takeIf { it.isNotEmpty() },
    ).joinToString(" · ")
}

enum class BatteryCurrentMethod(val label: String, val property: String) {
    INSTANT("Dòng pin", "CURRENT_NOW"),
    AVERAGE("Dòng pin trung bình", "CURRENT_AVERAGE"),
    CHARGE_COUNTER("Dòng pin ước tính từ điện lượng", "CHARGE_COUNTER"),
    INSTANT_ASSUMED_MA("Dòng pin (giả định mA)", "CURRENT_NOW_AS_MA"),
}

data class BatteryElectrical(
    val voltageMv: Int? = null,
    val instantUa: Long? = null,
    val averageUa: Long? = null,
    val chargeCounterUah: Long? = null,
    val counterWindowSeconds: Long? = null,
    val collectingCounter: Boolean = false,
    val currentUa: Long? = null,
    val currentMethod: BatteryCurrentMethod? = null,
) {
    val measurementNote: String? get() = when {
        collectingCounter -> "Đang đối chiếu với mức tăng điện lượng pin. Giữ ứng dụng mở khoảng 30 giây."
        voltageMv == null -> "Android chưa báo điện áp pin."
        currentUa == null && counterWindowSeconds != null -> "Chưa thấy điện lượng pin tăng trong khoảng lấy mẫu."
        currentUa == null && instantUa == 0L -> "Android báo 0 A. Chưa đủ dữ liệu để tính công suất sạc."
        currentUa == null -> "Android chưa báo dòng pin."
        else -> null
    }
}

internal const val LOW_BATTERY_POWER_WATTS = 0.1

internal fun powerAtBatteryWatts(voltageMv: Int, currentUa: Long): Double =
    voltageMv.toDouble() * currentUa / 1_000_000_000.0

internal fun isLowChargingPower(voltageMv: Int?, currentUa: Long?): Boolean =
    voltageMv != null && currentUa != null && currentUa > 0 &&
        powerAtBatteryWatts(voltageMv, currentUa) < LOW_BATTERY_POWER_WATTS

fun interface ChargingSource {
    fun read(): ChargingSample
}

class SimulatedChargingSource : ChargingSource {
    private val sweep = doubleArrayOf(0.0, 2.8, -4.6, 6.7, -9.0, 11.8, -1.5)
    private var index = 0
    var watts: Double = 38.5
        set(value) {
            field = if (value.isFinite()) value.coerceIn(0.0, 65.0) else 38.5
        }

    fun reset() { index = 0 }

    fun advance() {
        val previous = wattAt(index)
        do {
            index = (index + 1) % sweep.size
        } while (wattAt(index) == previous)
    }

    override fun read(): ChargingSample {
        return ChargingSample(
            watts = wattAt(index),
            batteryPercent = 68,
            temperatureC = 32.5,
            chargingLabel = "Sạc siêu nhanh 2.0",
            minutesRemaining = 19,
            isTest = true,
        )
    }

    private fun wattAt(phase: Int): Double {
        val candidate = abs(watts + sweep[phase])
        val reflected = if (candidate > 65.0) 130.0 - candidate else candidate
        return (reflected * 10).roundToInt() / 10.0
    }
}
