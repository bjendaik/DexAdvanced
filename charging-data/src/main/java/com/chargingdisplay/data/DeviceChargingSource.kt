package com.chargingdisplay.data

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock

class DeviceChargingSource(
    context: Context,
    private val onReadError: (RuntimeException) -> Unit = {},
) : ChargingSource {
    private val context = context.applicationContext
    private val manager = this.context.getSystemService(BatteryManager::class.java)
    private val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
    private val counter = ChargeCounterEstimator()

    override fun read(): ChargingSample = read(assumeMilliamps = false)

    @Synchronized
    fun read(assumeMilliamps: Boolean): ChargingSample = try {
        readBattery(assumeMilliamps)
    } catch (error: RuntimeException) {
        counter.reset()
        onReadError(error)
        BatteryReading().toSample()
    }

    @Synchronized
    fun resetTracking() = counter.reset()

    private fun readBattery(assumeMilliamps: Boolean): ChargingSample {
        val battery = context.registerReceiver(null, batteryFilter)
        if (battery == null || !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) {
            counter.reset()
            return BatteryReading().toSample()
        }

        val plugged = battery.intExtraOrNull(BatteryManager.EXTRA_PLUGGED)?.let { it != 0 }
        val status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val charging = plugged == true && status == BatteryManager.BATTERY_STATUS_CHARGING
        val voltageMv = battery.intExtraOrNull(BatteryManager.EXTRA_VOLTAGE)?.takeIf { it > 0 }
        val capacity = batteryPercent(
            level = battery.intExtraOrNull(BatteryManager.EXTRA_LEVEL),
            scale = battery.intExtraOrNull(BatteryManager.EXTRA_SCALE),
        ) ?: manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 }

        return BatteryReading(
            plugged = plugged,
            status = status,
            capacity = capacity,
            temperatureTenths = battery.intExtraOrNull(BatteryManager.EXTRA_TEMPERATURE),
            electrical = readElectrical(voltageMv, charging, assumeMilliamps),
            remainingMs = if (charging) manager.computeChargeTimeRemaining() else null,
        ).toSample()
    }

    private fun readElectrical(voltageMv: Int?, charging: Boolean, assumeMilliamps: Boolean): BatteryElectrical {
        val immediate = readProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val needsFallback = charging && (immediate == null || immediate == 0L || isLowChargingPower(voltageMv, immediate))
        val assumedCurrent = immediate?.takeIf {
            assumeMilliamps && needsFallback && it in 1..MAX_ASSUMED_CURRENT_MA
        }?.times(1_000L)
        val average = if (needsFallback) {
            readProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
        } else null
        val positiveAverage = average?.takeIf { it > 0 }
        val usableAverage = positiveAverage?.takeUnless { isLowChargingPower(voltageMv, it) }
        val compareCounter = needsFallback ||
            (charging && immediate != null && immediate < 0 && isLowChargingPower(voltageMv, -immediate))
        val chargeCounter = if (compareCounter && usableAverage == null) {
            readProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 }
        } else null
        val estimate = if (chargeCounter != null) {
            counter.observe(chargeCounter, SystemClock.elapsedRealtime())
        } else {
            counter.reset()
            null
        }
        val currentMethod = when {
            !needsFallback && immediate != null -> BatteryCurrentMethod.INSTANT
            usableAverage != null -> BatteryCurrentMethod.AVERAGE
            estimate?.currentUa != null -> BatteryCurrentMethod.CHARGE_COUNTER
            assumedCurrent != null -> BatteryCurrentMethod.INSTANT_ASSUMED_MA
            immediate != null && immediate > 0 -> BatteryCurrentMethod.INSTANT
            positiveAverage != null -> BatteryCurrentMethod.AVERAGE
            else -> null
        }
        val current = when (currentMethod) {
            BatteryCurrentMethod.INSTANT -> immediate
            BatteryCurrentMethod.AVERAGE -> positiveAverage
            BatteryCurrentMethod.CHARGE_COUNTER -> estimate?.currentUa
            BatteryCurrentMethod.INSTANT_ASSUMED_MA -> assumedCurrent
            null -> null
        }

        return BatteryElectrical(
            voltageMv = voltageMv,
            instantUa = immediate,
            averageUa = average,
            chargeCounterUah = chargeCounter,
            counterWindowSeconds = estimate?.let { it.elapsedMs / 1_000 },
            collectingCounter = needsFallback && estimate?.let { it.elapsedMs < ChargeCounterEstimator.MIN_WINDOW_MS } == true,
            currentUa = current,
            currentMethod = currentMethod,
        )
    }

    private fun readProperty(property: Int): Long? =
        manager.getLongProperty(property).takeIf { it > Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }

    private fun Intent.intExtraOrNull(key: String): Int? =
        getIntExtra(key, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }

    private fun batteryPercent(level: Int?, scale: Int?): Int? =
        if (level != null && scale != null && scale > 0 && level in 0..scale) {
            ((level.toLong() * 100 + scale / 2) / scale).toInt()
        } else null

    private companion object {
        // Limit the manual mA interpretation to the range of a phone battery's charge current.
        const val MAX_ASSUMED_CURRENT_MA = 15_000L
    }
}

internal data class BatteryReading(
    val plugged: Boolean? = null,
    val status: Int = BatteryManager.BATTERY_STATUS_UNKNOWN,
    val capacity: Int? = null,
    val temperatureTenths: Int? = null,
    val electrical: BatteryElectrical = BatteryElectrical(),
    val remainingMs: Long? = null,
) {
    fun toSample(): ChargingSample {
        val voltage = electrical.voltageMv
        val currentUa = electrical.currentUa
        val watts = if (plugged == true && voltage != null && currentUa != null && currentUa >= 0) {
            powerAtBatteryWatts(voltage, currentUa)
        } else null
        val label = when {
            plugged == null -> "Chưa có trạng thái sạc"
            !plugged -> "Chưa cắm sạc"
            status == BatteryManager.BATTERY_STATUS_FULL -> "Pin đã đầy"
            currentUa != null && currentUa < 0 -> "Đang cắm nguồn · pin đang xả"
            status == BatteryManager.BATTERY_STATUS_CHARGING || (currentUa != null && currentUa > 0) -> "Đang sạc"
            status == BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Đang cắm nguồn · chưa nạp pin"
            else -> "Đang cắm nguồn"
        }
        val minutes = remainingMs?.takeIf { it > 0 && plugged == true && status == BatteryManager.BATTERY_STATUS_CHARGING }
            ?.takeUnless { currentUa != null && currentUa < 0 }
            ?.let { (it - 1) / 60_000 + 1 }
            ?.takeIf { it <= Int.MAX_VALUE }
            ?.toInt()
        return ChargingSample(
            watts = watts,
            batteryPercent = capacity,
            temperatureC = temperatureTenths?.div(10.0),
            chargingLabel = label,
            minutesRemaining = minutes,
            isTest = false,
            batteryElectrical = electrical,
        )
    }
}
