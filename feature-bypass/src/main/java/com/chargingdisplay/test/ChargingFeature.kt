package com.chargingdisplay.test

import android.app.Activity
import android.content.Context
import androidx.core.content.edit
import com.chargingdisplay.data.DeviceChargingSource
import com.chargingdisplay.display.ChargingWidget
import com.chargingdisplay.display.failure
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

data class BatteryProtectionPreferences(
    val threshold: Int = BatteryProtectionLease.LIMITS.first,
    val autoWithWiredDisplay: Boolean = false,
)

/** Charging state is owned by the application process and survives navigation. */
class ChargingFeature private constructor(context: Context) {
    private val preferences = context.getSharedPreferences("charging_preferences", Context.MODE_PRIVATE)
    private val savedMode = preferences.getString(MODE, null)
    internal val bypassControl = BypassControl(context)
    internal val deviceSource = DeviceChargingSource(context) {
        TestState.failure("Pin thiết bị", "Đọc BatteryManager", it)
    }

    private val _settings = MutableStateFlow(
        BatteryProtectionPreferences(
            threshold = savedLimit(preferences.getInt(THRESHOLD, BatteryProtectionLease.LIMITS.first), savedMode),
            autoWithWiredDisplay = savedMode == BATTERY_PROTECTION && preferences.getBoolean(AUTO_WITH_WIRED_DISPLAY, false),
        )
    )
    val settings = _settings.asStateFlow()
    val status = bypassControl.state
    val logs = TestState.logs
    private var wiredConnectionHandled = false
    private var detachedRecoveryAttempted = false
    private var wiredDisplayObservation: AutoCloseable? = null
    private val _wiredDisplay = MutableStateFlow<Boolean?>(null)
    internal val wiredDisplay = _wiredDisplay.asStateFlow()

    /** The observer lasts as long as the process and never retains an Activity. */
    fun observeWiredDisplay(connected: () -> Boolean?, observe: (Runnable) -> AutoCloseable) {
        if (wiredDisplayObservation != null) return
        val update = Runnable {
            val present = connected()
            if (present == false) wiredConnectionHandled = false
            if (present == true) detachedRecoveryAttempted = false
            _wiredDisplay.value = present
        }
        wiredDisplayObservation = observe(update)
        update.run()
    }

    fun applySettings(value: BatteryProtectionPreferences) {
        val updated = value.copy(threshold = value.threshold.coerceIn(BatteryProtectionLease.LIMITS))
        preferences.edit {
            putInt(THRESHOLD, updated.threshold)
            putBoolean(AUTO_WITH_WIRED_DISPLAY, updated.autoWithWiredDisplay)
            putString(MODE, BATTERY_PROTECTION)
        }
        if (!updated.autoWithWiredDisplay) wiredConnectionHandled = false
        _settings.value = updated
    }

    fun toggleProtection(host: Activity) {
        val current = status.value
        if (!current.stopping) {
            val threshold = settings.value.threshold.takeUnless { current.running || current.restorePending }
            BypassMonitorService.change(host, threshold, wiredSession = wiredDisplay.value == true)
        }
    }

    fun onWiredDisplayStatus(host: Activity) {
        val config = settings.value
        if (!config.autoWithWiredDisplay || !BypassMonitorService.isSupportedDevice()) return
        val current = status.value
        if (current.stopping) return
        val connected = wiredDisplay.value
        if (connected == false && current.restorePending && !current.running && !detachedRecoveryAttempted &&
            ShizukuAccess.status() == ShizukuStatus.READY
        ) {
            detachedRecoveryAttempted = true
            BypassMonitorService.change(host, null)
        }
        if (connected != true || wiredConnectionHandled) return
        if (current.running) {
            wiredConnectionHandled = true
            return
        }
        if (current.restorePending || ShizukuAccess.status() != ShizukuStatus.READY) return
        BypassMonitorService.change(host, config.threshold, wiredSession = true)
        wiredConnectionHandled = status.value.running
    }

    fun exportConfig(): JSONObject = JSONObject()
        .put(THRESHOLD, settings.value.threshold)
        .put(AUTO_WITH_WIRED_DISPLAY, settings.value.autoWithWiredDisplay)
        .put(MODE, BATTERY_PROTECTION)

    fun prepareRestore(data: JSONObject): BatteryProtectionPreferences {
        val threshold = data.get(THRESHOLD) as? Int ?: error("Ngưỡng Bảo vệ pin không hợp lệ")
        require(threshold in BatteryProtectionLease.LIMITS) { "Ngưỡng Bảo vệ pin nằm ngoài phạm vi" }
        val autoWithWiredDisplay = data.get(AUTO_WITH_WIRED_DISPLAY) as? Boolean ?: error("Tùy chọn tự bật theo màn hình có dây không hợp lệ")
        val mode = data.optString(MODE)
        return BatteryProtectionPreferences(
            threshold = savedLimit(threshold, mode),
            autoWithWiredDisplay = mode == BATTERY_PROTECTION && autoWithWiredDisplay,
        )
    }

    companion object {
        const val OPEN_CHARGING = ChargingWidget.OPEN_CHARGING
        private const val THRESHOLD = "threshold"
        // This key is shared with settings and backups created before the trigger changed.
        private const val AUTO_WITH_WIRED_DISPLAY = "auto_with_dex"
        private const val MODE = "mode"
        private const val BATTERY_PROTECTION = "BATTERY_PROTECTION"

        @Volatile private var instance: ChargingFeature? = null
        fun from(context: Context): ChargingFeature =
            instance ?: synchronized(this) {
                instance ?: ChargingFeature(context.applicationContext).also { instance = it }
            }

        private fun savedLimit(threshold: Int, mode: String?): Int = when (mode) {
            "LIMIT_20" -> 20
            "LIMIT_40" -> 40
            else -> threshold.coerceIn(BatteryProtectionLease.LIMITS)
        }
    }
}
