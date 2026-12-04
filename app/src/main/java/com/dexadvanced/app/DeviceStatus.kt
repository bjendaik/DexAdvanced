package com.dexadvanced.app

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.view.Display
import java.util.Locale

data class ScreenStatus(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRate: Float?
) {
    val resolution get() = "$width × $height"
    val refreshLabel get() = refreshRate?.let { String.format(Locale.getDefault(), "%.2f Hz", it) }
}

data class DisplayStatus(val phone: ScreenStatus?, val external: List<ScreenStatus>) {
    companion object {
        fun read(context: Context): DisplayStatus {
            val displays = context.getSystemService(DisplayManager::class.java).displays.filter(Display::isValid)
            val phone = displays.firstOrNull { it.displayId == Display.DEFAULT_DISPLAY }?.snapshot()
            val external = displays.filter { it.displayId != Display.DEFAULT_DISPLAY }.map { it.snapshot() }
            return DisplayStatus(phone, external)
        }

        private fun Display.snapshot(): ScreenStatus {
            val mode = mode
            return ScreenStatus(
                displayId, name, mode.physicalWidth, mode.physicalHeight,
                refreshRate.takeIf { it.isFinite() && it > 0 }
            )
        }
    }
}

data class BatteryStatus(val percent: Int? = null, val state: Int = R.string.unknown_status) {
    val percentLabel get() = percent?.let { "$it%" }

    companion object {
        fun read(intent: Intent): BatteryStatus {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (scale > 0 && level in 0..scale) (100.0 * level / scale).toInt() else null
            val state = when (intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
                BatteryManager.BATTERY_STATUS_CHARGING -> R.string.battery_state_charging
                BatteryManager.BATTERY_STATUS_DISCHARGING -> R.string.battery_state_discharging
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> R.string.battery_state_not_charging
                BatteryManager.BATTERY_STATUS_FULL -> R.string.battery_state_full
                else -> R.string.unknown_status
            }
            return BatteryStatus(percent, state)
        }
    }
}
