package com.dexadvanced.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Base-resident recovery provider for Display Control journals in /data/local/tmp/<pkg>-display-recovery.
 * Mirrors BypassRecoveryProvider so Display Control recovery survives crash, force-stop, reboot,
 * and even uninstalling the displaycontrol split APK.
 */
object DisplayRecoveryProvider : RecoveryRegistry.Provider {
    const val MODULE_ID = "displaycontrol"
    const val PREFS = "lab_display_recovery"
    const val KEY_OWNED = "owned_changes"
    const val KEY_DEFERRED = "deferred_removal"
    const val KEY_VERIFIED = "journal_verified"
    const val KEY_CORRUPTED = "journal_corrupted"
    const val KEY_SUMMARY = "pending_summary"
    const val KEY_MANUAL_HINT = "pending_manual_hint"
    const val KEY_DISCONNECTED = "pending_disconnected"

    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<Runnable>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var monitoring = false
    private var displayListener: DisplayManager.DisplayListener? = null
    private var listenerThread: HandlerThread? = null

    fun register() {
        CoreServices.recovery().register(this)
    }

    @JvmStatic
    fun addListener(listener: Runnable) {
        listeners.addIfAbsent(listener)
    }

    @JvmStatic
    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        if (listeners.isEmpty()) return
        mainHandler.post { listeners.forEach { runCatching { it.run() } } }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @JvmStatic
    fun hasLocalPending(context: Context): Boolean {
        val p = prefs(context)
        return p.getBoolean(KEY_OWNED, false)
            || p.getBoolean(KEY_DEFERRED, false)
            || p.getBoolean(KEY_CORRUPTED, false)
    }

    @JvmStatic
    fun hasCorrupted(context: Context): Boolean = prefs(context).getBoolean(KEY_CORRUPTED, false)

    @JvmStatic
    fun hasDisconnected(context: Context): Boolean = prefs(context).getBoolean(KEY_DISCONNECTED, false)

    @JvmStatic
    fun markDeferred(context: Context, verified: Boolean, summary: String = "") {
        val edit = prefs(context).edit()
            .putBoolean(KEY_OWNED, true)
            .putBoolean(KEY_DEFERRED, true)
            .putBoolean(KEY_VERIFIED, verified)
        if (summary.isNotEmpty()) edit.putString(KEY_SUMMARY, summary)
        check(edit.commit()) { "Could not persist deferred display recovery state" }
    }

    @JvmStatic
    fun clearState(context: Context) {
        check(
            prefs(context).edit()
                .putBoolean(KEY_OWNED, false)
                .remove(KEY_DEFERRED)
                .remove(KEY_VERIFIED)
                .remove(KEY_CORRUPTED)
                .remove(KEY_SUMMARY)
                .remove(KEY_MANUAL_HINT)
                .remove(KEY_DISCONNECTED)
                .commit()
        ) { "Could not clear display recovery state" }
    }

    fun monitor(context: Context) {
        val app = context.applicationContext
        synchronized(lock) {
            if (monitoring) return
            monitoring = true
        }
        ShizukuAccess.observe { if (it == ShizukuStatus.READY) resume(app) }
        registerDisplayListener(app)
        resume(app)
    }

    private fun registerDisplayListener(app: Context) {
        try {
            val dm = app.getSystemService(DisplayManager::class.java) ?: return
            val thread = HandlerThread("lab-display-recovery-watcher").apply { start() }
            val handler = Handler(thread.looper)
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) {
                    if (hasLocalPending(app)) resume(app)
                    if (DexSessionScale.pending(app)) DexSessionScale.resume(app)
                }

                override fun onDisplayChanged(displayId: Int) {
                    if (hasLocalPending(app) && prefs(app).getBoolean(KEY_DEFERRED, false)) resume(app)
                }

                override fun onDisplayRemoved(displayId: Int) {}
            }
            dm.registerDisplayListener(listener, handler)
            listenerThread = thread
            displayListener = listener
        } catch (error: RuntimeException) {
            DiagnosticLog.record(app, "core", "display.recovery-watcher", error)
        }
    }

    @JvmStatic
    fun shouldAutoRecover(context: Context): Boolean {
        val app = context.applicationContext
        return prefs(app).getBoolean(KEY_DEFERRED, false) || hasOrphanedPending(app)
    }

    @JvmStatic
    fun recoverIfAutoEligible(context: Context): Boolean {
        val app = context.applicationContext
        if (!shouldAutoRecover(app)) return false
        if (ShizukuAccess.status() != ShizukuStatus.READY) return false
        if (CoreServices.packageChange().isPreparingFor(MODULE_ID)) return false
        val hadPending = hasLocalPending(app)
        runCatching { recover(app) }.onFailure {
            DiagnosticLog.record(app, "core", "display.recovery-auto", it)
        }
        val changed = hadPending != hasLocalPending(app)
        if (changed) notifyListeners()
        return changed
    }

    @JvmStatic
    fun resume(context: Context) {
        val app = context.applicationContext
        if (!shouldAutoRecover(app)) return
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        if (CoreServices.packageChange().isPreparingFor(MODULE_ID)) return
        background.launch {
            val hadPending = hasLocalPending(app)
            runCatching { recover(app) }.onFailure {
                DiagnosticLog.record(app, "core", "display.recovery-resume", it, coroutine = "DisplayRecoveryProvider.resume")
            }
            if (hadPending != hasLocalPending(app)) notifyListeners()
        }
    }

    private fun hasOrphanedPending(context: Context): Boolean {
        if (!hasLocalPending(context)) return false
        return try {
            val splits = context.applicationInfo.splitNames
            splits == null || MODULE_ID !in splits
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun moduleId(): String = MODULE_ID

    override fun canRecoverOnPackageChange(): Boolean = true

    /**
     * Verifies durable journals with Shizuku when available, or checks the durable non-corrupted
     * marker when Shizuku is offline so removal never bypasses corrupted or unverified state.
     */
    @JvmStatic
    fun verifyAndPrepareDefer(context: Context): Boolean {
        val app = context.applicationContext
        if (hasCorrupted(app)) return false
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            return runCatching {
                val info = withShell(app) { it.inspect() }
                persistInspection(app, info, keepDeferred = true)
                val corrupted = info.getBoolean("corrupted")
                val pending = info.getBoolean("pending")
                if (corrupted) return@runCatching false
                if (!pending) {
                    clearState(app)
                    return@runCatching true
                }
                val summary = info.getString("summary", "")
                markDeferred(app, verified = true, summary = summary)
                true
            }.getOrElse { false }
        }
        if (!hasLocalPending(app)) return true
        // Shizuku is offline: allow deferring only when a durable marker already exists without corruption.
        val p = prefs(app)
        if (!p.getBoolean(KEY_OWNED, false) && !p.getBoolean(KEY_DEFERRED, false)) return true
        markDeferred(app, verified = p.getBoolean(KEY_VERIFIED, false))
        return true
    }

    override fun canDeferOnRemoval(context: Any?): Boolean {
        val c = (context as? Context)?.applicationContext ?: return false
        if (hasCorrupted(c)) return false
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            return runCatching {
                val info = withShell(c) { it.inspect() }
                persistInspection(c, info, keepDeferred = info.getBoolean("pending"))
                DisplayRecoveryPolicy.canDeferRemoval(
                    hasLocalPending(c),
                    hasCorrupted(c),
                    prefs(c).getBoolean(KEY_VERIFIED, false),
                    true,
                    true,
                    info.getBoolean("pending"),
                    info.getBoolean("corrupted"),
                )
            }.getOrDefault(false)
        }
        return DisplayRecoveryPolicy.canDeferRemoval(
            hasLocalPending(c),
            hasCorrupted(c),
            prefs(c).getBoolean(KEY_VERIFIED, false),
            false,
            false,
            false,
            false,
        )
    }

    override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
        val c = (context as? Context)?.applicationContext ?: return emptyList()
        val p = prefs(c)
        val localPending = hasLocalPending(c)
        if (!localPending && ShizukuAccess.status() != ShizukuStatus.READY) return emptyList()

        val onMainThread = Looper.myLooper() == Looper.getMainLooper()
        if (!onMainThread && ShizukuAccess.status() == ShizukuStatus.READY && localPending) {
            val shellInfo = runCatching { withShell(c) { it.inspect() } }.getOrNull()
            if (shellInfo != null) {
                persistInspection(c, shellInfo, keepDeferred = p.getBoolean(KEY_DEFERRED, false))
                val pending = shellInfo.getBoolean("pending")
                val corrupted = shellInfo.getBoolean("corrupted")
                if (!pending && !corrupted) {
                    clearState(c)
                    return emptyList()
                }
                val summary = shellInfo.getString("summary", "Display Control recovery journal pending.")
                val recoverableNow = shellInfo.getBoolean("recoverableNow")
                val hint = shellInfo.getString(
                    "manualHint",
                    "Reconnect the original external display and Shizuku to restore display settings."
                )
                return listOf(
                    RecoveryRegistry.Item(
                        "displaycontrol.journal",
                        MODULE_ID,
                        "Display Control Configuration",
                        summary,
                        pending,
                        recoverableNow && !corrupted,
                        corrupted,
                        hint,
                    )
                )
            }
        }

        if (!localPending) return emptyList()
        val corrupted = p.getBoolean(KEY_CORRUPTED, false)
        val summary = p.getString("pending_summary", null)?.takeIf { it.isNotBlank() }
            ?: "Pending display settings recovery in display-recovery journal."
        val hint = p.getString(KEY_MANUAL_HINT, null)?.takeIf { it.isNotBlank() }
            ?: "Reconnect Shizuku and the original external display to restore display settings."
        return listOf(
            RecoveryRegistry.Item(
                "displaycontrol.journal",
                MODULE_ID,
                "Display Control Configuration",
                summary,
                true,
                ShizukuAccess.status() == ShizukuStatus.READY && !corrupted,
                corrupted,
                hint,
            )
        )
    }

    override fun recover(context: Any?): String {
        val c = (context as? Context)?.applicationContext ?: error("Android Context required")
        check(ShizukuAccess.status() == ShizukuStatus.READY) { "Shizuku ADB shell (UID 2000) is not ready." }
        return synchronized(lock) {
            val result = withShell(c) { it.recover() }
            val stillPending = result.getBoolean("pending")
            val corrupted = result.getBoolean("corrupted")
            val wasDeferred = prefs(c).getBoolean(KEY_DEFERRED, false)
            if (!stillPending && !corrupted) {
                clearState(c)
            } else {
                persistInspection(c, result, keepDeferred = wasDeferred)
            }
            val msg = result.getString("message", "").orEmpty()
            if (!result.getBoolean("ok") && corrupted) error(msg.ifEmpty { "Corrupted display recovery journal." })
            msg.ifEmpty {
                if (stillPending) "Display recovery journal preserved until original display or Shizuku is available."
                else "Display settings restored."
            }
        }
    }

    @JvmStatic
    fun discardDisconnected(context: Context): String {
        val c = context.applicationContext
        check(ShizukuAccess.status() == ShizukuStatus.READY) { "Shizuku ADB shell (UID 2000) is not ready." }
        return synchronized(lock) {
            val result = withShell(c) { it.discardDisconnected() }
            val stillPending = result.getBoolean("pending")
            val corrupted = result.getBoolean("corrupted")
            val wasDeferred = prefs(c).getBoolean(KEY_DEFERRED, false)
            if (!stillPending && !corrupted) {
                clearState(c)
            } else {
                persistInspection(c, result, keepDeferred = wasDeferred)
            }
            notifyListeners()
            result.getString("message", "").orEmpty().ifEmpty {
                if (stillPending) "Remaining display records are still connected or corrupted."
                else "Disconnected display records cleared."
            }
        }
    }

    @JvmStatic
    fun clearStaleOnFreshInstall(context: Context): Boolean {
        val c = context.applicationContext
        if (ShizukuAccess.status() != ShizukuStatus.READY) return false
        return synchronized(lock) {
            val result = withShell(c) { it.clearStaleOnFreshInstall() }
            val ok = result.getBoolean("ok")
            if (ok) {
                clearState(c)
                c.getSharedPreferences("lab_dex_session", Context.MODE_PRIVATE).edit().clear().commit()
                c.getSharedPreferences("lab_multimonitor_recovery", Context.MODE_PRIVATE).edit().clear().commit()
                notifyListeners()
            }
            ok
        }
    }

    private fun persistInspection(context: Context, info: Bundle, keepDeferred: Boolean) {
        val pending = info.getBoolean("pending")
        val corrupted = info.getBoolean("corrupted")
        if (!pending && !corrupted) {
            clearState(context)
            return
        }
        val edit = prefs(context).edit()
            .putBoolean(KEY_OWNED, pending || corrupted)
            .putBoolean(KEY_CORRUPTED, corrupted)
            .putBoolean(KEY_VERIFIED, !corrupted)
            .putBoolean(KEY_DEFERRED, keepDeferred && pending && !corrupted)
            .putBoolean(KEY_DISCONNECTED, info.getBoolean("hasDisconnected") && !corrupted)
        val summary = info.getString("summary", "")
        if (!summary.isNullOrEmpty()) edit.putString(KEY_SUMMARY, summary)
        val hint = info.getString("manualHint", "")
        if (!hint.isNullOrEmpty()) edit.putString(KEY_MANUAL_HINT, hint)
        check(edit.commit()) { "Could not update display recovery marker" }
    }

    private fun <T> withShell(context: Context, block: (IDisplayRecoveryShell) -> T): T {
        check(Looper.myLooper() != Looper.getMainLooper()) {
            "Cannot bind DisplayRecoveryShellService on the main thread."
        }
        val args = ShizukuAccess.service(
            ComponentName(context, DisplayRecoveryShellService::class.java),
            "lab_display_recovery",
            1,
        )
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
        try {
            ShizukuAccess.bind(args, connection)
            check(latch.await(6, TimeUnit.SECONDS)) { "Timed out connecting to DisplayRecoveryShellService." }
            val binder = checkNotNull(binderRef) { "DisplayRecoveryShellService did not return a binder." }
            return block(IDisplayRecoveryShell.Stub.asInterface(binder))
        } finally {
            runCatching { ShizukuAccess.unbind(args, connection) }
        }
    }
}
