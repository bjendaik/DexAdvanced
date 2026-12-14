package com.dexadvanced.phonemirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.PhoneScreenRecovery
import com.dexadvanced.shizuku.R
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

data class DexScreenOffUiState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val dexConnected: Boolean = false,
    val physicalScreenOff: Boolean = false,
    val biometricWake: Boolean = false,
    val error: String = "",
)

/**
 * Foreground service that keeps Shizuku PhoneMirrorShellService alive while the user's
 * "Always turn off phone screen on DeX" switch is enabled, regardless of whether PhoneMirror
 * itself is running.
 */
class DexScreenOffService : Service(), DisplayManager.DisplayListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var client: PhoneMirrorClient
    private lateinit var displayManager: DisplayManager
    private var monitorJob: Job? = null
    private var shizukuObserver: AutoCloseable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _status.value = _status.value.copy(running = true)
        client = PhoneMirrorClient.shared(this).apply { acquire() }
        displayManager = getSystemService(DisplayManager::class.java)
        displayManager.registerDisplayListener(this, null)
        ensureForeground()
        shizukuObserver = ShizukuAccess.observe {
            if (it == ShizukuStatus.READY) {
                triggerImmediateSync()
            }
        }
        startMonitorLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (CoreServices.packageChange().isPreparingFor(RESOURCE_OWNER) || isPausedAfterRemoval(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP || !isEnabled(this)) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEX_ALWAYS_SCREEN_OFF, false)
                .apply()
            _status.value = _status.value.copy(enabled = false)
            val disableClient = PhoneMirrorClient.shared(this)
            scope.launch {
                runCatching { disableClient.setDexAlwaysScreenOff(false) }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        triggerImmediateSync()
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { shizukuObserver?.close() }
        runCatching { displayManager.unregisterDisplayListener(this) }
        client.releaseRef()
        val enabledNow = isEnabled(this)
        _status.value = DexScreenOffUiState(enabled = enabledNow, running = false)
        super.onDestroy()
    }

    override fun onDisplayAdded(displayId: Int) = triggerImmediateSync()
    override fun onDisplayRemoved(displayId: Int) = triggerImmediateSync()
    override fun onDisplayChanged(displayId: Int) {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) triggerImmediateSync()
    }

    private fun startMonitorLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            while (isActive) {
                syncOnce()
                delay(1_200L)
            }
        }
    }

    private fun triggerImmediateSync() {
        scope.launch { syncOnce() }
    }

    private suspend fun syncOnce() {
        if (CoreServices.packageChange().isPreparingFor(RESOURCE_OWNER) || isPausedAfterRemoval(this)) return
        val enabledNow = isEnabled(this)
        if (!enabledNow) {
            runCatching { client.setDexAlwaysScreenOff(false) }
            stopSelf()
            return
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            _status.value = DexScreenOffUiState(
                enabled = true,
                running = true,
                error = ShizukuAccess.status().getLabel(this),
            )
            return
        }
        runCatching {
            val info = client.getPhoneDisplayInfo()
            if (!info.dexAlwaysScreenOff && info.dexDisplayId > 0 && isEnabled(this)) {
                val res = client.setDexAlwaysScreenOff(true)
                _status.value = DexScreenOffUiState(
                    enabled = true,
                    running = true,
                    dexConnected = res.getBoolean("hasDexDisplay", info.dexDisplayId > 0),
                    physicalScreenOff = res.getBoolean("active", info.physicalScreenOff),
                    biometricWake = res.getBoolean("biometricScreenOn", info.biometricScreenOn),
                    error = res.getString("error", ""),
                )
            } else {
                _status.value = DexScreenOffUiState(
                    enabled = true,
                    running = true,
                    dexConnected = info.dexDisplayId > 0,
                    physicalScreenOff = info.physicalScreenOff,
                    biometricWake = info.biometricScreenOn,
                    error = "",
                )
            }
        }.onFailure { err ->
            currentCoroutineContext().ensureActive()
            _status.value = DexScreenOffUiState(
                enabled = true,
                running = true,
                error = err.localizedMessage ?: err.javaClass.simpleName,
            )
        }
    }

    private fun ensureForeground() {
        val strings = com.dexadvanced.notifications.AppLocales.localizedContext(this)
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                strings.getString(R.string.core_dex_screen_off_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?.putExtra(OPEN_SCREEN_POWER, true)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentPi = if (launchIntent != null) {
            PendingIntent.getActivity(
                this,
                NOTIF_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else null
        val stopIntent = Intent(this, DexScreenOffService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            NOTIF_ID + 1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_core_screen_power)
            .setContentTitle(strings.getString(R.string.core_dex_screen_off_title))
            .setContentText(strings.getString(R.string.core_dex_screen_off_notification))
            .setOngoing(true)
            .apply { if (contentPi != null) setContentIntent(contentPi) }
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_core_screen_power),
                strings.getString(R.string.core_dex_screen_off_stop), stopPi,
            ).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        const val OPEN_SCREEN_POWER = "com.dexadvanced.app.lab.OPEN_SCREEN_POWER"
        const val RESOURCE_OWNER = "phone-screen"
        private const val PREFS_NAME = "phonemirror_prefs"
        private const val KEY_DEX_ALWAYS_SCREEN_OFF = "dex_always_screen_off"
        private const val KEY_REMOVAL_PAUSE = "screen_power_paused_for_removal"
        private const val CHANNEL_ID = "dex_screen_off"
        private const val NOTIF_ID = 4103
        private const val ACTION_STOP = "com.dexadvanced.phonemirror.STOP_DEX_SCREEN_OFF"

        private val _status = MutableStateFlow(DexScreenOffUiState())
        val statusFlow: StateFlow<DexScreenOffUiState> = _status

        fun isEnabled(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_DEX_ALWAYS_SCREEN_OFF, false)

        fun setEnabled(context: Context, enabled: Boolean) {
            val appCtx = context.applicationContext
            if (CoreServices.packageChange().isPreparingFor(RESOURCE_OWNER)) return
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEX_ALWAYS_SCREEN_OFF, enabled)
                .remove(KEY_REMOVAL_PAUSE)
                .apply()
            _status.value = _status.value.copy(enabled = enabled)
            sync(appCtx)
        }

        fun sync(context: Context) {
            if (CoreServices.packageChange().isPreparingFor(RESOURCE_OWNER) || isPausedAfterRemoval(context)) return
            val appCtx = context.applicationContext
            val enabled = isEnabled(appCtx)
            if (enabled) {
                if (_status.value.running) return
                _status.value = _status.value.copy(enabled = true)
                val intent = Intent(appCtx, DexScreenOffService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } else {
                _status.value = _status.value.copy(enabled = false)
                if (PhoneScreenRecovery.isPending(appCtx)) {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                        val client = PhoneMirrorClient.shared(appCtx)
                        client.acquire()
                        try {
                            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                                runCatching { client.setDexAlwaysScreenOff(false) }
                            }
                        } finally {
                            client.releaseRef()
                        }
                    }
                }
                appCtx.stopService(Intent(appCtx, DexScreenOffService::class.java))
            }
        }

        suspend fun prepareForPackageChange(context: Context) {
            if (!statusFlow.value.running && !PhoneScreenRecovery.isPending(context)) return
            val client = PhoneMirrorClient.shared(context)
            client.acquire()
            try {
                context.stopService(Intent(context, DexScreenOffService::class.java))
                withTimeout(6_000) { statusFlow.first { !it.running } }
                client.restoreSharedDisplayPower()
            } finally {
                client.releaseRef()
            }
        }

        private fun isPausedAfterRemoval(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_REMOVAL_PAUSE, false)

        suspend fun prepareForRemoval(context: Context) {
            if (isEnabled(context)) {
                check(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_REMOVAL_PAUSE, true).commit())
            }
            prepareForPackageChange(context)
        }
    }
}
