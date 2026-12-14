package com.dexadvanced.shizuku

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent

/** Base-resident fail-safe Shizuku UserService to restore default display power if PhoneMirror split is absent. */
class PhoneScreenRecoveryService(context: Context) : IPhoneScreenRecovery.Stub() {
    private val ownerUid = context.applicationInfo.uid

    override fun restoreDefaultDisplayPower(): Boolean {
        if (Process.myUid() != 2000 || Binder.getCallingUid() != ownerUid) {
            throw SecurityException("Yêu cầu Shizuku chạy với UID ADB shell 2000.")
        }
        val identity = Binder.clearCallingIdentity()
        return try {
            val token = resolveDefaultDisplayToken() ?: return false
            val surfaceControl = Class.forName("android.view.SurfaceControl")
            val setPower = surfaceControl.getMethod("setDisplayPowerMode", IBinder::class.java, Int::class.javaPrimitiveType)
            setPower.invoke(null, token, 2) // POWER_MODE_NORMAL
            wakeDefaultDisplayIfNeeded()
            true
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun resolveDefaultDisplayToken(): IBinder? {
        runCatching {
            val method = Class.forName("android.view.DisplayControl").getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType)
            val ids = Class.forName("android.view.DisplayControl").getMethod("getPhysicalDisplayIds").invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                return method.invoke(null, ids[0]) as? IBinder
            }
        }
        return runCatching {
            val sc = Class.forName("android.view.SurfaceControl")
            val getIds = sc.getMethod("getPhysicalDisplayIds")
            val ids = getIds.invoke(null) as? LongArray
            if (ids != null && ids.isNotEmpty()) {
                sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType).invoke(null, ids[0]) as? IBinder
            } else {
                sc.getMethod("getInternalDisplayToken").invoke(null) as? IBinder
            }
        }.getOrNull()
    }

    private fun wakeDefaultDisplayIfNeeded() {
        runCatching {
            val dmg = Class.forName("android.hardware.display.DisplayManagerGlobal").getMethod("getInstance").invoke(null)!!
            val info = dmg.javaClass.getMethod("getDisplayInfo", Int::class.javaPrimitiveType).invoke(dmg, Display.DEFAULT_DISPLAY)
            val state = info?.javaClass?.getField("state")?.getInt(info) ?: Display.STATE_ON
            if (state != Display.STATE_ON) {
                val inputClass = runCatching { Class.forName("android.hardware.input.InputManagerGlobal") }
                    .getOrElse { Class.forName("android.hardware.input.InputManager") }
                val input = inputClass.getMethod("getInstance").invoke(null)!!
                val inject = input.javaClass.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType)
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_WAKEUP, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                val up = KeyEvent(now, now + 10, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_WAKEUP, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
                inject.invoke(input, down, 0)
                inject.invoke(input, up, 0)
            }
        }
    }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        if (Process.myUid() != 2000 || (caller != ownerUid && caller != 2000)) {
            throw SecurityException("Unexpected display recovery shutdown caller")
        }
        Process.killProcess(Process.myPid())
    }
}
