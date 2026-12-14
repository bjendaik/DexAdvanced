package com.chargingdisplay.display

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi
import com.chargingdisplay.data.BatteryCurrentMethod
import com.chargingdisplay.data.ChargingSample

class ChargingNotifications(
    private val context: Context,
    private val log: DisplayLog,
) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private var activeChannel: String? = null
    private var lastPromotion: String? = null
    private var lastBlocked: String? = null
    private var lastNotice: Notice? = null

    private data class Notice(val channel: String, val title: String, val detail: String, val route: String)

    fun createChannels(includeTest: Boolean) {
        val channels = mutableListOf(
            silentChannel(CHANNEL_CONTROL, context.getString(R.string.charging_channel_control), NotificationManager.IMPORTANCE_LOW),
            silentChannel(CHANNEL_DEVICE, context.getString(R.string.charging_channel_device), NotificationManager.IMPORTANCE_LOW),
            silentChannel(CHANNEL_DEVICE_LIVE, context.getString(R.string.charging_channel_live), NotificationManager.IMPORTANCE_LOW),
        )
        if (includeTest) {
            channels.add(silentChannel(CHANNEL_TEST, context.getString(R.string.charging_channel_test), NotificationManager.IMPORTANCE_LOW))
            channels.add(silentChannel(CHANNEL_LIVE, context.getString(R.string.charging_channel_test_live), NotificationManager.IMPORTANCE_LOW))
        }
        manager.createNotificationChannels(channels)
    }

    fun control(open: PendingIntent, stop: PendingIntent): Notification =
        base(CHANNEL_CONTROL, open, stop)
            .setContentTitle(context.getString(R.string.charging_channel_control))
            .setContentText(context.getString(R.string.charging_monitoring))
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()

    fun publish(
        sample: ChargingSample,
        open: PendingIntent,
        stop: PendingIntent,
        live: Boolean,
        route: String,
    ) {
        val isLive = live && Build.VERSION.SDK_INT >= 36
        val channel = when {
            sample.isTest && isLive -> CHANNEL_LIVE
            sample.isTest -> CHANNEL_TEST
            isLive -> CHANNEL_DEVICE_LIVE
            else -> CHANNEL_DEVICE
        }
        if (!canPost(context) || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) {
            hide()
            val reason = "Quyền POST_NOTIFICATIONS hoặc kênh $channel đang tắt"
            if (lastBlocked != reason) log.record("Thông báo · $route", Evidence.DENIED, reason)
            lastBlocked = reason
            return
        }
        lastBlocked = null
        val notice = Notice(channel, sample.title, sample.displayDetails, route)
        if (!sample.isTest && notice == lastNotice) return
        try {
            if (activeChannel != null && activeChannel != channel) hide()
            val builder = base(channel, open, stop)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentTitle(sample.title)
                .setContentText(sample.displayDetails)
                .setStyle(Notification.BigTextStyle().bigText(sample.displayDetails))
                .setSubText(if (sample.isTest) context.getString(R.string.charging_test_data) else null)
            if (isLive && Build.VERSION.SDK_INT >= 36) configureLive(builder, sample)
            val notification = builder.build()
            manager.notify(DISPLAY_ID, notification)
            activeChannel = channel
            lastNotice = notice
            log.record("Thông báo · $route", Evidence.SENT, "notify(id=$DISPLAY_ID) · ${sample.sourceLabel} · ${sample.wattText} · VISIBILITY_PUBLIC")
            if (live) logPromotion(notification)
        } catch (error: Exception) {
            log.failure("Thông báo · $route", "NotificationManager.notify", error)
        }
    }

    fun hide() {
        if (activeChannel == null) return
        manager.cancel(DISPLAY_ID)
        activeChannel = null
        lastPromotion = null
        lastNotice = null
    }

    @RequiresApi(36)
    private fun configureLive(builder: Notification.Builder, sample: ChargingSample) {
        val explicitlyRequested = runCatching {
            Notification.Builder::class.java
                .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                .invoke(builder, true)
        }.isSuccess
        // Android 16's initial public API promotes eligible colorized ongoing notifications.
        if (!explicitlyRequested) builder.setColorized(true)
        sample.watts?.let {
            val marker = if (sample.batteryElectrical?.currentMethod == BatteryCurrentMethod.INSTANT_ASSUMED_MA) "~" else ""
            val title = context.getString(if (sample.isTest) R.string.charging_test_data else R.string.charging_short_battery)
            builder.setShortCriticalText("$title $marker${sample.wattText}")
        }
        sample.batteryPercent?.let { percent ->
            builder.setStyle(Notification.ProgressStyle()
                .setProgressSegments(listOf(Notification.ProgressStyle.Segment(100)))
                .setProgress(percent))
        }
    }

    private fun logPromotion(notification: Notification) {
        val detail = if (Build.VERSION.SDK_INT < 36) {
            "Live Updates cần API 36 trở lên. Đã dùng thông báo thường."
        } else {
            val actual = manager.activeNotifications.firstOrNull { it.id == DISPLAY_ID }?.notification
            val promoted = actual?.let { (it.flags and Notification.FLAG_PROMOTED_ONGOING) != 0 }
            "canPostPromotedNotifications=${manager.canPostPromotedNotifications()} · " +
                "hasPromotableCharacteristics=${notification.hasPromotableCharacteristics()} · " +
                "FLAG_PROMOTED_ONGOING=${promoted ?: "chưa đọc được"}"
        }
        if (lastPromotion == detail) return
        lastPromotion = detail
        log.record("A · Live Updates", if (Build.VERSION.SDK_INT < 36) Evidence.UNSUPPORTED else Evidence.API_OK, detail)
    }

    private fun base(channel: String, open: PendingIntent, stop: PendingIntent): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_test_notification)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setGroup("charging-test-silent-$channel")
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.charging_stop), stop).build())

    private fun silentChannel(id: String, name: String, importance: Int) =
        NotificationChannel(id, name, importance).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }

    companion object {
        const val CONTROL_ID = 210
        const val DISPLAY_ID = 211
        private const val CHANNEL_CONTROL = "charging-control"
        private const val CHANNEL_TEST = "charging-test"
        private const val CHANNEL_LIVE = "charging-live-test"
        private const val CHANNEL_DEVICE = "charging-device"
        private const val CHANNEL_DEVICE_LIVE = "charging-device-live"

        fun canPost(context: Context): Boolean =
            (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
                context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    }
}
