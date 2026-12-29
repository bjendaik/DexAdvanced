package com.dexadvanced.cursorfx

import kotlin.math.roundToLong

/**
 * DEV.9 Pure JVM-testable Background Frame Scheduler Policy, Frame Readiness Handshake,
 * and Independent Session Recovery Policy.
 *
 * Solves real-device Samsung Galaxy S24 Ultra (Android 17 / One UI 9) background rendering stall:
 * - Samsung's `Choreographer` skips `doCallbacks(CALLBACK_ANIMATION = 1)` when `mIsFg=false && mIsVisible=false`
 *   (`CoreRune.SYSPERF_ACTIVE_APP_BBA_ENABLE : stop animation in background states`), which suppresses both
 *   `postFrameCallback()` and `postVsyncCallback()` while `CursorFxRuntimeService` runs in background.
 * - Never touches or spoofs hidden Choreographer fields (`mIsFg`, `mIsVisible`, `mIsFirstBBA`, `CoreRune`)
 *   and never uses hidden `postVsyncCallback(int, VsyncCallback)` overloads.
 * - Automatically stays on [SchedulerMode.VSYNC_PRIMARY] when Choreographer callbacks fire normally,
 *   seamlessly switches to monotonic-clock [SchedulerMode.BACKGROUND_FALLBACK] (paced to real display
 *   refresh rate, never hardcoded 60 FPS) when callbacks stall in background, and automatically returns
 *   to [SchedulerMode.VSYNC_PRIMARY] once Choreographer probes prove healthy again.
 * - Enforces a strict [FrameReadinessHandshake] so `forceHideCursor(true)` is NEVER invoked until an
 *   actual cursor-head frame (or valid `TYPE_NULL`) has genuinely completed drawing in the current session.
 */
object CursorFrameScheduler {
    enum class SchedulerMode(val key: String) {
        VSYNC_PRIMARY("vsync_primary"),
        BACKGROUND_FALLBACK("background_fallback"),
    }

    enum class HandshakeOutcome {
        IDLE,
        WAITING,
        READY_TO_HIDE_NATIVE,
        TIMED_OUT,
        CANCELLED_OVERLAY_UNAVAILABLE,
    }

    data class FrameTimestamps(
        val lastValidSampleMs: Long = 0L,
        val lastScheduledFrameMs: Long = 0L,
        val lastActualCallbackMs: Long = 0L,
        val lastActualCursorHeadDrawMs: Long = 0L,
        val lastSurfaceSubmissionMs: Long = 0L,
        val cursorHeadDrawSeq: Long = 0L,
        val submissionSignalKind: String = "none",
        val rendererIdle: Boolean = false,
        val schedulerMode: SchedulerMode = SchedulerMode.VSYNC_PRIMARY,
        val schedulerGeneration: Long = 0L,
        val stallReason: String = "none",
        val fallbackSwitchCount: Int = 0,
        val primaryRecoveryCount: Int = 0,
    )

    /**
     * Computes exact monotonic frame interval in milliseconds from the real DeX display refresh rate
     * (never hardcodes 60 FPS for 90/120/144Hz monitors).
     */
    fun framePeriodMs(refreshRateHz: Float): Long {
        val hz = if (refreshRateHz.isFinite()) refreshRateHz.coerceIn(30f, 240f) else 60f
        return (1000.0 / hz).roundToLong().coerceIn(4L, 34L)
    }

    /**
     * Maximum time `VSYNC_PRIMARY` may wait for a scheduled Choreographer callback before concluding
     * Samsung BBA / background policy suppressed `CALLBACK_ANIMATION`.
     */
    fun stallThresholdMs(refreshRateHz: Float): Long =
        maxOf(MIN_VSYNC_STALL_THRESHOLD_MS, framePeriodMs(refreshRateHz) * 3L)

    /**
     * Strict validation gate for declaring a drawn frame valid for the pre-hide readiness handshake
     * and draw-health tracking. Never accepts null/recycled bitmaps, suppressed heads, missing samples,
     * effect-only draws, unavailable surfaces, or stale sessions (while respecting valid `TYPE_NULL`).
     */
    fun isCursorHeadFrameValid(
        bitmapPresent: Boolean,
        bitmapRecycled: Boolean,
        headSuppressed: Boolean,
        hasValidSample: Boolean,
        surfaceAvailable: Boolean,
        sessionMatches: Boolean,
        isValidTypeNull: Boolean,
    ): Boolean {
        if (!hasValidSample || !surfaceAvailable || !sessionMatches || headSuppressed) return false
        if (isValidTypeNull) return true
        return bitmapPresent && !bitmapRecycled
    }

    /**
     * Stateful, generation-guarded scheduler controller shared by both View and SurfaceView renderers.
     * Guarantees:
     * - At most ONE active scheduler mode at any instant ([isValidCallback] rejects stale generations/modes).
     * - Monotonic non-queuing pacing ([nextFallbackScheduleTimeMs]).
     * - Legitimate idle sleep when stationary without ANI/effects (never misclassified as a stall).
     * - Bounded automatic return to [SchedulerMode.VSYNC_PRIMARY] via non-rendering Choreographer probes.
     */
    class Policy(
        private val probeIntervalMs: Long = DEFAULT_VSYNC_PROBE_INTERVAL_MS,
        private val minFallbackDwellMs: Long = DEFAULT_MIN_FALLBACK_DWELL_MS,
        private val requiredHealthyProbes: Int = DEFAULT_REQUIRED_HEALTHY_PROBES,
    ) {
        private var mode: SchedulerMode = SchedulerMode.VSYNC_PRIMARY
        private var generation: Long = 0L
        private var running: Boolean = false
        private var sleepingIdle: Boolean = false
        private var awaitingVsyncSinceMs: Long = 0L
        private var lastScheduledFrameMs: Long = 0L
        private var lastActualCallbackMs: Long = 0L
        private var lastFallbackTickMs: Long = 0L
        private var enteredFallbackAtMs: Long = 0L
        private var lastProbeSentMs: Long = 0L
        private var probeAwaiting: Boolean = false
        private var probeGeneration: Long = 0L
        private var consecutiveHealthyProbes: Int = 0
        private var stallReason: String = "none"
        private var fallbackSwitchCount: Int = 0
        private var primaryRecoveryCount: Int = 0

        @Synchronized
        fun start(nowMs: Long, initialMode: SchedulerMode = SchedulerMode.VSYNC_PRIMARY): Long {
            running = true
            sleepingIdle = false
            mode = initialMode
            generation++
            awaitingVsyncSinceMs = if (initialMode == SchedulerMode.VSYNC_PRIMARY) nowMs else 0L
            lastScheduledFrameMs = nowMs
            lastFallbackTickMs = 0L
            enteredFallbackAtMs = if (initialMode == SchedulerMode.BACKGROUND_FALLBACK) nowMs else 0L
            lastProbeSentMs = nowMs
            probeAwaiting = false
            consecutiveHealthyProbes = 0
            if (initialMode == SchedulerMode.VSYNC_PRIMARY) {
                stallReason = "none"
            }
            return generation
        }

        @Synchronized
        fun stop(): Long {
            running = false
            sleepingIdle = false
            generation++
            awaitingVsyncSinceMs = 0L
            probeAwaiting = false
            consecutiveHealthyProbes = 0
            return generation
        }

        @Synchronized fun mode(): SchedulerMode = mode
        @Synchronized fun generation(): Long = generation
        @Synchronized fun isRunning(): Boolean = running
        @Synchronized fun isSleepingIdle(): Boolean = running && sleepingIdle
        @Synchronized fun lastScheduledFrameMs(): Long = lastScheduledFrameMs
        @Synchronized fun lastActualCallbackMs(): Long = lastActualCallbackMs
        @Synchronized fun stallReason(): String = stallReason
        @Synchronized fun fallbackSwitchCount(): Int = fallbackSwitchCount
        @Synchronized fun primaryRecoveryCount(): Int = primaryRecoveryCount

        /** Returns true ONLY if an incoming tick belongs to the active generation AND active mode. */
        @Synchronized
        fun isValidCallback(callbackGen: Long, callbackMode: SchedulerMode): Boolean =
            running && callbackGen == generation && callbackMode == mode

        @Synchronized
        fun recordScheduled(nowMs: Long, scheduledMode: SchedulerMode) {
            if (!running || scheduledMode != mode) return
            sleepingIdle = false
            lastScheduledFrameMs = nowMs
            if (scheduledMode == SchedulerMode.VSYNC_PRIMARY && awaitingVsyncSinceMs == 0L) {
                awaitingVsyncSinceMs = nowMs
            }
        }

        @Synchronized
        fun recordTickExecuted(nowMs: Long, tickMode: SchedulerMode) {
            if (!running || tickMode != mode) return
            lastActualCallbackMs = nowMs
            if (tickMode == SchedulerMode.VSYNC_PRIMARY) {
                awaitingVsyncSinceMs = 0L
            } else {
                lastFallbackTickMs = nowMs
            }
        }

        @Synchronized
        fun enterIdleSleep() {
            if (!running) return
            sleepingIdle = true
            awaitingVsyncSinceMs = 0L
        }

        @Synchronized
        fun wakeFromIdle(nowMs: Long): Pair<SchedulerMode, Long>? {
            if (!running) return null
            if (!sleepingIdle) {
                // Even if already marked awake, ensure awaitingVsyncSinceMs is armed if we're waiting on VSync!
                if (mode == SchedulerMode.VSYNC_PRIMARY && awaitingVsyncSinceMs == 0L) {
                    awaitingVsyncSinceMs = nowMs
                    lastScheduledFrameMs = nowMs
                }
                return null
            }
            sleepingIdle = false
            lastScheduledFrameMs = nowMs
            if (mode == SchedulerMode.VSYNC_PRIMARY) {
                awaitingVsyncSinceMs = nowMs
            } else {
                lastFallbackTickMs = 0L
            }
            return mode to generation
        }

        /**
         * Checks whether `VSYNC_PRIMARY` has stalled (e.g. Samsung BBA suppressed `CALLBACK_ANIMATION`)
         * while the overlay is visible and genuinely needs a frame drawn.
         */
        @Synchronized
        fun shouldSwitchToBackgroundFallback(
            nowMs: Long,
            refreshRateHz: Float,
            overlayVisible: Boolean,
            hasPendingWork: Boolean,
        ): Boolean {
            if (!running || mode != SchedulerMode.VSYNC_PRIMARY) return false
            if (!overlayVisible || !hasPendingWork) return false
            if (sleepingIdle) return false
            val waitStart = awaitingVsyncSinceMs
            if (waitStart <= 0L) return false
            return (nowMs - waitStart) >= stallThresholdMs(refreshRateHz)
        }

        @Synchronized
        fun switchToBackgroundFallback(nowMs: Long, reason: String): Long {
            if (!running) return generation
            if (mode == SchedulerMode.BACKGROUND_FALLBACK) return generation
            mode = SchedulerMode.BACKGROUND_FALLBACK
            generation++
            sleepingIdle = false
            awaitingVsyncSinceMs = 0L
            lastFallbackTickMs = 0L
            enteredFallbackAtMs = nowMs
            lastProbeSentMs = nowMs
            probeAwaiting = false
            consecutiveHealthyProbes = 0
            stallReason = reason
            fallbackSwitchCount++
            lastScheduledFrameMs = nowMs
            return generation
        }

        /**
         * Monotonic non-queuing schedule target for `BACKGROUND_FALLBACK` (`Handler.postAtTime`).
         * Never runs faster than [refreshRateHz] and never bursts queued frames after a slow frame.
         */
        @Synchronized
        fun nextFallbackScheduleTimeMs(nowMs: Long, refreshRateHz: Float): Long {
            val period = framePeriodMs(refreshRateHz)
            return if (lastFallbackTickMs <= 0L) {
                nowMs
            } else {
                maxOf(nowMs, lastFallbackTickMs + period)
            }
        }

        /**
         * While running in `BACKGROUND_FALLBACK`, decides whether it is time to send a lightweight
         * non-rendering Choreographer health probe to check if VSync callbacks have resumed.
         * Returns a non-null probe token if a probe should be posted now.
         */
        @Synchronized
        fun maybeBeginVsyncRecoveryProbe(nowMs: Long, refreshRateHz: Float): Long? {
            if (!running || mode != SchedulerMode.BACKGROUND_FALLBACK || sleepingIdle) return null
            if (probeAwaiting) {
                val probeTimeout = maxOf(60L, framePeriodMs(refreshRateHz) * 3L)
                if ((nowMs - lastProbeSentMs) >= probeTimeout) {
                    // Previous probe never fired -> Choreographer is still suppressed in background.
                    probeAwaiting = false
                    consecutiveHealthyProbes = 0
                }
                return null
            }
            if ((nowMs - enteredFallbackAtMs) < minFallbackDwellMs) return null
            if ((nowMs - lastProbeSentMs) < probeIntervalMs) return null
            probeAwaiting = true
            lastProbeSentMs = nowMs
            probeGeneration++
            return probeGeneration
        }

        /**
         * Called when a non-rendering Choreographer probe fires. Returns the new `VSYNC_PRIMARY`
         * generation if Choreographer is confirmed stably healthy (`>= requiredHealthyProbes`)
         * and the scheduler has switched back to `VSYNC_PRIMARY`; otherwise returns `null`.
         */
        @Synchronized
        fun onVsyncProbeFired(token: Long, nowMs: Long, refreshRateHz: Float): Long? {
            if (!running || mode != SchedulerMode.BACKGROUND_FALLBACK) return null
            if (!probeAwaiting || token != probeGeneration) return null
            probeAwaiting = false
            val elapsed = (nowMs - lastProbeSentMs).coerceAtLeast(0L)
            val probeTimeout = maxOf(60L, framePeriodMs(refreshRateHz) * 3L)
            if (elapsed > probeTimeout) {
                consecutiveHealthyProbes = 0
                return null
            }
            consecutiveHealthyProbes++
            if (consecutiveHealthyProbes >= requiredHealthyProbes) {
                mode = SchedulerMode.VSYNC_PRIMARY
                generation++
                sleepingIdle = false
                awaitingVsyncSinceMs = nowMs
                lastScheduledFrameMs = nowMs
                consecutiveHealthyProbes = 0
                stallReason = "recovered_vsync_primary"
                primaryRecoveryCount++
                return generation
            }
            // Space second confirmation probe tightly (120ms) so recovery feels crisp without flapping.
            lastProbeSentMs = nowMs - (probeIntervalMs - 120L).coerceAtLeast(0L)
            return null
        }

        companion object {
            const val DEFAULT_VSYNC_PROBE_INTERVAL_MS = 2_000L
            const val DEFAULT_MIN_FALLBACK_DWELL_MS = 1_500L
            const val DEFAULT_REQUIRED_HEALTHY_PROBES = 2
        }
    }

    /**
     * Non-blocking pre-hide readiness handshake used whenever Hybrid transitions from Native Fallback
     * back to `FULL_OVERLAY`. Ensures native cursor remains visible until a genuine post-handshake
     * cursor-head frame has completed drawing!
     */
    class FrameReadinessHandshake(
        private val timeoutMs: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    ) {
        private var pending: Boolean = false
        private var startedAtMs: Long = 0L
        private var baseDrawSeq: Long = 0L
        private var fallbackEscalated: Boolean = false

        @Synchronized
        fun isPending(): Boolean = pending

        @Synchronized
        fun hasEscalatedToFallback(): Boolean = fallbackEscalated

        @Synchronized
        fun markEscalatedToFallback() {
            fallbackEscalated = true
        }

        @Synchronized
        fun begin(nowMs: Long, currentDrawSeq: Long) {
            pending = true
            startedAtMs = nowMs
            baseDrawSeq = currentDrawSeq
            fallbackEscalated = false
        }

        @Synchronized
        fun cancel() {
            pending = false
            startedAtMs = 0L
            baseDrawSeq = 0L
            fallbackEscalated = false
        }

        @Synchronized
        fun elapsedMs(nowMs: Long): Long = if (!pending) 0L else (nowMs - startedAtMs).coerceAtLeast(0L)

        @Synchronized
        fun evaluate(
            nowMs: Long,
            currentDrawSeq: Long,
            lastActualCursorHeadDrawMs: Long,
            overlayVisible: Boolean,
            surfaceAlive: Boolean,
        ): HandshakeOutcome {
            if (!pending) return HandshakeOutcome.IDLE
            if (!overlayVisible || !surfaceAlive) {
                cancel()
                return HandshakeOutcome.CANCELLED_OVERLAY_UNAVAILABLE
            }
            if (currentDrawSeq > baseDrawSeq && lastActualCursorHeadDrawMs >= startedAtMs) {
                cancel()
                return HandshakeOutcome.READY_TO_HIDE_NATIVE
            }
            if ((nowMs - startedAtMs) >= timeoutMs) {
                cancel()
                return HandshakeOutcome.TIMED_OUT
            }
            return HandshakeOutcome.WAITING
        }

        companion object {
            const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 450L
            const val FALLBACK_ESCALATION_MS = 80L
        }
    }

    /**
     * Bounded automatic session recovery policy for background runtime faults (independent of Activity).
     * Never retries infinitely; resets failure budget once a session runs healthily for [healthyResetMs].
     */
    class SessionRecoveryPolicy(
        private val backoffScheduleMs: LongArray = DEFAULT_BACKOFF_SCHEDULE_MS,
        private val healthyResetMs: Long = DEFAULT_HEALTHY_RESET_MS,
    ) {
        private var consecutiveFailures: Int = 0
        private var lastRecoveryReason: String = "none"

        @Synchronized fun consecutiveFailures(): Int = consecutiveFailures
        @Synchronized fun lastRecoveryReason(): String = lastRecoveryReason

        @Synchronized
        fun reset() {
            consecutiveFailures = 0
            lastRecoveryReason = "reset"
        }

        @Synchronized
        fun recordHealthySessionIfElapsed(sessionStartedAtMs: Long, nowMs: Long) {
            if (consecutiveFailures > 0 && sessionStartedAtMs > 0L && (nowMs - sessionStartedAtMs) >= healthyResetMs) {
                consecutiveFailures = 0
                lastRecoveryReason = "healthy_reset"
            }
        }

        @Synchronized
        fun canAttemptRecovery(
            userEnabled: Boolean,
            manualStopOrRestore: Boolean,
            teardownOrUpdate: Boolean,
            dexDisplayId: Int,
            shizukuReady: Boolean,
            overlayPermissionGranted: Boolean,
            faultReason: String,
        ): Boolean {
            if (!userEnabled || manualStopOrRestore || teardownOrUpdate) return false
            if (dexDisplayId <= 0 || !shizukuReady || !overlayPermissionGranted) return false
            if (faultReason == "display_removed") return false
            return consecutiveFailures < backoffScheduleMs.size
        }

        @Synchronized
        fun consumeNextBackoffDelayMs(
            userEnabled: Boolean,
            manualStopOrRestore: Boolean,
            teardownOrUpdate: Boolean,
            dexDisplayId: Int,
            shizukuReady: Boolean,
            overlayPermissionGranted: Boolean,
            faultReason: String,
        ): Long? {
            if (!canAttemptRecovery(
                    userEnabled = userEnabled,
                    manualStopOrRestore = manualStopOrRestore,
                    teardownOrUpdate = teardownOrUpdate,
                    dexDisplayId = dexDisplayId,
                    shizukuReady = shizukuReady,
                    overlayPermissionGranted = overlayPermissionGranted,
                    faultReason = faultReason,
                )
            ) {
                return null
            }
            val delay = backoffScheduleMs[consecutiveFailures]
            consecutiveFailures++
            lastRecoveryReason = "attempt_${consecutiveFailures}_$faultReason"
            return delay
        }

        companion object {
            val DEFAULT_BACKOFF_SCHEDULE_MS = longArrayOf(1_500L, 4_000L, 10_000L)
            const val DEFAULT_HEALTHY_RESET_MS = 15_000L
        }
    }

    const val MIN_VSYNC_STALL_THRESHOLD_MS = 48L
}
