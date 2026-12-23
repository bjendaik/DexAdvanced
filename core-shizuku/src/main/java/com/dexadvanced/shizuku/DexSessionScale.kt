package com.dexadvanced.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.ResourceCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The Base owns the journal and daemon independently of which feature presents the settings. */
object DexSessionScale {
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private const val TAG = "LabDexSessionScale"
    private const val OWNER = "core.dex_session"
    // Display Control is the only producer of both the RC4 journal and new logical DeX scale records.
    const val ORIGIN_MODULE = "displaycontrol"
    private val scale = setOf(ResourceCatalog.DISPLAY_EXTERNAL_SCALE)

    private fun prefs(context: Context) = context.getSharedPreferences("lab_dex_session", Context.MODE_PRIVATE)

    @JvmStatic
    fun pending(context: Context): Boolean = prefs(context).getBoolean("scale_owned", false)

    fun monitor(context: Context) {
        val app = context.applicationContext
        if (pending(app)) claim()
        ShizukuAccess.observe { if (it == ShizukuStatus.READY) resume(app) }
        resume(app)
    }

    fun resume(context: Context) {
        if (!pending(context) || ShizukuAccess.status() != ShizukuStatus.READY) return
        background.launch {
            runCatching { verify(context) }.onFailure {
                DiagnosticLog.record(context, "core", "dex.scale-recovery", it, coroutine = "DexSessionScale.resume")
            }
        }
    }

    @JvmStatic
    fun apply(context: Context, displayId: Int, expectedDisplay: String, width: Int, height: Int, density: Int): Bundle? {
        if (!"samsung".equals(android.os.Build.MANUFACTURER, ignoreCase = true)) return null
        return synchronized(lock) {
            check(!CoreServices.packageChange().isPreparingFor(ORIGIN_MODULE))
            withService(context) { api, binder ->
                // Persist before the shell can mutate Android, including if the app is replaced mid-call.
                rememberJournal(context, true)
                val result = api.applyScale(displayId, expectedDisplay, width, height, density, binder)
                rememberJournal(context, api.reconcile(binder, false))
                result.takeIf { it.getBoolean("handled") }
            }
        }
    }

    fun verify(context: Context) = synchronized(lock) {
        if (pending(context)) {
            withService(context) { api, binder -> rememberJournal(context, api.reconcile(binder, false)) }
        }
    }

    fun restore(context: Context): Boolean = restore(context, false)

    fun restoreForRemoval(context: Context): Boolean = restore(context, true)

    /** Restores if the display is connected; otherwise discards the stale scale.json record. */
    @JvmStatic
    fun discardDisconnected(context: Context): Boolean = synchronized(lock) {
        if (!pending(context)) return@synchronized true
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@synchronized false
        withService(context, stopWhen = { cleared: Boolean -> cleared }) { api, binder ->
            val remains = api.discardDisconnected(binder)
            rememberJournal(context, remains)
            !remains
        }
    }

    /** Returns true when a durable legacy scale.json journal exists and Base can recover it later. */
    fun canDeferForRemoval(context: Context): Boolean = synchronized(lock) {
        if (!pending(context)) return@synchronized true
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@synchronized true
        runCatching {
            withService(context) { api, binder ->
                val remains = api.reconcile(binder, false)
                rememberJournal(context, remains)
                true
            }
        }.getOrDefault(false)
    }

    private fun restore(context: Context, stopDaemon: Boolean): Boolean = synchronized(lock) {
        if (!pending(context)) return@synchronized true
        withService(context, stopWhen = { restored: Boolean -> stopDaemon && restored }) { api, binder ->
            val remains = api.reconcile(binder, true)
            rememberJournal(context, remains)
            !remains
        }
    }

    private fun rememberJournal(context: Context, pending: Boolean) {
        if (pending) claim()
        check(prefs(context).edit().putBoolean("scale_owned", pending).commit())
        if (!pending) CoreServices.resources().releaseSpecific(OWNER, scale)
    }

    private fun claim() {
        val conflict = CoreServices.resources().acquire(OWNER, scale)
        check(conflict == null) { requireNotNull(conflict) }
    }

    private fun <T> withService(
        context: Context,
        stopWhen: (T) -> Boolean = { false },
        work: (IDexSessionScale, IBinder) -> T,
    ): T {
        check(ShizukuAccess.status() == ShizukuStatus.READY)
        val app = context.applicationContext
        val latch = CountDownLatch(1)
        var service: IBinder? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = binder
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) {
                latch.countDown()
            }
        }
        val args = ShizukuAccess.service(ComponentName(app, DexSessionScaleService::class.java), "lab_dex_session", 1, true)
        ShizukuAccess.bind(args, connection)
        var stop = false
        try {
            check(latch.await(5, TimeUnit.SECONDS)) { "DeX session recovery service did not connect" }
            return work(IDexSessionScale.Stub.asInterface(checkNotNull(service)), checkNotNull(ShizukuAccess.binder()))
                .also { stop = stopWhen(it) }
        } finally {
            // The shell daemon retains its watchdog even when the app or the Display Control split goes away.
            if (stop) runCatching { ShizukuAccess.unbind(args, connection) }
            else runCatching { Shizuku.unbindUserService(args, connection, false) }
        }
    }
}
