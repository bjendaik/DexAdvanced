package vn.spenairmouse.dex

import android.view.Display

internal fun acceptsMouseInput(
    displayState: Int,
    isHandset: Boolean,
    deviceInteractive: Boolean,
    deviceLocked: Boolean
): Boolean = displayState == Display.STATE_ON && !deviceLocked && (!isHandset || deviceInteractive)

internal fun isDisplayDark(state: Int): Boolean =
    state == Display.STATE_OFF || state == Display.STATE_DOZE || state == Display.STATE_DOZE_SUSPEND

internal fun displayStateLabel(state: Int): String = when (state) {
    Display.STATE_ON -> "bật"
    Display.STATE_OFF -> "tắt"
    Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND -> "AOD"
    Display.STATE_ON_SUSPEND -> "tạm ngưng"
    else -> "không rõ"
}
