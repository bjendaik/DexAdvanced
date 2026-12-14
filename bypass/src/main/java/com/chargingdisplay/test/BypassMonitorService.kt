package com.chargingdisplay.test

import android.app.Activity
import android.app.Notification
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
import com.dexadvanced.notifications.ActivityNotifications
import com.dexadvanced.notifications.AppLocales
import com.dexadvanced.notifications.ActivityNotifications.Slot
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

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
    private var leaseAcquired = false
    private val destroyed = CompletableDeferred<Unit>()

    private val batteryEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!BypassBattery.from(intent).wired) restoreBeforeRequest = true
            changes.trySend(Unit)
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        com.dexadvanced.shizuku.WiredDisplayState.start(this)
        scope.launch { for (signal in changes) reconcile() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestedLimit = intent?.takeIf { it.action == START }?.getIntExtra(THRESHOLD, 0)
            ?.takeIf { it in BatteryProtectionLease.LIMITS }
        if (requestedLimit != null && CoreServices.packageChange().isPreparingFor("bypass")) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        armed = requestedLimit != null
        wiredSession = armed && intent?.getBooleanExtra(WIRED_SESSION, false) == true
        if (requestedLimit != null) threshold = requestedLimit
        try {
            if (!leaseAcquired) {
                val conflict = CoreServices.resources().acquire("bypass", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION))
                if (conflict != null) {
                    control.publish(false, false, ProtectionReport(Evidence.DENIED, "Xung đột tài nguyên: $conflict"))
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                leaseAcquired = true
            }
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
            TestState.record(getString(R.string.charge_module_name), Evidence.ERROR, "Khởi chạy phiên sạc · ${error.message.orEmpty()}")
            releaseLeaseIfSafe()
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private suspend fun reconcile() {
        if (finished != null) return
        val strings = AppLocales.localizedContext(this)
        val initialBattery = BypassBattery.read(this)
        if (wiredSessionEnded(wiredSession, feature.wiredDisplay.value)) armed = false
        if (!armed) {
            val detail = if (wiredSession) strings.getString(R.string.charge_wired_disconnected) else strings.getString(R.string.charge_stopping)
            control.publish(true, true, ProtectionReport(Evidence.INFO, detail))
            finished = control.restore()
            ActivityNotifications.stop(this, Slot.BYPASS)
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
        if (!armed) return

        val report = when {
            !battery.wired -> ProtectionReport(Evidence.INFO, strings.getString(R.string.charge_wait_cable))
            ShizukuAccess.status() != ShizukuStatus.READY -> ProtectionReport(
                Evidence.UNVERIFIED,
                strings.getString(R.string.charge_shizuku_disconnected),
            )
            wiredSession && feature.wiredDisplay.value != true -> ProtectionReport(
                Evidence.UNVERIFIED,
                strings.getString(R.string.charge_wired_unknown),
            )
            else -> cableReport ?: control.request(threshold) {
                armed && !CoreServices.packageChange().isPreparingFor("bypass") && !restoreBeforeRequest && BypassBattery.read(this).wired &&
                    (!wiredSession || feature.wiredDisplay.value == true)
            }.also { cableReport = it }
        }
        control.publish(true, false, report, BypassBattery.read(this).summary())
    }

    private fun startMonitoring() {
        val strings = AppLocales.localizedContext(this)
        val launch = ChargingWidget.openPanel(this, NOTIFICATION_ID)
        val stop = PendingIntent.getService(
            this,
            0,
            Intent(this, BypassMonitorService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val detail = if (armed) strings.getString(R.string.charge_notification_limit, threshold)
        else strings.getString(R.string.charge_restoring_settings)
        val notification = ActivityNotifications.Entry(
            strings.getString(R.string.charge_module_name),
            detail,
            launch,
            Notification.Action.Builder(null, strings.getString(R.string.charge_restore_stop), stop).build(),
        )
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ActivityNotifications.start(this, Slot.BYPASS, notification, type)
    }

    private fun releaseLeaseIfSafe() {
        if (leaseAcquired && !control.restorePending) {
            CoreServices.resources().releaseSpecific("bypass", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION))
            leaseAcquired = false
        }
    }

    override fun onDestroy() {
        ActivityNotifications.stop(this, Slot.BYPASS)
        armed = false
        changes.close()
        scope.cancel()
        if (registered) {
            unregisterReceiver(batteryEvents)
            shizukuObservation?.close()
        }
        val owner = control
        val outcome = finished
        if (outcome != null) {
            owner.publish(false, false, outcome)
            releaseLeaseIfSafe()
        } else if (!CoreServices.packageChange().isPreparingFor("bypass")) {
            owner.publish(true, true, ProtectionReport(Evidence.INFO, getString(R.string.charge_stop_checking)))
            CoroutineScope(Dispatchers.Main.immediate).launch {
                owner.publish(false, false, owner.restore())
                releaseLeaseIfSafe()
            }
        }
        super.onDestroy()
        if (instance === this) instance = null
        destroyed.complete(Unit)
    }

    companion object {
        @Volatile private var instance: BypassMonitorService? = null
        private const val NOTIFICATION_ID = 212
        private const val START = "com.chargingdisplay.test.START_BATTERY_PROTECTION"
        private const val STOP = "com.chargingdisplay.test.STOP_USB_BYPASS"
        private const val THRESHOLD = "bypass_threshold"
        private const val WIRED_SESSION = "wired_display_session"

        internal fun wiredSessionEnded(wiredSession: Boolean, connected: Boolean?) =
            wiredSession && connected == false

        internal fun isSupportedDevice(): Boolean = Build.MANUFACTURER.equals("samsung", ignoreCase = true) &&
            Process.myUserHandle() == UserHandle.getUserHandleForUid(0)

        internal suspend fun prepareForPackageChange(context: Context) {
            val control = ChargingFeature.from(context).bypassControl
            val service = instance
            if (service == null && !control.restorePending && !control.state.value.running) return
            if (service != null) {
                context.stopService(Intent(context, BypassMonitorService::class.java))
                withTimeout(6000) { service.destroyed.await() }
            }
            val result = control.restore()
            control.publish(false, false, result)
            check(!control.restorePending) { result.detail }
            CoreServices.resources().releaseSpecific("bypass", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION))
        }

        internal fun change(context: Activity, limit: Int?, wiredSession: Boolean = false) {
            val control = ChargingFeature.from(context).bypassControl
            val enable = limit != null
            if (enable && CoreServices.packageChange().isPreparingFor("bypass")) return
            val intent = Intent(context, BypassMonitorService::class.java).setAction(if (enable) START else STOP)
            if (limit != null) intent.putExtra(THRESHOLD, limit).putExtra(WIRED_SESSION, wiredSession)
            val status = control.state.value
            if (status.stopping) return
            val running = status.running
            if (enable && (running || control.restorePending)) return
            if (!running) {
                if (!isSupportedDevice()) {
                    control.publish(
                        false,
                        false,
                        ProtectionReport(Evidence.UNSUPPORTED, context.getString(R.string.charge_device_required)),
                    )
                    return
                }
                if (ShizukuAccess.status() != ShizukuStatus.READY) {
                    control.publish(
                        false,
                        false,
                        ProtectionReport(Evidence.DENIED, context.getString(R.string.charge_check_permission)),
                    )
                    return
                }
                val conflict = CoreServices.resources().conflicts("bypass", setOf(ResourceCatalog.POWER_BATTERY_PROTECTION))
                if (conflict.isNotEmpty()) {
                    control.publish(
                        false,
                        false,
                        ProtectionReport(Evidence.DENIED, "Tài nguyên đang bị giữ: ${conflict.values.joinToString()}"),
                    )
                    return
                }
            }
            try {
                if (running) context.startService(intent) else context.startForegroundService(intent)
                val detail = if (limit != null) context.getString(R.string.charge_enabling, limit)
                else context.getString(R.string.charge_stopping)
                control.publish(
                    true,
                    !enable,
                    ProtectionReport(Evidence.INFO, detail),
                    requestedLimit = limit ?: status.requestedLimit,
                )
            } catch (error: Exception) {
                control.publish(running, false, ProtectionReport(Evidence.ERROR, error.message.orEmpty()))
            }
        }
    }
}
