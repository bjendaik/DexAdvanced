package com.dexadvanced.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object PhoneScreenRecovery : RecoveryRegistry.Provider {
    private const val PREFS = "lab_phone_screen_recovery"
    private const val LEGACY_PENDING = "screen_off_owned"
    private const val MIRROR_PENDING = "mirror_screen_off_owned"
    private const val SHARED_PENDING = "shared_screen_off_owned"

    fun register() {
        CoreServices.recovery().register(this)
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun claim(context: Context, mirror: Boolean) {
        check(prefs(context).edit().putBoolean(if (mirror) MIRROR_PENDING else SHARED_PENDING, true)
            .commit()) { "Could not persist phone screen recovery state" }
    }

    internal fun record(context: Context, mirror: Boolean, shared: Boolean) {
        check(prefs(context).edit().remove(LEGACY_PENDING).putBoolean(MIRROR_PENDING, mirror)
            .putBoolean(SHARED_PENDING, shared).commit()) { "Could not persist phone screen recovery state" }
    }

    internal fun isMirrorPending(context: Context): Boolean = prefs(context).let {
        it.getBoolean(MIRROR_PENDING, false) || it.getBoolean(LEGACY_PENDING, false)
    }

    fun isPending(context: Context): Boolean =
        isMirrorPending(context) || prefs(context).getBoolean(SHARED_PENDING, false)

    override fun moduleId(): String = DexScreenOffService.RESOURCE_OWNER

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val c = (context as? Context)?.applicationContext ?: return emptyList()
        if (!isPending(c)) return emptyList()
        val ready = ShizukuAccess.status() == ShizukuStatus.READY
        return listOf(
            RecoveryRegistry.Item(
                "phonemirror.screen_off",
                moduleId(),
                "Phone Physical Screen Power",
                "Phone screen power-off session did not record clean restoration.",
                true,
                ready,
                false,
                "Press the phone power button twice or reconnect Shizuku to restore normal screen power.",
            )
        )
    }

    override fun recover(context: Any?): String {
        val c = (context as? Context)?.applicationContext ?: error("Android Context required")
        if (!isPending(c)) return "No pending phone screen recovery."
        check(ShizukuAccess.status() == ShizukuStatus.READY) { "Shizuku ADB shell (UID 2000) is not ready." }
        val args = ShizukuAccess.service(ComponentName(c, PhoneScreenRecoveryService::class.java), "lab_phone_recovery", 2)
        val latch = CountDownLatch(1)
        var binderRef: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                binderRef = binder
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                latch.countDown()
            }
        }
        return try {
            ShizukuAccess.bind(args, connection)
            check(latch.await(6, TimeUnit.SECONDS)) { "Timed out connecting to PhoneScreenRecoveryService." }
            val svc = IPhoneScreenRecovery.Stub.asInterface(checkNotNull(binderRef))
            val ok = svc.restoreDefaultDisplayPower()
            check(ok) { "Could not restore default display power token." }
            record(c, mirror = false, shared = false)
            "Restored phone display power mode to normal."
        } finally {
            runCatching { ShizukuAccess.unbind(args, connection) }
        }
    }
}
