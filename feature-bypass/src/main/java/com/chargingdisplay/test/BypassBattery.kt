package com.chargingdisplay.test

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

internal data class BypassBattery(val wired: Boolean, val percent: Int?, val status: Int) {
    fun summary(): String {
        val charging = when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "Android báo đang nạp pin"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "Android báo pin không nạp"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "Android báo pin đang xả"
            BatteryManager.BATTERY_STATUS_FULL -> "Android báo pin đầy"
            else -> "Chưa có trạng thái nạp pin"
        }
        return "Pin ${percent?.let { "$it%" } ?: "—"} · $charging"
    }

    companion object {
        fun read(context: Context): BypassBattery =
            from(context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)))

        fun from(intent: Intent?): BypassBattery {
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val wired = (plugged and (BatteryManager.BATTERY_PLUGGED_AC or BatteryManager.BATTERY_PLUGGED_USB)) != 0 &&
                (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS) == 0
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val percent = if (scale > 0 && level in 0..scale) ((level.toLong() * 100) / scale).toInt() else null
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                ?: BatteryManager.BATTERY_STATUS_UNKNOWN
            return BypassBattery(wired, percent, status)
        }
    }
}
