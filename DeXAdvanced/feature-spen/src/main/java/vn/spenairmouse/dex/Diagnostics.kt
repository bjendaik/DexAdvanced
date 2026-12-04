package vn.spenairmouse.dex

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display

internal object SessionState {
    var backend = "Chưa tạo chuột hệ thống"
    var pen = "Chưa kết nối S Pen"
    var routing = "Chưa có chuột để định tuyến"
    var watchingPen = false
    var autoPenStatus = "Chưa bật theo dõi khe S Pen."
    var running = false
    var mouseId: Int? = null
    var pointerScale = 1f
    var scroll = false
    var dragging = false
    var calibrating = false
    var calibration = "Chưa hiệu chỉnh"
    var penPowerMode = PenPowerMode.ACTIVE
    var displayInches: Float? = null
    private val history = ArrayDeque<String>()
    private val visibleWindows = mutableSetOf<Activity>()

    fun visibility(window: Activity, visible: Boolean) {
        if (visible) visibleWindows.add(window) else visibleWindows.remove(window)
    }

    fun visibleActivity(): Activity? =
        visibleWindows.lastOrNull { !it.isFinishing && !it.isDestroyed }

    fun log(message: String) {
        Log.i("SpenAirMouse", message)
        synchronized(history) {
            if (history.size == 100) history.removeFirst()
            history.addLast(message)
        }
    }

    fun recentLog(): List<String> = synchronized(history) { history.toList().asReversed() }
}

internal fun Context.visibleDisplays(): List<Display> =
    getSystemService(DisplayManager::class.java).displays
        .filter { it.isValid }
        .sortedBy { it.displayId }

internal fun Context.desktopDisplay(): Display? {
    val external = visibleDisplays().filter { it.displayId != Display.DEFAULT_DISPLAY }
    return external.firstOrNull {
        it.name.contains("DeX", ignoreCase = true) || it.name.contains("desktop", ignoreCase = true)
    } ?: external.filter { it.flags and Display.FLAG_PRESENTATION != 0 }.singleOrNull()
}
