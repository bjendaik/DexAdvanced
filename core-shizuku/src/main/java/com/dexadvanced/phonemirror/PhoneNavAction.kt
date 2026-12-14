package com.dexadvanced.phonemirror

import android.view.KeyEvent

/** Navigation actions targeting the phone's default display. */
object PhoneNavAction {
    const val BACK = 0
    const val HOME = 1
    const val RECENTS = 2
    const val WAKE = 3
    const val POWER = 4

    fun keyCodeFor(action: Int): Int? = when (action) {
        BACK -> KeyEvent.KEYCODE_BACK
        HOME -> KeyEvent.KEYCODE_HOME
        RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
        WAKE -> KeyEvent.KEYCODE_WAKEUP
        POWER -> KeyEvent.KEYCODE_POWER
        else -> null
    }
}
