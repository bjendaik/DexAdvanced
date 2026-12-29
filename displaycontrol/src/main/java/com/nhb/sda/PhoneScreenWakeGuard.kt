package com.nhb.sda

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import com.dexadvanced.phonemirror.DexScreenOffService
import com.dexadvanced.phonemirror.PhoneMirrorClient
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Coordinates temporary pause/wake of the Base/Core screen-power service during
 * wired DeX mode switches, Samsung High Refresh toggles, auto-apply Hz changes,
 * active mode confirmation trials, and safety rollbacks.
 *
 * Never mutates the user's saved DexScreenOffService preference, never disables
 * Keyguard, never changes system screen timeout, and never resets external displays.
 */
internal object PhoneScreenWakeGuard {
    private const val POWER_TIMEOUT_MS = 3_500L
    private const val WAKE_VERIFY_TIMEOUT_MS = 2_000L

    /** Pure decision helper for unit tests without Android runtime. */
    class PolicyState {
        private var activeTransactions = 0
        private var trialHeld = false
        private var paused = false

        fun beginTransaction(): Boolean {
            activeTransactions++
            if (!paused) {
                paused = true
                return true
            }
            return false
        }

        fun endTransaction(userWantsScreenOff: Boolean): Boolean {
            if (activeTransactions > 0) activeTransactions--
            return maybeResume(userWantsScreenOff)
        }

        fun setTrialHeld(held: Boolean, userWantsScreenOff: Boolean): Pair<Boolean, Boolean> {
            var shouldPause = false
            if (held && !trialHeld) {
                trialHeld = true
                if (!paused) {
                    paused = true
                    shouldPause = true
                }
            } else if (!held && trialHeld) {
                trialHeld = false
            }
            val shouldResume = maybeResume(userWantsScreenOff)
            return shouldPause to shouldResume
        }

        fun resetForDisconnect(userWantsScreenOff: Boolean): Boolean {
            activeTransactions = 0
            trialHeld = false
            return maybeResume(userWantsScreenOff)
        }

        fun isPaused(): Boolean = paused

        private fun maybeResume(userWantsScreenOff: Boolean): Boolean {
            if (paused && activeTransactions == 0 && !trialHeld) {
                paused = false
                return userWantsScreenOff
            }
            return false
        }
    }

    private val lock = Any()
    private val state = PolicyState()

    data class WakeResult(val awake: Boolean, val warning: String = "")

    /**
     * Must be called on a background thread (never Main Thread).
     * Pauses DexScreenOffService temporarily without changing the user's preference,
     * wakes the phone panel via the existing Base/Core screen-power service, and
     * verifies the phone display is interactive.
     */
    fun beginAndWake(context: Context): WakeResult {
        val appCtx = context.applicationContext
        val shouldPause = synchronized(lock) { state.beginTransaction() }
        if (shouldPause && DexScreenOffService.isEnabled(appCtx)) {
            pauseScreenOffService(appCtx)
        }
        return ensurePhoneAwake(appCtx)
    }

    /** Finishes a guarded transaction and resumes DexScreenOffService only if still enabled by the user. */
    fun endTransaction(context: Context) {
        val appCtx = context.applicationContext
        val shouldResume = synchronized(lock) {
            state.endTransaction(DexScreenOffService.isEnabled(appCtx))
        }
        if (shouldResume) {
            resumeScreenOffIfEnabled(appCtx)
        }
    }

    /** Keeps DexScreenOffService paused while a mode confirmation trial or rollback is active. */
    fun updateTrialHold(context: Context, held: Boolean) {
        val appCtx = context.applicationContext
        val (shouldPause, shouldResume) = synchronized(lock) {
            state.setTrialHeld(held, DexScreenOffService.isEnabled(appCtx))
        }
        if (shouldPause && DexScreenOffService.isEnabled(appCtx)) {
            pauseScreenOffService(appCtx)
        }
        if (shouldResume) {
            resumeScreenOffIfEnabled(appCtx)
        }
    }

    /** Releases any temporary hold when Shizuku disconnects so state never leaks. */
    fun onShizukuDisconnected(context: Context) {
        val appCtx = context.applicationContext
        val shouldResume = synchronized(lock) {
            state.resetForDisconnect(DexScreenOffService.isEnabled(appCtx))
        }
        if (shouldResume) {
            resumeScreenOffIfEnabled(appCtx)
        }
    }

    private fun pauseScreenOffService(appCtx: Context) {
        try {
            appCtx.stopService(Intent(appCtx, DexScreenOffService::class.java))
        } catch (_: RuntimeException) {
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val client = PhoneMirrorClient.shared(appCtx)
        var acquired = false
        try {
            client.acquire()
            acquired = true
            runBlocking {
                withTimeoutOrNull(POWER_TIMEOUT_MS) {
                    runCatching { client.setDexAlwaysScreenOff(false) }
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (acquired) runCatching { client.releaseRef() }
        }
    }

    private fun resumeScreenOffIfEnabled(appCtx: Context) {
        if (!DexScreenOffService.isEnabled(appCtx)) return
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        try {
            DexScreenOffService.sync(appCtx)
        } catch (_: RuntimeException) {
        }
    }

    private fun ensurePhoneAwake(appCtx: Context): WakeResult {
        if (isPhoneDisplayAwake(appCtx)) return WakeResult(true)
        // First try restoring physical power through the shared Base/Core service if Shizuku is ready.
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            val client = PhoneMirrorClient.shared(appCtx)
            var acquired = false
            try {
                client.acquire()
                acquired = true
                runBlocking {
                    withTimeoutOrNull(POWER_TIMEOUT_MS) {
                        runCatching { client.setDexAlwaysScreenOff(false) }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (acquired) runCatching { client.releaseRef() }
            }
        }
        if (isPhoneDisplayAwake(appCtx)) return WakeResult(true)

        // Use a short-lived wake lock with ACQUIRE_CAUSES_WAKEUP (never disables Keyguard).
        try {
            val pm = appCtx.getSystemService(PowerManager::class.java)
            @Suppress("DEPRECATION")
            val wl = pm?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "DexAdvanced:ModeSwitchWake",
            )
            wl?.acquire(3_000L)
            try {
                val end = SystemClock.elapsedRealtime() + WAKE_VERIFY_TIMEOUT_MS
                while (SystemClock.elapsedRealtime() < end) {
                    if (isPhoneDisplayAwake(appCtx)) return WakeResult(true)
                    SystemClock.sleep(100L)
                }
            } finally {
                if (wl != null && wl.isHeld) runCatching { wl.release() }
            }
        } catch (_: RuntimeException) {
        }
        return if (isPhoneDisplayAwake(appCtx)) {
            WakeResult(true)
        } else {
            WakeResult(false, "Chưa đánh thức được màn hình điện thoại; tiếp tục cẩn trọng")
        }
    }

    private fun isPhoneDisplayAwake(appCtx: Context): Boolean {
        return try {
            val pm = appCtx.getSystemService(PowerManager::class.java)
            val dm = appCtx.getSystemService(DisplayManager::class.java)
            val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            val interactive = pm?.isInteractive ?: false
            val stateOn = defaultDisplay == null || defaultDisplay.state == Display.STATE_ON
            interactive && stateOn
        } catch (_: RuntimeException) {
            false
        }
    }
}
