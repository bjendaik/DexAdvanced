package com.chargingdisplay.test

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import com.chargingdisplay.data.ChargingSample
import com.chargingdisplay.display.ChargingNotifications
import com.chargingdisplay.display.DisplayLog
import com.chargingdisplay.display.Evidence
import com.chargingdisplay.display.OverlayOptions
import com.chargingdisplay.display.chargingMessage
import com.dexadvanced.shizuku.BilingualMessages
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TestConfig(
    val simulated: Boolean = false,
    val assumeMilliamps: Boolean = false,
    val watts: Double = 38.5,
    val automatic: Boolean = false,
    val notifications: Boolean = true,
    val liveUpdates: Boolean = false,
    val lockOverlay: Boolean = false,
    val lockNotificationOnly: Boolean = false,
    val systemUiProbe: Boolean = false,
    val dex: Boolean = false,
    val aodProbe: Boolean = false,
    val dexNotifications: Boolean = true,
    val dexWindow: Boolean = true,
    val dexWidget: Boolean = true,
    val displayId: Int? = null,
    val overlay: OverlayOptions = OverlayOptions(),
)

enum class TestMode { IDLE, TIMER, WAIT_FOR_POWER, ACTIVE }

data class Session(
    val mode: TestMode = TestMode.IDLE,
    val sample: ChargingSample? = null,
    val delaySeconds: Int = 0,
    val watchingPower: Boolean = false,
)

data class LogEntry(val time: String, val scope: String, val evidence: Evidence, val detail: String) {
    override fun toString() = "$time  [${evidence.label}]  $scope · $detail"

    fun localized(context: Context): String {
        val message = BilingualMessages.localize(context, R.raw.bypass_messages, toString())
        return chargingMessage(context, message)
    }
}

object TestState : DisplayLog {
    private val _config = MutableStateFlow(TestConfig())
    val config = _config.asStateFlow()
    private val _session = MutableStateFlow(Session())
    val session = _session.asStateFlow()
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs = _logs.asStateFlow()
    private val stamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss.SSS")

    fun configure(value: TestConfig) {
        _config.value = if (BuildConfig.CHARGING_TEST_DATA) value else value.copy(simulated = false)
    }

    fun session(value: Session) { _session.value = value }

    @Synchronized
    override fun record(scope: String, evidence: Evidence, detail: String) {
        val entry = LogEntry(LocalDateTime.now().format(stamp), scope, evidence, detail)
        _logs.value = (_logs.value + entry).takeLast(800)
    }

    fun export(entries: List<LogEntry> = logs.value): String =
        "DeX Advanced · Chẩn đoán sạc v${BuildConfig.SOURCE_VERSION}\nCông suất TEST hoặc ước tính tại pin · giờ cục bộ của thiết bị\n\n" +
            entries.joinToString(separator = "\n", postfix = "\n")

    fun logBattery(sample: ChargingSample) {
        val electrical = sample.batteryElectrical ?: return
        val voltage = electrical.voltageMv?.let { "$it mV" } ?: "—"
        val current = electrical.currentUa?.let { "$it µA" } ?: "—"
        val method = electrical.currentMethod?.property ?: "chưa xác định"
        val instant = electrical.instantUa?.let { "$it µA" } ?: "—"
        val average = electrical.averageUa?.let { "$it µA" } ?: "—"
        val counter = electrical.chargeCounterUah?.let { "$it µAh" } ?: "—"
        val duration = electrical.counterWindowSeconds?.let { "$it giây" } ?: "—"
        record("Pin thiết bị", if (sample.watts == null) Evidence.INFO else Evidence.API_OK,
            "${sample.chargingLabel} · pin ${sample.batteryPercent?.let { "$it%" } ?: "—"} · điện áp $voltage · " +
                "CURRENT_NOW=$instant · CURRENT_AVERAGE=$average · CHARGE_COUNTER=$counter · " +
                "cửa sổ $duration · dùng $current ($method) · ${sample.wattText}")
    }
}

data class LockState(val keyguard: Boolean, val locked: Boolean, val secure: Boolean, val interactive: Boolean) {
    fun description() = "Keyguard=$keyguard · thiết bị khóa=$locked · bảo mật=$secure · màn hình tương tác=$interactive"
}

data class Screen(
    val id: Int, val name: String, val width: Int, val height: Int, val presentation: Boolean,
) {
    fun description() = "ID $id · $name · ${width}×$height px" +
        if (id == Display.DEFAULT_DISPLAY) " · màn hình mặc định" else if (presentation) " · presentation" else ""
}

object DeviceInfo {
    fun lock(context: Context): LockState {
        val manager = context.getSystemService(KeyguardManager::class.java)
        return LockState(
            keyguard = manager.isKeyguardLocked,
            locked = manager.isDeviceLocked,
            secure = manager.isDeviceSecure || manager.isKeyguardSecure,
            interactive = context.getSystemService(PowerManager::class.java).isInteractive,
        )
    }

    fun plugged(context: Context): Boolean =
        context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)?.let { it != 0 } ?: false

    fun screens(context: Context): List<Screen> {
        val manager = context.getSystemService(DisplayManager::class.java)
        val presentations = manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }.toSet()
        return manager.displays.sortedBy { it.displayId }.map {
            Screen(it.displayId, it.name, it.mode.physicalWidth, it.mode.physicalHeight, it.displayId in presentations)
        }
    }

    fun logSnapshot(context: Context) {
        TestState.record("Thiết bị", Evidence.INFO,
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · API ${Build.VERSION.SDK_INT} · bản dựng ${Build.DISPLAY}")
        TestState.record("Quyền", Evidence.API_OK,
            "Thông báo=${ChargingNotifications.canPost(context)} · overlay=${Settings.canDrawOverlays(context)}")
        TestState.record("B · KeyguardManager", Evidence.API_OK, lock(context).description())
        TestState.record("Nguồn ngoài", Evidence.API_OK, if (plugged(context)) "Đang cắm" else "Đang rút")
        logDisplays(context)
    }

    fun logDisplays(context: Context) {
        val screens = screens(context)
        TestState.record("D · DisplayManager", Evidence.API_OK, screens.joinToString(" / ") { it.description() })
        val detail = if (screens.any { it.id != Display.DEFAULT_DISPLAY }) {
            "Có display phụ. Cần xác nhận đang dùng DeX và loại kết nối trên thiết bị."
        } else {
            "Android chỉ trả về display mặc định. Chưa có display phụ để thử cửa sổ nổi."
        }
        TestState.record("D · Samsung DeX", Evidence.UNVERIFIED, detail)
    }

    fun inspectAod(context: Context) {
        val installed = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getApplicationInfo("com.samsung.android.app.aodservice", 0).enabled
        }.getOrNull()
        TestState.record("E · AOD", Evidence.API_OK, "Gói Samsung AOD khả kiến và bật=${installed ?: "không đọc được"}")
        TestState.record("E · Watt trên AOD gốc", Evidence.UNSUPPORTED,
            "Chưa tìm thấy API Android hoặc Samsung công khai để chèn nội dung vào AOD gốc.")
        TestState.record("E · Thông báo / Live Updates", Evidence.UNVERIFIED,
            "Quan sát riêng trên AOD. Firmware và cài đặt AOD quyết định những gì được hiển thị.")
    }
}
