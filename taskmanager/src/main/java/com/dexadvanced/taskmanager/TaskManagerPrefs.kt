package com.dexadvanced.taskmanager

import android.content.Context
import android.content.SharedPreferences

/**
 * Persists lightweight user preferences for the floating monitor overlay, chart window,
 * and resource alerts. Never writes telemetry samples or usage history to disk.
 */
object TaskManagerPrefs {
    private const val PREFS_NAME = "taskmanager_prefs"

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadHistoryWindow(context: Context): ChartHistoryWindow {
        val raw = prefs(context).getString("history_window", ChartHistoryWindow.MIN_1.name)
        return ChartHistoryWindow.entries.firstOrNull { it.name == raw } ?: ChartHistoryWindow.MIN_1
    }

    fun saveHistoryWindow(context: Context, window: ChartHistoryWindow) {
        prefs(context).edit().putString("history_window", window.name).apply()
    }

    fun loadOverlayPrefs(context: Context): OverlayPreferences {
        val p = prefs(context)
        val rawMetrics = p.getStringSet("overlay_metrics", null)
        val metrics = if (rawMetrics.isNullOrEmpty()) {
            OverlayPreferences.DEFAULT_METRICS
        } else {
            rawMetrics.mapNotNull { name -> OverlayMetric.entries.firstOrNull { it.name == name } }.toSet()
                .ifEmpty { OverlayPreferences.DEFAULT_METRICS }
        }
        return OverlayPreferences(
            compactMode = p.getBoolean("overlay_compact", false),
            pinned = p.getBoolean("overlay_pinned", false),
            opacity = p.getFloat("overlay_opacity", 0.92f).coerceIn(0.45f, 1.0f),
            widthDp = p.getInt("overlay_width_dp", 240).coerceIn(180, 420),
            heightDp = p.getInt("overlay_height_dp", 0).coerceAtLeast(0),
            metrics = metrics,
        )
    }

    fun saveOverlayPrefs(context: Context, config: OverlayPreferences) {
        prefs(context).edit()
            .putBoolean("overlay_compact", config.compactMode)
            .putBoolean("overlay_pinned", config.pinned)
            .putFloat("overlay_opacity", config.opacity.coerceIn(0.45f, 1.0f))
            .putInt("overlay_width_dp", config.widthDp.coerceIn(180, 420))
            .putInt("overlay_height_dp", config.heightDp.coerceAtLeast(0))
            .putStringSet("overlay_metrics", config.metrics.mapTo(HashSet()) { it.name })
            .apply()
    }

    fun loadOverlayPosition(context: Context, displayKey: String): Pair<Int, Int>? {
        val p = prefs(context)
        val kx = "overlay_x_$displayKey"
        val ky = "overlay_y_$displayKey"
        if (!p.contains(kx) || !p.contains(ky)) return null
        return p.getInt(kx, 24) to p.getInt(ky, 120)
    }

    fun saveOverlayPosition(context: Context, displayKey: String, x: Int, y: Int) {
        prefs(context).edit()
            .putInt("overlay_x_$displayKey", x)
            .putInt("overlay_y_$displayKey", y)
            .apply()
    }

    fun loadAlertConfig(context: Context): AlertThresholdConfig {
        val p = prefs(context)
        return AlertThresholdConfig(
            enabled = p.getBoolean("alert_enabled", false),
            cpuEnabled = p.getBoolean("alert_cpu_en", false),
            cpuPercent = p.getFloat("alert_cpu_val", 85f).toDouble(),
            ramEnabled = p.getBoolean("alert_ram_en", false),
            ramPercent = p.getFloat("alert_ram_val", 88f).toDouble(),
            gpuEnabled = p.getBoolean("alert_gpu_en", false),
            gpuPercent = p.getFloat("alert_gpu_val", 90f).toDouble(),
            cpuTempEnabled = p.getBoolean("alert_cpu_temp_en", false),
            cpuTempC = p.getFloat("alert_cpu_temp_val", 80f).toDouble(),
            gpuTempEnabled = p.getBoolean("alert_gpu_temp_en", false),
            gpuTempC = p.getFloat("alert_gpu_temp_val", 78f).toDouble(),
            batteryTempEnabled = p.getBoolean("alert_bat_temp_en", false),
            batteryTempC = p.getFloat("alert_bat_temp_val", 43f).toDouble(),
            dischargeEnabled = p.getBoolean("alert_disch_en", false),
            dischargeWatts = p.getFloat("alert_disch_val", 12f).toDouble(),
        )
    }

    fun saveAlertConfig(context: Context, config: AlertThresholdConfig) {
        prefs(context).edit()
            .putBoolean("alert_enabled", config.enabled)
            .putBoolean("alert_cpu_en", config.cpuEnabled)
            .putFloat("alert_cpu_val", config.cpuPercent.toFloat())
            .putBoolean("alert_ram_en", config.ramEnabled)
            .putFloat("alert_ram_val", config.ramPercent.toFloat())
            .putBoolean("alert_gpu_en", config.gpuEnabled)
            .putFloat("alert_gpu_val", config.gpuPercent.toFloat())
            .putBoolean("alert_cpu_temp_en", config.cpuTempEnabled)
            .putFloat("alert_cpu_temp_val", config.cpuTempC.toFloat())
            .putBoolean("alert_gpu_temp_en", config.gpuTempEnabled)
            .putFloat("alert_gpu_temp_val", config.gpuTempC.toFloat())
            .putBoolean("alert_bat_temp_en", config.batteryTempEnabled)
            .putFloat("alert_bat_temp_val", config.batteryTempC.toFloat())
            .putBoolean("alert_disch_en", config.dischargeEnabled)
            .putFloat("alert_disch_val", config.dischargeWatts.toFloat())
            .apply()
    }
}
