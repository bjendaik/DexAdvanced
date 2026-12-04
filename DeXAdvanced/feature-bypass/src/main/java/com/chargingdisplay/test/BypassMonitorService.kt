package com.chargingdisplay.test

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.UserHandle
import com.chargingdisplay.display.ChargingWidget
import com.chargingdisplay.display.Evidence
import com.chargingdisplay.display.R as DisplayResources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus

class BypassMonitorService : Service() {
    private val feature get() = ChargingFeature.from(this)
    private val control get() = feature.bypassControl
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var armed = false
    private var wiredSession = false
    private var threshold = BatteryProtectionLease.LIMITS.first
    private var shizukuObservation: AutoCloseable? = null
    private var registered = false
    private var restoreBeforeRequest = true
    private var cableReport: ProtectionReport? = null
    private var finished: ProtectionReport? = null

    private val batteryEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!BypassBattery.from(intent).wired) restoreBeforeRequest = true
            changes.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        scope.launch { for (signal in changes) reconcile() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedLimit = intent?.takeIf { it.action == START }?.getIntExtra(THRESHOLD, 0)
            ?.takeIf { it in BatteryProtectionLease.LIMITS }
        armed = requestedLimit != null
        wiredSession = armed && intent?.getBooleanExtra(WIRED_SESSION, false) == true
        if (requestedLimit != null) threshold = requestedLimit
        try {
            if (!registered) {
                startMonitoring()
                val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(batteryEvents, filter, RECEIVER_NOT_EXPORTED)
                else registerReceiver(batteryEvents, filter)
                registered = true
                shizukuObservation = ShizukuAccess.observe { status ->
                    if (status != ShizukuStatus.READY) restoreBeforeRequest = true
                    changes.trySend(Unit)
                }
                scope.launch { feature.wiredDisplay.collect { changes.trySend(Unit) } }
            }
            changes.trySend(Unit)
        } catch (error: Exception) {
            TestState.record("Bảo vệ pin", Evidence.ERROR, "Khởi chạy phiên sạc · ${error.message.orEmpty()}")
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun reconcile() {
        if (finished != null) return
        val initialBattery = BypassBattery.read(this)
        if (wiredSessionEnded(wiredSession, feature.wiredDisplay.value)) armed = false
        if (!armed) {
            val detail = if (wiredSession) "Màn hình đã ngắt. Đang khôi phục cài đặt sạc…" else "Đang dừng và hoàn nguyên…"
            control.publish(true, true, ProtectionReport(Evidence.INFO, detail))
            finished = control.restore()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        var battery = initialBattery
        if (restoreBeforeRequest || !battery.wired) {
            restoreBeforeRequest = false
            cableReport = null
            if (control.restorePending) {
                val report = control.restore()
                control.publish(true, false, report, battery.summary())
                if (control.restorePending) {
                    restoreBeforeRequest = true
                    return
                }
                battery = BypassBattery.read(this)
            }
        }
        if (!armed) return // A stop event will perform the final restore.

        val report = when {
            !battery.wired -> ProtectionReport(Evidence.INFO, "Đang chờ cắm cáp sạc USB.")
            ShizukuAccess.status() != ShizukuStatus.READY -> ProtectionReport(Evidence.UNVERIFIED,
                "Shizuku đang ngắt. Kiểm tra trong Cài đặt → Shizuku.")
            wiredSession && feature.wiredDisplay.value != true -> ProtectionReport(Evidence.UNVERIFIED,
                "Chưa xác định được kết nối màn hình có dây.")
            else -> cableReport ?: control.request(threshold) {
                armed && !restoreBeforeRequest && BypassBattery.read(this).wired &&
                    (!wiredSession || feature.wiredDisplay.value == true)
            }.also { cableReport = it }
        }
        control.publish(true, false, report, BypassBattery.read(this).summary())
    }

    private fun startMonitoring() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Bảo vệ pin", NotificationManager.IMPORTANCE_LOW))
        val launch = ChargingWidget.openPanel(this, NOTIFICATION_ID)
        val stop = PendingIntent.getService(this, 0, Intent(this, BypassMonitorService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(DisplayResources.drawable.ic_test_notification)
            .setContentTitle("Bảo vệ pin")
            .setContentText(if (armed) "Giới hạn $threshold% · Hoàn nguyên khi rút cáp." else "Đang hoàn nguyên cấu hình sạc.")
            .setContentIntent(launch)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Dừng và hoàn nguyên", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else startForeground(NOTIFICATION_ID, notification)
    }

    override fun onDestroy() {
        armed = false
        changes.close()
        scope.cancel()
        if (registered) {
            unregisterReceiver(batteryEvents)
            shizukuObservation?.close()
        }
        val owner = control
        val outcome = finished
        if (outcome != null) owner.publish(false, false, outcome)
        else {
            // If Android stops the service but the process remains alive, attempt the same rollback.
            owner.publish(true, true, ProtectionReport(Evidence.INFO, "Phiên đã dừng. Đang kiểm tra hoàn nguyên…"))
            CoroutineScope(Dispatchers.Main.immediate).launch {
                owner.publish(false, false, owner.restore())
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "usb-bypass-monitor"
        private const val NOTIFICATION_ID = 212
        private const val START = "com.chargingdisplay.test.START_BATTERY_PROTECTION"
        private const val STOP = "com.chargingdisplay.test.STOP_USB_BYPASS"
        private const val THRESHOLD = "bypass_threshold"
        private const val WIRED_SESSION = "wired_display_session"

        internal fun wiredSessionEnded(wiredSession: Boolean, connected: Boolean?) =
            wiredSession && connected == false

        internal fun isSupportedDevice(): Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true) &&
            Process.myUserHandle() == UserHandle.getUserHandleForUid(0)

        internal fun change(context: Activity, limit: Int?, wiredSession: Boolean = false) {
            val control = ChargingFeature.from(context).bypassControl
            val enable = limit != null
            val intent = Intent(context, BypassMonitorService::class.java).setAction(if (enable) START else STOP)
            if (limit != null) intent.putExtra(THRESHOLD, limit).putExtra(WIRED_SESSION, wiredSession)
            val status = control.state.value
            if (status.stopping) return
            val running = status.running
            if (enable && (running || control.restorePending)) return
            if (!running) {
                if (!isSupportedDevice()) {
                    control.publish(false, false, ProtectionReport(Evidence.UNSUPPORTED,
                        "Phép thử dành cho tài khoản Android chính trên thiết bị Samsung."))
                    return
                }
                if (ShizukuChecks.status() != 2000) {
                    control.publish(false, false, ProtectionReport(Evidence.DENIED,
                        "Kiểm tra quyền và trạng thái ADB shell trong Cài đặt → Shizuku."))
                    return
                }
            }
            try {
                if (running) context.startService(intent) else context.startForegroundService(intent)
                val detail = if (limit != null) "Đang bật Bảo vệ pin ở $limit%…" else "Đang dừng và hoàn nguyên…"
                control.publish(true, !enable, ProtectionReport(Evidence.INFO, detail), requestedLimit = limit ?: status.requestedLimit)
            } catch (error: Exception) {
                control.publish(running, false, ProtectionReport(Evidence.ERROR, error.message.orEmpty()))
            }
        }
    }
}
