package com.dexadvanced.dexwallpaper

import android.os.Build

/** High-level playback management policy segmented strictly by Samsung One UI Platform version. */
enum class OneUiPlaybackMode(val wire: String) {
    /** One UI 9+ (SEM_PLATFORM_INT >= 180000): continuous native playback, no periodic reset, no watchdog. */
    ONE_UI_9_CONTINUOUS("oneui9_continuous"),

    /** Below One UI 9 (0 < SEM_PLATFORM_INT < 180000): automatic 270s periodic reinit + fallback watchdog. */
    PRE_ONE_UI_9_COMPAT("pre_oneui9_compat"),

    /** Unknown/unreadable One UI platform (<= 0): safe mode, no automatic reset or watchdog. */
    UNKNOWN_PLATFORM_SAFE("unknown_safe");
}

/** Resolved runtime playback policy decision for the current device and firmware API capabilities. */
data class PlaybackPolicyDecision(
    val platformVersion: Int,
    val mode: OneUiPlaybackMode,
    val periodicResetEnabled: Boolean,
    val periodicResetIntervalMs: Long,
    val watchdogEnabled: Boolean,
    val apiSafeForReinit: Boolean,
    val reason: String,
) {
    val shouldRunGuardDaemon: Boolean
        get() = periodicResetEnabled || watchdogEnabled

    fun toCompactSummary(): String =
        "mode=${mode.wire},platform=$platformVersion,periodicReset=$periodicResetEnabled," +
            "intervalSec=${periodicResetIntervalMs / 1000L},watchdog=$watchdogEnabled," +
            "apiSafe=$apiSafeForReinit,reason=$reason"
}

/**
 * Pure JVM-testable monotonic timer state machine for the 270-second periodic wallpaper reinitialization.
 * Guarantees at most one active deadline, monotonic elapsed-time evaluation, and clean cancellation.
 */
class PeriodicResetSchedule(
    val intervalMs: Long = OneUiPlaybackPolicy.PERIODIC_RESET_INTERVAL_MS,
) {
    private var active: Boolean = false
    private var lastResetElapsedMs: Long = 0L
    private var nextDueElapsedMs: Long = 0L

    val isActive: Boolean
        get() = active

    fun start(nowElapsedMs: Long) {
        if (intervalMs <= 0L) {
            cancel()
            return
        }
        active = true
        lastResetElapsedMs = nowElapsedMs
        nextDueElapsedMs = nowElapsedMs + intervalMs
    }

    fun cancel() {
        active = false
        lastResetElapsedMs = 0L
        nextDueElapsedMs = 0L
    }

    fun resetCycle(nowElapsedMs: Long) {
        if (!active || intervalMs <= 0L) return
        lastResetElapsedMs = nowElapsedMs
        nextDueElapsedMs = nowElapsedMs + intervalMs
    }

    fun isDue(nowElapsedMs: Long): Boolean {
        if (!active || intervalMs <= 0L) return false
        return nowElapsedMs >= nextDueElapsedMs
    }

    /** Returns remaining milliseconds until next reset (`0` if due now, `-1` if inactive). */
    fun remainingMs(nowElapsedMs: Long): Long {
        if (!active || intervalMs <= 0L) return -1L
        return (nextDueElapsedMs - nowElapsedMs).coerceAtLeast(0L)
    }

    /** Returns remaining whole seconds until next reset (`-1` if inactive). */
    fun remainingSec(nowElapsedMs: Long): Long {
        val rem = remainingMs(nowElapsedMs)
        return if (rem < 0L) -1L else (rem + 999L) / 1000L
    }

    /** Computes next loop sleep so the periodic reset fires promptly near the 270s deadline. */
    fun computeNextSleepMs(
        nowElapsedMs: Long,
        defaultSleepMs: Long,
        minSleepMs: Long = 1_000L,
    ): Long {
        if (!active || intervalMs <= 0L) return defaultSleepMs.coerceAtLeast(minSleepMs)
        val rem = remainingMs(nowElapsedMs)
        if (rem <= 0L) return minSleepMs
        return minOf(defaultSleepMs, rem).coerceAtLeast(minSleepMs)
    }
}

/**
 * Authoritative One UI platform classifier for DeX Live Wallpaper playback behavior.
 *
 * Rules:
 * - `SEM_PLATFORM_INT >= 180000` (One UI 9+): keep verified Stable 0.2.3 continuous native playback
 *   with `stay_awake_demo_enabled=1`, NO periodic reset, NO 270s timer, NO watchdog.
 * - `0 < SEM_PLATFORM_INT < 180000` (One UI 8 / 7 / 6 / 5 / lower): automatically enable 270s
 *   periodic OFF->ON reinitialization + fallback stall watchdog when Samsung `which=9` APIs are safe.
 * - `SEM_PLATFORM_INT <= 0` (unknown/unreadable): never auto-reset and report reason clearly.
 */
object OneUiPlaybackPolicy {
    const val ONE_UI_9_PLATFORM_MIN = 180_000
    const val PERIODIC_RESET_INTERVAL_MS = 270_000L

    /** Optional diagnostic override allowing static-preview-only testing with periodic reset disabled. */
    @Volatile
    var diagnosticPeriodicResetOverride: Boolean? = null

    fun readPlatformVersion(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    fun resolveCurrent(
        apiProfile: WallpaperApiProfile? = null,
        periodicResetOverride: Boolean? = diagnosticPeriodicResetOverride,
    ): PlaybackPolicyDecision = resolve(
        platformVersion = readPlatformVersion(),
        apiProfile = apiProfile,
        periodicResetOverride = periodicResetOverride,
    )

    fun resolve(
        platformVersion: Int,
        apiProfile: WallpaperApiProfile? = null,
        periodicResetOverride: Boolean? = null,
    ): PlaybackPolicyDecision {
        if (platformVersion >= ONE_UI_9_PLATFORM_MIN) {
            return PlaybackPolicyDecision(
                platformVersion = platformVersion,
                mode = OneUiPlaybackMode.ONE_UI_9_CONTINUOUS,
                periodicResetEnabled = false,
                periodicResetIntervalMs = 0L,
                watchdogEnabled = false,
                apiSafeForReinit = apiProfile?.let { it.setVideoWallpaperSupported && it.clearWallpaperSupported } ?: true,
                reason = "oneui9_continuous_no_reset_no_watchdog",
            )
        }
        if (platformVersion <= 0) {
            return PlaybackPolicyDecision(
                platformVersion = platformVersion,
                mode = OneUiPlaybackMode.UNKNOWN_PLATFORM_SAFE,
                periodicResetEnabled = false,
                periodicResetIntervalMs = 0L,
                watchdogEnabled = false,
                apiSafeForReinit = false,
                reason = "unknown_oneui_platform",
            )
        }

        // Below One UI 9 (platformVersion in 1 until 180000): verify Samsung API safety before enabling auto-reset.
        if (apiProfile != null) {
            if (!apiProfile.setVideoWallpaperSupported) {
                return PlaybackPolicyDecision(
                    platformVersion = platformVersion,
                    mode = OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT,
                    periodicResetEnabled = false,
                    periodicResetIntervalMs = 0L,
                    watchdogEnabled = false,
                    apiSafeForReinit = false,
                    reason = "unsafe_api:unsupported_set_video",
                )
            }
            if (!apiProfile.clearWallpaperSupported) {
                return PlaybackPolicyDecision(
                    platformVersion = platformVersion,
                    mode = OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT,
                    periodicResetEnabled = false,
                    periodicResetIntervalMs = 0L,
                    watchdogEnabled = false,
                    apiSafeForReinit = false,
                    reason = "unsafe_api:unsupported_clear_which9",
                )
            }
        }

        val enablePeriodic = periodicResetOverride ?: true
        val reason = if (enablePeriodic) {
            "pre_oneui9_auto_reset_270s"
        } else {
            "pre_oneui9_diagnostic_periodic_reset_off"
        }
        return PlaybackPolicyDecision(
            platformVersion = platformVersion,
            mode = OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT,
            periodicResetEnabled = enablePeriodic,
            periodicResetIntervalMs = if (enablePeriodic) PERIODIC_RESET_INTERVAL_MS else 0L,
            watchdogEnabled = true,
            apiSafeForReinit = true,
            reason = reason,
        )
    }
}
