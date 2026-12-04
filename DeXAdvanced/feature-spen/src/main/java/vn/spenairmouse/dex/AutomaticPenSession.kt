package vn.spenairmouse.dex

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.WindowManager

internal const val PEN_INSERT_ACTION = "com.samsung.pen.INSERT"
internal const val PEN_INSERT_EXTRA = "penInsert"

internal fun Context.hasSpenHardware(): Boolean = packageManager.hasSystemFeature("com.sec.feature.spen_usp")

internal fun Context.hasPenPermission(): Boolean = Build.VERSION.SDK_INT < 31 ||
    checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

internal fun Context.startPenWatcher() {
    if (!hasSpenHardware() || !MouseSettings(this).autoPenSession || !hasPenPermission() || !SpenSource.packaged()) return
    try {
        startForegroundService(Intent(this, MouseSessionService::class.java).setAction(MouseSessionService.ACTION_WATCH))
    } catch (failure: Exception) {
        SessionState.autoPenStatus = "Không thể bật theo dõi khe S Pen: ${failure.message ?: failure.javaClass.simpleName}."
        SessionState.log(SessionState.autoPenStatus)
    }
}

class PenWatcherBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            context.startPenWatcher()
        }
    }
}

class PenConnectionActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val leaveForeground = Runnable { if (!isFinishing) moveTaskToBack(true) }
    private var hasResumed = false
    private var movedToExternalDisplay = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window.attributes = window.attributes.apply { alpha = 0f }
        if (MouseSessionService.instance?.attachPenHost(this, intent.getStringExtra(EXTRA_TOKEN)) != true) {
            finishAndRemoveTask()
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        if (isFinishing || closeIfOnExternalDisplay() || hasResumed) return
        hasResumed = true
        if (!main.hasCallbacks(leaveForeground)) main.postDelayed(leaveForeground, 8_000L)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isFinishing) closeIfOnExternalDisplay()
    }

    private fun closeIfOnExternalDisplay(): Boolean {
        if (display?.displayId == Display.DEFAULT_DISPLAY) return false
        movedToExternalDisplay = true
        finishAndRemoveTask()
        return true
    }

    internal fun penSubscribed() {
        main.removeCallbacks(leaveForeground)
        main.postDelayed(leaveForeground, 200L)
    }

    override fun onDestroy() {
        main.removeCallbacks(leaveForeground)
        MouseSessionService.instance?.panelDestroyed(this, allowReconnect = !movedToExternalDisplay)
        super.onDestroy()
    }

    companion object {
        internal const val EXTRA_TOKEN = "vn.spenairmouse.dex.PEN_CONNECTION_TOKEN"
    }
}
