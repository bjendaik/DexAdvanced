package com.dexadvanced.cursorfx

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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * DEV.8 Application-scoped Background Runtime Foreground Service for CursorFX.
 *
 * Completely decouples CursorFX runtime lifecycle (overlay renderer, sampler thread,
 * OverlayVisibilityMonitor, Hybrid State Machine, Shizuku session + lease watchdog,
 * Samsung DeX DisplayListener, Shizuku status observer, and Samsung pointer size observer)
 * from `MainActivity` / Compose UI lifecycle:
 * - Closing DexAdvanced with X, minimizing, switching apps, or Activity recreation NEVER stops
 *   or resets the active CursorFX session.
 * - Reopening DexAdvanced simply re-attaches the UI to the live running session with zero
 *   duplicate renderers or cache rebuilds.
 * - Handles DeX disconnect/reconnect and Samsung pointer size changes even while DexAdvanced UI is closed.
 * - Stops cleanly on explicit user disable, Restore Samsung Cursor, or real module teardown.
 */
class CursorFxRuntimeService : Service(), DisplayManager.DisplayListener {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var displayManager: DisplayManager? = null
    private var shizukuObserver: AutoCloseable? = null
    @Volatile private var lastObservedDexDisplayId: Int = -1

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _running.value = true
        val app = applicationContext
        CursorFxController.ensureInitialized(app)
        CursorFxController.startSamsungSizeObserver(app)
        lastObservedDexDisplayId = CursorFxController.detectActiveDexDisplayId(app)

        displayManager = getSystemService(DisplayManager::class.java)?.also { dm ->
            runCatching { dm.registerDisplayListener(this, mainHandler) }
        }
        shizukuObserver = ShizukuAccess.observe { status ->
            serviceScope.launch {
                handleShizukuStatus(app, status)
            }
        }
        ensureForegroundNotification(app)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext
        if (CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        ensureForegroundNotification(app)

        if (intent?.action == ACTION_RESTORE_AND_STOP) {
            serviceScope.launch {
                CursorFxController.restoreSamsungCursor(
                    context = app,
                    reason = "notification_restore",
                    forceRestore = true,
                    disablePersistent = true,
                )
                stopSelf()
            }
            return START_NOT_STICKY
        }

        // Idempotent refresh: never recreates a healthy active session or duplicate renderer!
        lastObservedDexDisplayId = CursorFxController.detectActiveDexDisplayId(app)
        return START_STICKY
    }

    override fun onDisplayAdded(displayId: Int) = onDisplaysReconciled()

    override fun onDisplayRemoved(displayId: Int) = onDisplaysReconciled()

    override fun onDisplayChanged(displayId: Int) = onDisplaysReconciled()

    private fun onDisplaysReconciled() {
        val app = applicationContext
        val previous = lastObservedDexDisplayId
        val allEligible = CursorFxController.detectAllEligibleDexDisplayIds(app)
        val current = allEligible.firstOrNull() ?: -1
        if (current == previous) return
        lastObservedDexDisplayId = current

        serviceScope.launch {
            if (allEligible.isEmpty() && previous > 0) {
                CursorFxController.onDexDisconnected(app)
                // If user disabled auto-apply on DeX connect, no reason to keep background service alive while DeX is gone.
                val settings = CursorFxController.uiState.value.settings
                if (!settings.autoApplyOnDexConnect && !settings.enabled) {
                    stopSelf()
                }
            } else if (allEligible.isNotEmpty()) {
                // If CursorFX is already healthy on a still-present DeX display (e.g. after multi-display handoff),
                // do NOT tear down or restart it when another display connects or disconnects!
                if (CursorFxController.isActiveSessionDisplayStillPresent(app)) {
                    return@launch
                }
                if (ShizukuAccess.status() == ShizukuStatus.READY) {
                    CursorFxController.onDexConnected(app, current)
                }
            }
        }
    }

    private suspend fun handleShizukuStatus(app: Context, status: ShizukuStatus) {
        if (status != ShizukuStatus.READY) {
            CursorFxController.onShizukuLost(app)
            return
        }
        val dexId = CursorFxController.detectActiveDexDisplayId(app)
        lastObservedDexDisplayId = dexId
        if (!CursorFxController.isRuntimeSessionHealthy()) {
            CursorFxController.reconcilePendingRestoreIfNeeded(app, "runtime_shizuku_reconnected")
            if (dexId > 0) {
                CursorFxController.onDexConnected(app, dexId)
            }
        }
    }

    override fun onDestroy() {
        _running.value = false
        displayManager?.let { dm -> runCatching { dm.unregisterDisplayListener(this) } }
        displayManager = null
        runCatching { shizukuObserver?.close() }
        shizukuObserver = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureForegroundNotification(app: Context) {
        val nm = app.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.cfx_runtime_notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        val openIntent = app.packageManager.getLaunchIntentForPackage(app.packageName)?.let { launch ->
            PendingIntent.getActivity(
                app,
                42081,
                launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val restoreIntent = PendingIntent.getService(
            app,
            42082,
            Intent(app, CursorFxRuntimeService::class.java).setAction(ACTION_RESTORE_AND_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(app, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(app)
        }
        val notif = builder
            .setSmallIcon(R.drawable.ic_cursor_fx)
            .setContentTitle(getString(R.string.cfx_runtime_notif_title))
            .setContentText(getString(R.string.cfx_runtime_notif_body))
            .setOngoing(true)
            .apply {
                if (openIntent != null) setContentIntent(openIntent)
                addAction(
                    Notification.Action.Builder(
                        null,
                        getString(R.string.cfx_btn_restore),
                        restoreIntent,
                    ).build(),
                )
            }
            .build()

        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "cursorfx_runtime"
        private const val NOTIF_ID = 4208
        private const val ACTION_KEEP_ALIVE = "com.dexadvanced.cursorfx.RUNTIME_KEEP_ALIVE"
        private const val ACTION_RESTORE_AND_STOP = "com.dexadvanced.cursorfx.RUNTIME_RESTORE_STOP"

        private val _running = MutableStateFlow(false)
        val runningFlow: StateFlow<Boolean> = _running

        fun isRunning(): Boolean = _running.value

        fun ensureRunning(context: Context) {
            val app = context.applicationContext ?: context
            if (CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID)) return
            val intent = Intent(app, CursorFxRuntimeService::class.java).setAction(ACTION_KEEP_ALIVE)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext ?: context
            runCatching {
                app.stopService(Intent(app, CursorFxRuntimeService::class.java))
            }
        }
    }
}
