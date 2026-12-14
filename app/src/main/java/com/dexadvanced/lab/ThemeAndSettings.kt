package com.dexadvanced.lab

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.view.Display
import com.dexadvanced.notifications.HoverTooltips
import org.json.JSONObject
import java.util.Locale

enum class MenuPosition(val labelRes: Int) {
    AUTO(R.string.menu_auto),
    BOTTOM(R.string.menu_bottom),
    LEFT(R.string.menu_left),
}

enum class AppTheme(val labelRes: Int) {
    SYSTEM(R.string.theme_system),
    LIGHT(R.string.theme_light),
    DARK(R.string.theme_dark);

    companion object {
        fun fromStorage(name: String?): AppTheme? =
            if (name == "AMOLED") DARK else entries.firstOrNull { it.name == name }
    }
}

data class Appearance(
    val theme: AppTheme = AppTheme.SYSTEM,
    val menu: MenuPosition = MenuPosition.AUTO,
    val hoverTooltips: Boolean = true,
) {
    fun export(): JSONObject = JSONObject()
        .put("theme", theme.name)
        .put("menu", menu.name)
        .put("hoverTooltips", hoverTooltips)
        .put("accent", "BLUE")

    companion object {
        fun read(data: JSONObject): Appearance = Appearance(
            requireNotNull(AppTheme.fromStorage(data.getString("theme"))) { "Giao diện không hợp lệ." },
            MenuPosition.valueOf(data.getString("menu")),
            data.optBoolean("hoverTooltips", true),
        )
    }
}

class AppearanceSettings(context: Context) {
    private val prefs = context.getSharedPreferences(HoverTooltips.PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): Appearance = Appearance(
        AppTheme.fromStorage(prefs.getString("theme", null)) ?: AppTheme.SYSTEM,
        MenuPosition.entries.firstOrNull { it.name == prefs.getString("menu", null) } ?: MenuPosition.AUTO,
        prefs.getBoolean(HoverTooltips.KEY_ENABLED, true),
    )

    fun save(value: Appearance) {
        prefs.edit()
            .putString("theme", value.theme.name)
            .putString("menu", value.menu.name)
            .putBoolean(HoverTooltips.KEY_ENABLED, value.hoverTooltips)
            .remove("accent")
            .apply()
    }

    fun observe(onChange: (Appearance) -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange(load()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}

data class ScreenStatus(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val refreshRate: Float?,
) {
    val resolution: String get() = "$width × $height"
    val refreshLabel: String? get() = refreshRate?.let { String.format(Locale.getDefault(), "%.2f Hz", it) }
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
                displayId,
                name,
                mode.physicalWidth,
                mode.physicalHeight,
                refreshRate.takeIf { it.isFinite() && it > 0 },
            )
        }
    }
}

data class BatteryStatus(val percent: Int? = null, val state: Int = R.string.unknown_status) {
    val percentLabel: String? get() = percent?.let { "$it%" }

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
