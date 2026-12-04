package com.chargingdisplay.test

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import com.chargingdisplay.data.ChargingSample
import com.chargingdisplay.data.SimulatedChargingSource
import com.chargingdisplay.display.ChargingNotifications
import com.chargingdisplay.display.ChargingOverlay
import com.chargingdisplay.display.ChargingWidget
import com.chargingdisplay.display.Evidence
import com.chargingdisplay.display.OverlayAlignment
import com.chargingdisplay.display.OverlayOptions
import com.chargingdisplay.display.failure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class TestService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val simulatedSource = SimulatedChargingSource()
    private val deviceSource get() = ChargingFeature.from(this).deviceSource
    private var currentSample: ChargingSample? = null
    private lateinit var notifications: ChargingNotifications
    private lateinit var lockOverlay: ChargingOverlay
    private lateinit var dexOverlay: ChargingOverlay
    private lateinit var displays: DisplayManager
    private lateinit var open: PendingIntent
    private lateinit var stop: PendingIntent
    private var config = TestConfig()
    private var mode = TestMode.IDLE
    private var watchesPower = false
    private var plugged = false
    private var acquiredTimerLock: PowerManager.WakeLock? = null
    private var systemProbe: Job? = null
    private var aodChecked = false
    private var widgetSent = false
    private var lastLock: LockState? = null
    private var lastLockResult: String? = null
    private var lastDexResult: String? = null
    private var lastNoticeRoute = ""
    private var receiverRegistered = false
    private var displayRegistered = false

    private val timer = Runnable { show() }
    private val tick = Runnable {
        if (mode == TestMode.ACTIVE) {
            if (config.simulated && config.automatic) simulatedSource.advance()
            render(republish = true)
            scheduleTick()
        }
    }
    private val checkLock = object : Runnable {
        override fun run() {
            if (mode != TestMode.ACTIVE) return
            val state = DeviceInfo.lock(this@TestService)
            if (state != lastLock) {
                TestState.record("B · KeyguardManager", Evidence.API_OK, state.description())
                render(republish = false)
            }
            if (state.interactive) main.postDelayed(this, 1_000)
        }
    }
    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_BATTERY_CHANGED -> onPower(intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    val state = DeviceInfo.lock(context)
                    TestState.record("B · KeyguardManager", Evidence.API_OK, state.description())
                    if (mode == TestMode.ACTIVE) {
                        render(republish = false)
                        scheduleLockCheck()
                    }
                }
            }
        }
    }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = changed(id, true)
        override fun onDisplayRemoved(id: Int) = changed(id, true)
        override fun onDisplayChanged(id: Int) = changed(id, false)
        private fun changed(id: Int, topology: Boolean) {
            if (topology) TestState.record("D · DisplayManager", Evidence.API_OK, "Danh sách màn hình thay đổi · ID $id")
            if (topology || config.dex || config.lockOverlay) render(republish = false)
            if (topology) DeviceInfo.logDisplays(this@TestService)
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = TestState.config.value
        notifications = ChargingNotifications(this, TestState)
        lockOverlay = ChargingOverlay(this, "B · Overlay màn hình khóa", TestState)
        dexOverlay = ChargingOverlay(this, "D · Cửa sổ nổi", TestState)
        open = checkNotNull(ChargingWidget.openPanel(this, 213))
        stop = PendingIntent.getBroadcast(this, 0, Intent(this, StopTestReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        displays = getSystemService(DisplayManager::class.java)
        plugged = DeviceInfo.plugged(this)
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(systemReceiver, filter)
        receiverRegistered = true
        displays.registerDisplayListener(displayListener, main)
        displayRegistered = true
        scope.launch {
            TestState.config.collect { updateConfig(it) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            notifications.createChannels(BuildConfig.CHARGING_TEST_DATA)
            val control = notifications.control(open, stop)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ChargingNotifications.CONTROL_ID, control, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(ChargingNotifications.CONTROL_ID, control)
            }
            startTest(intent?.getIntExtra(EXTRA_DELAY, 0) ?: 0)
        } catch (error: Exception) {
            TestState.failure("Phiên thử", "Khởi chạy Foreground Service", error)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startTest(seconds: Int) {
        cancelTimer()
        main.removeCallbacks(tick)
        main.removeCallbacks(checkLock)
        clearSurfaces()
        systemProbe?.cancel()
        systemProbe = null
        aodChecked = false
        lastLock = null
        lastLockResult = null
        lastDexResult = null
        watchesPower = seconds == WATCH
        plugged = DeviceInfo.plugged(this)
        DeviceInfo.logSnapshot(this)
        when {
            watchesPower && plugged && !config.simulated -> show()
            watchesPower -> {
                mode = TestMode.WAIT_FOR_POWER
                TestState.session(Session(mode, watchingPower = true))
                TestState.record("Nguồn ngoài", Evidence.INFO,
                    if (plugged) "Đã bật chế độ chờ. Rút và cắm lại để bắt đầu."
                    else "Đã bật chế độ chờ cắm sạc.")
            }
            seconds > 0 -> {
                mode = TestMode.TIMER
                TestState.session(Session(mode, delaySeconds = seconds))
                val timeout = seconds * 1_000L
                try {
                    acquiredTimerLock = getSystemService(PowerManager::class.java)
                        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:charging-test-timer")
                        .apply { setReferenceCounted(false); acquire(timeout + 3_000L) }
                } catch (error: Exception) {
                    TestState.failure("Hẹn giờ", "PowerManager.PARTIAL_WAKE_LOCK", error)
                }
                main.postDelayed(timer, timeout)
                TestState.record("Hẹn giờ", Evidence.API_OK, "Đặt lịch sau $seconds giây · màn hình có thể tắt")
            }
            else -> show()
        }
    }

    private fun show() {
        cancelTimer()
        mode = TestMode.ACTIVE
        simulatedSource.watts = config.watts
        simulatedSource.reset()
        val dataLabel = if (config.simulated) "dữ liệu TEST" else "số liệu pin thiết bị"
        TestState.record("Phiên thử", Evidence.INFO, "Bắt đầu hiển thị $dataLabel · theo dõi cắm sạc=$watchesPower")
        render(republish = true)
        scheduleTick()
        scheduleLockCheck()
        runProbes()
    }

    private fun onPower(nowPlugged: Boolean) {
        if (plugged == nowPlugged) return
        plugged = nowPlugged
        deviceSource.resetTracking()
        TestState.record("Nguồn ngoài", Evidence.API_OK, if (nowPlugged) "Vừa cắm sạc" else "Vừa rút sạc")
        if (!watchesPower) {
            if (!config.simulated) render(republish = true)
            return
        }
        if (nowPlugged) {
            show()
        } else {
            mode = TestMode.WAIT_FOR_POWER
            main.removeCallbacks(tick)
            main.removeCallbacks(checkLock)
            clearSurfaces()
            TestState.session(Session(mode, watchingPower = true))
            TestState.record("Phiên thử", Evidence.INFO, "Đã ẩn dữ liệu sạc, tiếp tục chờ cắm lại.")
        }
    }

    private fun updateConfig(newConfig: TestConfig) {
        if (config == newConfig) return
        val sourceChanged = config.simulated != newConfig.simulated
        if (sourceChanged || config.watts != newConfig.watts || config.automatic != newConfig.automatic) simulatedSource.reset()
        if (config.systemUiProbe && !newConfig.systemUiProbe) {
            systemProbe?.cancel()
            systemProbe = null
        }
        if (!newConfig.aodProbe) aodChecked = false
        config = newConfig
        simulatedSource.watts = newConfig.watts
        if (sourceChanged && !newConfig.simulated && mode == TestMode.WAIT_FOR_POWER && plugged) {
            show()
            return
        }
        if (mode != TestMode.ACTIVE) return
        render(republish = true)
        scheduleTick()
        scheduleLockCheck()
        runProbes()
    }

    private fun runProbes() {
        if (config.systemUiProbe && systemProbe == null) {
            systemProbe = scope.launch { ShizukuChecks.inspect(this@TestService, full = true) }
        }
        if (config.aodProbe && !aodChecked) {
            aodChecked = true
            DeviceInfo.inspectAod(this)
        }
    }

    private fun render(republish: Boolean) {
        if (mode != TestMode.ACTIVE) return
        val lock = DeviceInfo.lock(this)
        lastLock = lock
        val previous = currentSample
        val sample = when {
            !republish && previous != null -> previous
            config.simulated -> simulatedSource.read()
            else -> deviceSource.read(config.assumeMilliamps)
        }
        if (!sample.isTest && (previous == null || previous.isTest || previous.chargingLabel != sample.chargingLabel ||
                previous.batteryElectrical?.currentMethod != sample.batteryElectrical?.currentMethod ||
                previous.batteryElectrical?.collectingCounter != sample.batteryElectrical?.collectingCounter ||
                (previous.watts == null) != (sample.watts == null))) {
            TestState.logBattery(sample)
        }
        currentSample = sample
        val fallback = if (!config.lockOverlay) {
            lockOverlay.hide()
            lastLockResult = null
            false
        } else {
            val permission = Settings.canDrawOverlays(this)
            val phone = displays.getDisplay(Display.DEFAULT_DISPLAY)
            when {
                config.lockNotificationOnly -> {
                    lockOverlay.hide()
                    lockResult(Evidence.INFO, "Đã chọn thông báo dự phòng cho chế độ B.")
                    true
                }
                lock.secure -> {
                    lockOverlay.hide()
                    lockResult(Evidence.UNSUPPORTED, "Keyguard bảo mật. Android không cung cấp trạng thái khu vực PIN/vân tay cho overlay.")
                    true
                }
                !permission -> {
                    lockOverlay.hide()
                    lockResult(Evidence.DENIED, "Thiếu quyền hiển thị trên ứng dụng khác.")
                    true
                }
                !lock.interactive || !lock.keyguard -> {
                    lockOverlay.hide()
                    lockResult(Evidence.UNVERIFIED, "Đang chờ Keyguard không bảo mật sáng màn hình.")
                    false
                }
                phone == null -> {
                    lockOverlay.hide()
                    lockResult(Evidence.ERROR, "Display mặc định không khả kiến.")
                    true
                }
                else -> {
                    val added = lockOverlay.show(phone, config.overlay, sample)
                    val evidence = if (added) Evidence.UNVERIFIED else Evidence.INFO
                    lockResult(evidence, if (added) "Đã thử gắn gần dòng sạc. Hãy xác nhận trên màn hình khóa."
                        else "WindowManager từ chối hoặc gặp lỗi. Đang dùng thông báo dự phòng.")
                    !added
                }
            }
        }
        val route = listOfNotNull(
            "A".takeIf { config.notifications },
            "B dự phòng".takeIf { fallback },
            "D".takeIf { config.dex && config.dexNotifications },
        ).joinToString(" + ")
        if (route.isEmpty()) notifications.hide()
        else if (republish || route != lastNoticeRoute) {
            notifications.publish(sample, open, stop, config.notifications && config.liveUpdates, route)
        }
        lastNoticeRoute = route

        if (config.dex && config.dexWidget) {
            if (!widgetSent || previous?.wattText != sample.wattText || previous.displayDetails != sample.displayDetails) {
                try {
                    val count = ChargingWidget.publish(this, sample)
                    if (!widgetSent || count > 0) {
                        TestState.record("D · Widget", if (count > 0) Evidence.SENT else Evidence.UNVERIFIED,
                            if (count > 0) "${sample.wattText} · AppWidgetManager · $count widget"
                            else "Chưa có widget đã gắn vào launcher.")
                    }
                    widgetSent = true
                } catch (error: Exception) {
                    TestState.failure("D · Widget", "AppWidgetManager.updateAppWidget", error)
                }
            }
        } else clearWidget()

        if (config.dex && config.dexWindow) {
            val destination = config.displayId?.let(displays::getDisplay) ?: if (config.displayId == null) {
                displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
                    .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
                    ?: displays.displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }
            } else null
            if (lock.locked || (lock.keyguard && destination?.displayId == Display.DEFAULT_DISPLAY) || destination == null) {
                dexOverlay.hide()
                val result = "Chờ display đã chọn khả kiến và sẵn sàng hiển thị · ID ${config.displayId ?: "tự động"}"
                if (lastDexResult != result) TestState.record("D · Cửa sổ nổi", Evidence.UNVERIFIED, result)
                lastDexResult = result
            } else {
                dexOverlay.show(destination, OverlayOptions(xDp = -12, alignment = OverlayAlignment.END,
                    bottomDp = 24), sample)
                lastDexResult = null
            }
        } else {
            dexOverlay.hide()
            lastDexResult = null
        }
        TestState.session(Session(mode, sample, watchingPower = watchesPower))
    }

    private fun lockResult(evidence: Evidence, detail: String) {
        if (lastLockResult == detail) return
        lastLockResult = detail
        TestState.record("B · Màn hình khóa", evidence, detail)
    }

    private fun scheduleTick() {
        main.removeCallbacks(tick)
        if (mode == TestMode.ACTIVE && (!config.simulated || config.automatic)) main.postDelayed(tick, 2_000)
    }

    private fun scheduleLockCheck() {
        main.removeCallbacks(checkLock)
        if (mode == TestMode.ACTIVE && (config.lockOverlay || (config.dex && config.dexWindow)) &&
            DeviceInfo.lock(this).interactive) main.postDelayed(checkLock, 1_000)
    }

    private fun cancelTimer() {
        main.removeCallbacks(timer)
        acquiredTimerLock?.let { if (it.isHeld) it.release() }
        acquiredTimerLock = null
    }

    private fun clearWidget() {
        if (!widgetSent) return
        try {
            ChargingWidget.publish(this, null)
        } catch (error: Exception) {
            TestState.failure("D · Widget", "Khôi phục trạng thái chờ", error)
        }
        widgetSent = false
    }

    private fun clearSurfaces() {
        currentSample = null
        notifications.hide()
        lastNoticeRoute = ""
        lockOverlay.hide()
        dexOverlay.hide()
        clearWidget()
    }

    override fun onDestroy() {
        cancelTimer()
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        if (receiverRegistered) unregisterReceiver(systemReceiver)
        if (displayRegistered) displays.unregisterDisplayListener(displayListener)
        clearSurfaces()
        stopForeground(STOP_FOREGROUND_REMOVE)
        TestState.session(Session())
        TestState.record("Phiên thử", Evidence.INFO, "Đã dừng và thu hồi bề mặt hiển thị của phiên.")
        super.onDestroy()
    }

    companion object {
        const val WATCH = -1
        private const val EXTRA_DELAY = "delay_seconds"

        fun start(context: Context, seconds: Int) {
            try {
                context.startForegroundService(Intent(context, TestService::class.java).putExtra(EXTRA_DELAY, seconds))
            } catch (error: Exception) {
                TestState.failure("Phiên thử", "Context.startForegroundService", error)
            }
        }

        fun stop(context: Context, clearAll: Boolean) {
            context.stopService(Intent(context, TestService::class.java))
            if (clearAll) {
                val manager = context.getSystemService(NotificationManager::class.java)
                manager.cancel(ChargingNotifications.DISPLAY_ID)
                manager.cancel(ChargingNotifications.CONTROL_ID)
                TestState.record("Thông báo", Evidence.API_OK, "Đã xóa thông báo của phiên đo sạc.")
            }
        }
    }
}

class StopTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = TestService.stop(context, clearAll = false)
}
