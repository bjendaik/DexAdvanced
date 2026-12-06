package com.dexadvanced.phonemirror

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
import androidx.core.app.NotificationCompat
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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
        if (intent?.action == ACTION_STOP || !isEnabled(this)) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEX_ALWAYS_SCREEN_OFF, false)
                .apply()
            _status.value = DexScreenOffUiState(enabled = false, running = false)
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
        monitorJob?.cancel()
        runCatching { shizukuObserver?.close() }
        runCatching { displayManager.unregisterDisplayListener(this) }
        client.releaseRef()
        val enabledNow = isEnabled(this)
        _status.value = DexScreenOffUiState(enabled = enabledNow, running = false)
        super.onDestroy()
        scope.cancel()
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
                error = getString(R.string.pm_shizuku_not_ready),
            )
            return
        }
        runCatching {
            val info = client.getPhoneDisplayInfo()
            if (!info.dexAlwaysScreenOff) {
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
            _status.value = DexScreenOffUiState(
                enabled = true,
                running = true,
                error = err.localizedMessage ?: err.javaClass.simpleName,
            )
        }
    }

    private fun ensureForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.pm_dex_screen_off_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?.putExtra("com.nhb.sda.OPEN_DISPLAY", true)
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
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_pm_power)
            .setContentTitle(getString(R.string.pm_dex_screen_off_title))
            .setContentText(getString(R.string.pm_dex_screen_off_notif_body))
            .setOngoing(true)
            .setSilent(true)
            .apply { if (contentPi != null) setContentIntent(contentPi) }
            .addAction(
                R.drawable.ic_pm_power,
                getString(R.string.pm_dex_screen_off_turn_on),
                stopPi,
            )
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    companion object {
        private const val PREFS_NAME = "phonemirror_prefs"
        private const val KEY_DEX_ALWAYS_SCREEN_OFF = "dex_always_screen_off"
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
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_DEX_ALWAYS_SCREEN_OFF, enabled)
                .apply()
            if (!enabled) {
                _status.value = DexScreenOffUiState(enabled = false, running = false)
            } else {
                _status.value = _status.value.copy(enabled = true)
            }
            sync(appCtx)
        }

        fun sync(context: Context) {
            val appCtx = context.applicationContext
            val enabled = isEnabled(appCtx)
            if (enabled) {
                _status.value = _status.value.copy(enabled = true)
                val intent = Intent(appCtx, DexScreenOffService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            } else {
                _status.value = DexScreenOffUiState(enabled = false, running = false)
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
                appCtx.stopService(Intent(appCtx, DexScreenOffService::class.java))
            }
        }
    }
}
