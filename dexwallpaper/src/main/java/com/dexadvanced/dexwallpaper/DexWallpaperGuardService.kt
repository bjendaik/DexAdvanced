package com.dexadvanced.dexwallpaper

import android.content.Context
import android.os.SystemClock
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.system.exitProcess

/**
 * Pure JVM-testable state holder for [DexWallpaperGuardService] start/stop/timer/status transitions.
 * Synchronizes the 270-second monotonic periodic reset timer and fallback stall watchdog in one state machine.
 */
internal class GuardSessionState(
    private val elapsedMsProvider: () -> Long = { System.nanoTime() / 1_000_000L },
    periodicIntervalMs: Long = OneUiPlaybackPolicy.PERIODIC_RESET_INTERVAL_MS,
) {
    val running = AtomicBoolean(false)
    val targetDisplayId = AtomicInteger(-1)
    val periodicResetCount = AtomicInteger(0)
    val periodicResetSuccess = AtomicInteger(0)
    val periodicResetFail = AtomicInteger(0)
    val recoveryCount = AtomicInteger(0)
    val confirmedRecoveries = AtomicInteger(0)
    val unconfirmedRecoveriesCount = AtomicInteger(0)
    val failedRecoveriesCount = AtomicInteger(0)
    val lastRecoveryElapsedMs = AtomicLong(0L)
    val lastCheckElapsedMs = AtomicLong(0L)

    val periodicSchedule = PeriodicResetSchedule(periodicIntervalMs)

    @Volatile var platformVersion: Int = 0
    @Volatile var policyMode: String = OneUiPlaybackMode.UNKNOWN_PLATFORM_SAFE.wire
    @Volatile var policyReason: String = "uninitialized"
    @Volatile var periodicResetEnabled: Boolean = false
    @Volatile var lastStateNote: String = "idle"
    @Volatile var lastPlaybackStatus: String = "idle"
    @Volatile var lastVisibility: String = "UNKNOWN"
    @Volatile var lastLayerName: String = ""
    @Volatile var lastValidFrames: Int = 0
    @Volatile var lastPresentNs: String = "none"
    @Volatile var prevPresentNs: String = "none"
    @Volatile var lastRecoveryReason: String = "none"
    @Volatile var lastRecoveryBefore: String = "none"
    @Volatile var lastRecoveryAfter: String = "none"
    @Volatile var lastResetReason: String = "none"
    @Volatile var lastResetResult: String = "none"
    @Volatile var lastFailureReason: String = "none"
    @Volatile var lastLogcatEvidence: String = "none"
    @Volatile var lastApiProfile: String = "unknown"

    fun tryStart(
        dexDisplayId: Int,
        watchdogEnabled: Boolean = WallpaperLogic.WATCHDOG_ENABLED,
        platformVersion: Int = OneUiPlaybackPolicy.ONE_UI_9_PLATFORM_MIN - 10_000,
        apiProfile: WallpaperApiProfile? = null,
        periodicResetOverride: Boolean? = OneUiPlaybackPolicy.diagnosticPeriodicResetOverride,
    ): String {
        this.platformVersion = platformVersion
        if (!watchdogEnabled) {
            policyMode = OneUiPlaybackMode.UNKNOWN_PLATFORM_SAFE.wire
            policyReason = "watchdog_disabled"
            periodicResetEnabled = false
            periodicSchedule.cancel()
            lastStateNote = "disabled"
            return "SKIPPED:WATCHDOG_DISABLED"
        }

        val decision = OneUiPlaybackPolicy.resolve(
            platformVersion = platformVersion,
            apiProfile = apiProfile,
            periodicResetOverride = periodicResetOverride,
        )
        policyMode = decision.mode.wire
        policyReason = decision.reason
        periodicResetEnabled = decision.periodicResetEnabled
        if (apiProfile != null) {
            lastApiProfile = apiProfile.toCompactSummary()
        }

        if (decision.mode == OneUiPlaybackMode.ONE_UI_9_CONTINUOUS) {
            periodicSchedule.cancel()
            lastStateNote = "disabled:${decision.reason}"
            return "SKIPPED:ONE_UI_9_CONTINUOUS"
        }
        if (decision.mode == OneUiPlaybackMode.UNKNOWN_PLATFORM_SAFE) {
            periodicSchedule.cancel()
            lastStateNote = "disabled:${decision.reason}"
            return "SKIPPED:UNKNOWN_ONEUI_PLATFORM"
        }
        if (!decision.shouldRunGuardDaemon) {
            periodicSchedule.cancel()
            lastStateNote = "disabled:${decision.reason}"
            lastFailureReason = decision.reason
            return "SKIPPED:${decision.reason}"
        }
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"

        targetDisplayId.set(dexDisplayId)
        return if (running.compareAndSet(false, true)) {
            val nowElapsed = elapsedMsProvider()
            if (decision.periodicResetEnabled) {
                periodicSchedule.start(nowElapsed)
            } else {
                periodicSchedule.cancel()
            }
            lastStateNote = "starting"
            "OK:STARTED|displayId=$dexDisplayId|policy=${decision.mode.wire}|resetSec=${decision.periodicResetIntervalMs / 1000L}"
        } else {
            "OK:ALREADY_RUNNING|displayId=${targetDisplayId.get()}|recoveries=${recoveryCount.get()}|resets=${periodicResetCount.get()}"
        }
    }

    fun markStopped(note: String = "stopped"): String {
        running.set(false)
        periodicSchedule.cancel()
        lastStateNote = note
        return "OK:STOPPED|recoveries=${recoveryCount.get()}|confirmed=${confirmedRecoveries.get()}|resets=${periodicResetCount.get()}"
    }

    fun remainingResetSec(): Long =
        if (running.get() && periodicResetEnabled) periodicSchedule.remainingSec(elapsedMsProvider()) else -1L

    fun formatStatus(): String = buildString {
        append("running=").append(running.get())
        append("|displayId=").append(targetDisplayId.get())
        append("|platform=").append(platformVersion)
        append("|policy=").append(sanitize(policyMode))
        append("|policyReason=").append(sanitize(policyReason))
        append("|resetEnabled=").append(periodicResetEnabled)
        append("|resetRemSec=").append(remainingResetSec())
        append("|resets=").append(periodicResetCount.get())
        append("|resetOk=").append(periodicResetSuccess.get())
        append("|resetFail=").append(periodicResetFail.get())
        append("|lastResetReason=").append(sanitize(lastResetReason))
        append("|lastResetResult=").append(sanitize(lastResetResult))
        append("|recoveries=").append(recoveryCount.get())
        append("|confirmed=").append(confirmedRecoveries.get())
        append("|unconfirmed=").append(unconfirmedRecoveriesCount.get())
        append("|failed=").append(failedRecoveriesCount.get())
        append("|lastRecoveryMs=").append(lastRecoveryElapsedMs.get())
        append("|lastCheckMs=").append(lastCheckElapsedMs.get())
        append("|playback=").append(sanitize(lastPlaybackStatus))
        append("|vis=").append(sanitize(lastVisibility))
        append("|layer=").append(sanitize(lastLayerName))
        append("|frames=").append(lastValidFrames)
        append("|ns=").append(sanitize(lastPresentNs))
        append("|prevNs=").append(sanitize(prevPresentNs))
        append("|reason=").append(sanitize(lastRecoveryReason))
        append("|before=").append(sanitize(lastRecoveryBefore))
        append("|after=").append(sanitize(lastRecoveryAfter))
        append("|failReason=").append(sanitize(lastFailureReason))
        append("|logcat=").append(sanitize(lastLogcatEvidence))
        append("|api=").append(sanitize(lastApiProfile))
        append("|note=").append(sanitize(lastStateNote))
    }

    private fun sanitize(value: String): String =
        value.replace('|', ';').replace('\n', ' ').replace('\r', ' ').trim()
}

/**
 * Lightweight Shizuku UID 2000 daemon (`:dwp_guard_v2`) active ONLY on One UI below 9
 * (`0 < SEM_PLATFORM_INT < 180000`) when Samsung `which=9` APIs are verified compatible.
 *
 * Guarantees:
 * - Never runs on One UI 9+ (`SEM_PLATFORM_INT >= 180000`) or unknown One UI platform (`<= 0`).
 * - Runs independently of Activity (works when DexAdvanced UI is minimized or closed), with zero WakeLock.
 * - Executes a single monotonic 270-second periodic OFF->ON equivalent reinitialization (`CLEAR + REAPPLY`
 *   strictly on `which=9`, never altering UI switch, `stay_awake_demo_enabled`, phone wallpaper, or staged file).
 * - Uses fallback stall watchdog ONLY if playback stalls before the 270s mark: tries `NO_CLEAR`, verifies real
 *   SurfaceFlinger frame progression, and escalates to safe `CLEAR + REAPPLY` + frame verification if needed.
 * - Serializes periodic reset, watchdog recovery, and [stopGuard] via [operationLock] so no two mutations overlap.
 * - Cancels timer and exits immediately on disable, DeX disconnect, missing staged file, or lost ownership.
 */
class DexWallpaperGuardService @JvmOverloads constructor(
    @Suppress("unused") private val context: Context? = null,
) : IDexWallpaperGuard.Stub() {

    private val session = GuardSessionState(
        elapsedMsProvider = { SystemClock.elapsedRealtime() },
        periodicIntervalMs = OneUiPlaybackPolicy.PERIODIC_RESET_INTERVAL_MS,
    )
    private val running get() = session.running
    private val operationLock = Any()
    private val targetDisplayId get() = session.targetDisplayId
    private val periodicResetCount get() = session.periodicResetCount
    private val periodicResetSuccess get() = session.periodicResetSuccess
    private val periodicResetFail get() = session.periodicResetFail
    private val recoveryCount get() = session.recoveryCount
    private val confirmedRecoveries get() = session.confirmedRecoveries
    private val unconfirmedRecoveriesCount get() = session.unconfirmedRecoveriesCount
    private val failedRecoveriesCount get() = session.failedRecoveriesCount
    private val lastRecoveryElapsedMs get() = session.lastRecoveryElapsedMs
    private val lastCheckElapsedMs get() = session.lastCheckElapsedMs

    private var lastStateNote: String
        get() = session.lastStateNote
        set(value) { session.lastStateNote = value }
    private var lastPlaybackStatus: String
        get() = session.lastPlaybackStatus
        set(value) { session.lastPlaybackStatus = value }
    private var lastVisibility: String
        get() = session.lastVisibility
        set(value) { session.lastVisibility = value }
    private var lastLayerName: String
        get() = session.lastLayerName
        set(value) { session.lastLayerName = value }
    private var lastValidFrames: Int
        get() = session.lastValidFrames
        set(value) { session.lastValidFrames = value }
    private var lastPresentNs: String
        get() = session.lastPresentNs
        set(value) { session.lastPresentNs = value }
    private var prevPresentNsDiag: String
        get() = session.prevPresentNs
        set(value) { session.prevPresentNs = value }
    private var lastRecoveryReason: String
        get() = session.lastRecoveryReason
        set(value) { session.lastRecoveryReason = value }
    private var lastRecoveryBefore: String
        get() = session.lastRecoveryBefore
        set(value) { session.lastRecoveryBefore = value }
    private var lastRecoveryAfter: String
        get() = session.lastRecoveryAfter
        set(value) { session.lastRecoveryAfter = value }
    private var lastResetReason: String
        get() = session.lastResetReason
        set(value) { session.lastResetReason = value }
    private var lastResetResult: String
        get() = session.lastResetResult
        set(value) { session.lastResetResult = value }
    private var lastFailureReason: String
        get() = session.lastFailureReason
        set(value) { session.lastFailureReason = value }
    private var lastLogcatEvidence: String
        get() = session.lastLogcatEvidence
        set(value) { session.lastLogcatEvidence = value }
    private var lastApiProfile: String
        get() = session.lastApiProfile
        set(value) { session.lastApiProfile = value }

    @Volatile
    private var worker: Thread? = null

    override fun startGuard(dexDisplayId: Int): String {
        val platformVersion = OneUiPlaybackPolicy.readPlatformVersion()
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager()
        val apiProfile = wm?.let { SamsungWallpaperCompat.detectCapabilities(it) }
        val result = session.tryStart(
            dexDisplayId = dexDisplayId,
            watchdogEnabled = WallpaperLogic.WATCHDOG_ENABLED,
            platformVersion = platformVersion,
            apiProfile = apiProfile,
        )
        if (result.startsWith("OK:STARTED")) {
            appendLog("START displayId=$dexDisplayId platform=$platformVersion policy=${session.policyMode} resetEnabled=${session.periodicResetEnabled}")
            worker = Thread({ monitorLoop(platformVersion) }, "dwp_guard_v2_loop").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        } else if (result.startsWith("SKIPPED:")) {
            appendLog("SKIP_START displayId=$dexDisplayId platform=$platformVersion result=$result")
        }
        return result
    }

    override fun stopGuard(): String {
        running.set(false)
        val currentWorker = worker
        currentWorker?.interrupt()
        // Wait for any in-flight periodic reset or watchdog Binder call to finish before returning.
        val result = synchronized(operationLock) {
            session.markStopped("stopped")
        }
        runCatching { currentWorker?.join(800L) }
        worker = null
        appendLog("STOP")
        return result
    }

    override fun readStatus(): String = session.formatStatus()

    override fun destroy() {
        running.set(false)
        session.periodicSchedule.cancel()
        worker?.interrupt()
        synchronized(operationLock) {}
        exitProcess(0)
    }

    private fun monitorLoop(platformVersion: Int) {
        var cachedLayer = ""
        var prevPresentNs = ""
        var stallCount = 0
        var unconfirmedRecoveries = 0
        var consecutiveResetFailures = 0
        var noClearKnownIneffective = false
        var lastCheckDisplayId = -1

        try {
            while (running.get()) {
                val nowBeforeSleep = SystemClock.elapsedRealtime()
                val baseSleepMs = if (stallCount == 1) CONFIRM_INTERVAL_MS else HEALTHY_INTERVAL_MS
                val sleepMs = if (session.periodicResetEnabled && consecutiveResetFailures < MAX_CONSECUTIVE_RESET_FAILURES) {
                    session.periodicSchedule.computeNextSleepMs(nowBeforeSleep, baseSleepMs, minSleepMs = 1_000L)
                } else {
                    baseSleepMs
                }
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                }
                if (!running.get()) break

                val nowElapsed = SystemClock.elapsedRealtime()
                lastCheckElapsedMs.set(nowElapsed)

                val activeFile = File(WallpaperLogic.ACTIVE_VIDEO_PATH)
                if (!activeFile.isFile || activeFile.length() <= 0L) {
                    session.periodicSchedule.cancel()
                    lastStateNote = "exit:active_file_missing"
                    appendLog("EXIT active file missing")
                    break
                }

                val wm = SamsungWallpaperCompat.resolveIWallpaperManager()
                if (wm == null) {
                    lastStateNote = "skip:no_wm"
                    continue
                }

                val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
                lastApiProfile = apiProfile.toCompactSummary()
                val policy = OneUiPlaybackPolicy.resolve(platformVersion, apiProfile)
                session.policyMode = policy.mode.wire
                session.policyReason = policy.reason
                session.periodicResetEnabled = policy.periodicResetEnabled
                if (!policy.shouldRunGuardDaemon) {
                    session.periodicSchedule.cancel()
                    lastFailureReason = policy.reason
                    lastStateNote = "exit:${policy.reason}"
                    appendLog("EXIT policy disabled daemon: ${policy.toCompactSummary()}")
                    break
                }

                val desktopRes = SamsungWallpaperCompat.isDesktopMode(wm)
                if (desktopRes.isOk && desktopRes.value == false) {
                    session.periodicSchedule.cancel()
                    lastStateNote = "exit:desktop_mode_off"
                    appendLog("EXIT isDesktopMode=false")
                    break
                }

                val wpDisplayIdRes = SamsungWallpaperCompat.getDisplayId(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
                val activeDisplayId = when {
                    wpDisplayIdRes.isOk -> wpDisplayIdRes.value ?: -1
                    else -> targetDisplayId.get()
                }
                if (activeDisplayId <= 0) {
                    lastStateNote = "skip:no_wp_display"
                    stallCount = 0
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    continue
                }
                if (activeDisplayId != lastCheckDisplayId) {
                    lastCheckDisplayId = activeDisplayId
                    targetDisplayId.set(activeDisplayId)
                    cachedLayer = ""
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    stallCount = 0
                    unconfirmedRecoveries = 0
                    unconfirmedRecoveriesCount.set(0)
                    consecutiveResetFailures = 0
                    noClearKnownIneffective = false
                    if (policy.periodicResetEnabled && !session.periodicSchedule.isActive) {
                        session.periodicSchedule.start(nowElapsed)
                    }
                }

                val state = readOwnershipState(wm, activeFile)
                when (state.ownership) {
                    WallpaperOwnership.NOT_MANAGED -> {
                        session.periodicSchedule.cancel()
                        lastStateNote = "exit:not_owned(type=${state.dexType},status=${state.dexTypeStatus})"
                        appendLog("EXIT wallpaper no longer managed type=${state.dexType}(${state.dexTypeStatus}) path=${state.videoPath}")
                        break
                    }
                    WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE -> {
                        lastFailureReason = "ownership_unknown"
                        lastStateNote = "skip:ownership_unknown"
                        stallCount = 0
                        continue
                    }
                    WallpaperOwnership.MANAGED_ACTIVE -> Unit
                }

                val powerDump = runShell(arrayOf("dumpsys", "power"), maxLines = 250, maxChars = 20000)
                val wakefulness = FreezeDiagnostics.extractKeyValue(powerDump, "mWakefulness")
                val displayDump = runShell(arrayOf("dumpsys", "display"), maxLines = 1800, maxChars = 110000)
                val dexState = FreezeDiagnostics.extractDisplayState(displayDump, activeDisplayId)
                if (!FreezeDiagnostics.isDexScreenActive(dexState, wakefulness)) {
                    lastStateNote = "paused:screen(dex=$dexState,wake=$wakefulness)"
                    lastPlaybackStatus = "paused_screen"
                    stallCount = 0
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    continue
                }

                val winDump = runShell(arrayOf("dumpsys", "window", "windows"), maxLines = 3500, maxChars = 180000)
                val visibility = FreezeDiagnostics.extractWallpaperVisibility(winDump, activeDisplayId)
                lastVisibility = visibility.name
                if (visibility == WallpaperVisibility.HIDDEN_OR_OCCLUDED) {
                    lastStateNote = "paused:wallpaper_hidden"
                    lastPlaybackStatus = "paused_hidden"
                    stallCount = 0
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    continue
                }

                if (cachedLayer.isBlank()) {
                    cachedLayer = queryActiveWallpaperLayer()
                }
                lastLayerName = cachedLayer

                // 1) Periodic 270-second monotonic OFF->ON equivalent reset (only on One UI < 9 with safe API).
                if (policy.periodicResetEnabled &&
                    session.periodicSchedule.isDue(nowElapsed) &&
                    consecutiveResetFailures < MAX_CONSECUTIVE_RESET_FAILURES
                ) {
                    val beforeSample = if (cachedLayer.isNotBlank()) queryLatencySample(cachedLayer) else null
                    val beforeDiag = "type=${state.dexType}(${state.dexTypeStatus}),layer=${cachedLayer.ifBlank { "none" }},frames=${beforeSample?.validFrames ?: 0},ns=${beforeSample?.lastPresentNs ?: "none"}"
                    var reinitOutcome: MutationOutcome? = null
                    synchronized(operationLock) {
                        if (!running.get()) return@synchronized
                        // Re-verify preconditions right inside lock so we never overwrite another wallpaper.
                        val liveState = readOwnershipState(wm, activeFile)
                        if (liveState.ownership != WallpaperOwnership.MANAGED_ACTIVE) {
                            reinitOutcome = MutationOutcome(
                                ok = false,
                                confirmed = false,
                                code = "SKIPPED:NOT_OWNED",
                                detail = "ownership=${liveState.ownership.name}",
                            )
                        } else {
                            reinitOutcome = executeClearReapplyAndVerify(wm, activeFile)
                        }
                    }
                    val outcome = reinitOutcome ?: break
                    val finishElapsed = SystemClock.elapsedRealtime()
                    if (outcome.code == "SKIPPED:NOT_OWNED") {
                        session.periodicSchedule.cancel()
                        lastStateNote = "exit:not_owned_before_reset"
                        appendLog("EXIT ownership lost right before periodic reset")
                        break
                    }

                    val resetIdx = periodicResetCount.incrementAndGet()
                    lastResetReason = "periodic_270s#$resetIdx"
                    lastRecoveryReason = lastResetReason
                    lastRecoveryBefore = beforeDiag
                    lastRecoveryAfter = outcome.afterSummary
                    lastResetResult = outcome.shortSummary

                    if (outcome.ok && outcome.confirmed) {
                        periodicResetSuccess.incrementAndGet()
                        consecutiveResetFailures = 0
                        unconfirmedRecoveries = 0
                        unconfirmedRecoveriesCount.set(0)
                        lastFailureReason = "none"
                        cachedLayer = outcome.afterLayer
                        lastLayerName = cachedLayer
                        prevPresentNs = outcome.afterPresentNs
                        prevPresentNsDiag = prevPresentNs.ifBlank { "none" }
                        lastPresentNs = prevPresentNsDiag
                        lastValidFrames = outcome.afterFrames
                        lastPlaybackStatus = PlaybackCheckStatus.PLAYING.name
                        lastStateNote = "periodic_reset_ok#$resetIdx"
                    } else {
                        periodicResetFail.incrementAndGet()
                        consecutiveResetFailures++
                        lastFailureReason = outcome.failureReason
                        lastLogcatEvidence = captureCompactBqAndAutoReleaseLogcat()
                        cachedLayer = outcome.afterLayer
                        prevPresentNs = ""
                        prevPresentNsDiag = "none"
                        lastStateNote = if (consecutiveResetFailures >= MAX_CONSECUTIVE_RESET_FAILURES) {
                            "paused:max_reset_failures($consecutiveResetFailures)"
                        } else {
                            "periodic_reset_fail:${outcome.failureReason}"
                        }
                    }
                    stallCount = 0
                    session.periodicSchedule.resetCycle(finishElapsed)
                    appendLog("PERIODIC_RESET #$resetIdx displayId=$activeDisplayId confirmed=${outcome.confirmed} summary=${outcome.afterSummary}")
                    continue
                }

                // 2) Fallback watchdog stall check (if playback stalls BEFORE the 270s periodic reset mark).
                if (cachedLayer.isBlank()) {
                    lastStateNote = "skip:no_sf_layer"
                    lastPlaybackStatus = "unavailable"
                    stallCount = 0
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    continue
                }

                var sample = queryLatencySample(cachedLayer)
                var playback = FreezeDiagnostics.evaluatePlayback(prevPresentNs, sample)

                // Handle SurfaceFlinger layer recreation cleanly instead of treating an old dead layer as a stall.
                if (playback == PlaybackCheckStatus.STALLED || playback == PlaybackCheckStatus.INVALID_OR_UNAVAILABLE) {
                    val refreshedLayer = queryActiveWallpaperLayer()
                    if (refreshedLayer.isNotBlank() && refreshedLayer != cachedLayer) {
                        cachedLayer = refreshedLayer
                        lastLayerName = cachedLayer
                        sample = queryLatencySample(cachedLayer)
                        prevPresentNs = if (sample.validFormat && sample.validFrames > 0) sample.lastPresentNs else ""
                        prevPresentNsDiag = prevPresentNs.ifBlank { "none" }
                        lastValidFrames = sample.validFrames
                        lastPresentNs = sample.lastPresentNs
                        stallCount = 0
                        lastPlaybackStatus = PlaybackCheckStatus.BASELINE_RECORDED.name
                        lastStateNote = "layer_changed:rebaseline"
                        appendLog("LAYER_CHANGED displayId=$activeDisplayId newLayer=$cachedLayer frames=${sample.validFrames}")
                        continue
                    } else if (refreshedLayer.isBlank()) {
                        cachedLayer = ""
                        lastLayerName = ""
                        stallCount = 0
                        prevPresentNs = ""
                        prevPresentNsDiag = "none"
                        lastPlaybackStatus = "layer_lost"
                        lastStateNote = "skip:layer_lost"
                        continue
                    }
                }

                lastValidFrames = sample.validFrames
                lastPresentNs = sample.lastPresentNs
                lastPlaybackStatus = playback.name

                when (playback) {
                    PlaybackCheckStatus.INVALID_OR_UNAVAILABLE -> {
                        if (!sample.validFormat) {
                            cachedLayer = ""
                        }
                        stallCount = 0
                        lastStateNote = "skip:sf_invalid(fmt=${sample.validFormat},rows=${sample.dataRowCount})"
                        continue
                    }
                    PlaybackCheckStatus.BASELINE_RECORDED -> {
                        prevPresentNs = sample.lastPresentNs
                        prevPresentNsDiag = prevPresentNs
                        stallCount = 0
                        lastStateNote = "baseline:frames=${sample.validFrames}"
                        continue
                    }
                    PlaybackCheckStatus.PLAYING -> {
                        prevPresentNs = sample.lastPresentNs
                        prevPresentNsDiag = prevPresentNs
                        stallCount = 0
                        unconfirmedRecoveries = 0
                        unconfirmedRecoveriesCount.set(0)
                        lastStateNote = "playing:frames=${sample.validFrames}"
                        continue
                    }
                    PlaybackCheckStatus.STALLED -> {
                        stallCount++
                        lastStateNote = "stall#$stallCount:frames=${sample.validFrames},ns=${sample.lastPresentNs}"
                    }
                }

                val canRecover = FreezeDiagnostics.shouldTriggerRecovery(
                    stallCount = stallCount,
                    nowMs = nowElapsed,
                    lastRecoveryMs = lastRecoveryElapsedMs.get(),
                    consecutiveUnconfirmedRecoveries = unconfirmedRecoveries,
                    requiredStalls = REQUIRED_STALLS,
                    cooldownMs = RECOVERY_COOLDOWN_MS,
                    maxUnconfirmed = MAX_UNCONFIRMED_RECOVERIES,
                )
                if (!canRecover) {
                    if (unconfirmedRecoveries >= MAX_UNCONFIRMED_RECOVERIES) {
                        lastStateNote = "paused:max_unconfirmed($unconfirmedRecoveries)"
                    }
                    continue
                }

                if (recoveryCount.get() < MAX_DETAILED_CAPTURE_EVENTS) {
                    captureStallEvidence(activeDisplayId, cachedLayer, sample.validFrames, sample.lastPresentNs, prevPresentNs)
                }
                lastLogcatEvidence = captureCompactBqAndAutoReleaseLogcat()

                val reason = "stall#$stallCount(frames=${sample.validFrames},prevNs=$prevPresentNs,currNs=${sample.lastPresentNs})"
                val beforeDiag = "type=${state.dexType}(${state.dexTypeStatus}),path=managed,layer=$cachedLayer,frames=${sample.validFrames},ns=${sample.lastPresentNs}"

                var recoveryOutcome: MutationOutcome? = null
                synchronized(operationLock) {
                    if (!running.get()) return@synchronized
                    val liveState = readOwnershipState(wm, activeFile)
                    if (liveState.ownership != WallpaperOwnership.MANAGED_ACTIVE) {
                        recoveryOutcome = MutationOutcome(
                            ok = false,
                            confirmed = false,
                            code = "SKIPPED:NOT_OWNED",
                            detail = "ownership=${liveState.ownership.name}",
                        )
                    } else {
                        recoveryOutcome = executeWatchdogRecovery(wm, activeFile, tryNoClearFirst = !noClearKnownIneffective)
                    }
                }
                val finalOutcome = recoveryOutcome ?: break
                if (finalOutcome.code == "SKIPPED:NOT_OWNED") {
                    session.periodicSchedule.cancel()
                    lastStateNote = "exit:not_owned_before_recover"
                    break
                }
                if (finalOutcome.escalatedFromNoClear) {
                    noClearKnownIneffective = true
                }

                val finishElapsed = SystemClock.elapsedRealtime()
                lastRecoveryElapsedMs.set(finishElapsed)
                val count = recoveryCount.incrementAndGet()
                lastRecoveryReason = reason
                lastRecoveryBefore = beforeDiag
                lastRecoveryAfter = finalOutcome.afterSummary

                if (finalOutcome.ok && finalOutcome.confirmed) {
                    confirmedRecoveries.incrementAndGet()
                    unconfirmedRecoveries = 0
                    unconfirmedRecoveriesCount.set(0)
                    consecutiveResetFailures = 0
                    lastFailureReason = "none"
                    cachedLayer = finalOutcome.afterLayer
                    lastLayerName = cachedLayer
                    prevPresentNs = finalOutcome.afterPresentNs
                    prevPresentNsDiag = prevPresentNs.ifBlank { "none" }
                    lastPresentNs = prevPresentNsDiag
                    lastValidFrames = finalOutcome.afterFrames
                    lastPlaybackStatus = PlaybackCheckStatus.PLAYING.name
                    lastStateNote = "recovered_confirmed:${finalOutcome.code}"
                    // Reset 270s periodic timer after successful watchdog recovery so no duplicate reset fires soon.
                    if (policy.periodicResetEnabled) {
                        session.periodicSchedule.resetCycle(finishElapsed)
                    }
                } else {
                    unconfirmedRecoveries++
                    unconfirmedRecoveriesCount.set(unconfirmedRecoveries)
                    failedRecoveriesCount.incrementAndGet()
                    lastFailureReason = finalOutcome.failureReason
                    cachedLayer = finalOutcome.afterLayer
                    prevPresentNs = ""
                    prevPresentNsDiag = "none"
                    lastStateNote = if (unconfirmedRecoveries >= MAX_UNCONFIRMED_RECOVERIES) {
                        "paused:max_unconfirmed($unconfirmedRecoveries)"
                    } else {
                        "recovered_unconfirmed:${finalOutcome.failureReason}"
                    }
                }
                stallCount = 0
                appendLog("WATCHDOG_RECOVER #$count displayId=$activeDisplayId reason=$reason confirmed=${finalOutcome.confirmed} summary=${finalOutcome.afterSummary}")
            }
        } catch (t: Throwable) {
            lastFailureReason = "${t.javaClass.simpleName}:${t.message}"
            appendLog("LOOP_ERROR ${t.javaClass.simpleName}: ${t.message}")
            lastStateNote = "err:${t.javaClass.simpleName}"
        } finally {
            session.periodicSchedule.cancel()
            running.set(false)
            worker = null
            if (lastStateNote.startsWith("exit:")) {
                exitProcess(0)
            }
        }
    }

    private data class MutationOutcome(
        val ok: Boolean,
        val confirmed: Boolean,
        val code: String,
        val detail: String = "",
        val afterLayer: String = "",
        val afterFrames: Int = 0,
        val afterPresentNs: String = "none",
        val advanceMs: Long = 0L,
        val escalatedFromNoClear: Boolean = false,
    ) {
        val failureReason: String
            get() = if (ok && confirmed) "none" else "$code${if (detail.isNotBlank()) "($detail)" else ""}"

        val shortSummary: String
            get() = if (ok && confirmed) "$code:confirmed(+${advanceMs}ms)" else "$code:${if (confirmed) "ok" else "unconfirmed"}($detail)"

        val afterSummary: String
            get() = "result=$code,confirmed=$confirmed,layer=${afterLayer.ifBlank { "none" }},frames=$afterFrames,ns=$afterPresentNs,advMs=$advanceMs${if (detail.isNotBlank()) ",detail=$detail" else ""}"
    }

    private fun readOwnershipState(wm: Any, activeFile: File): ActiveVideoState {
        val dexTypeRes = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val videoPathRes = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        return ActiveVideoState(
            dexType = dexTypeRes.value ?: -1,
            dexTypeStatus = dexTypeRes.status.wire,
            dexTypeSignature = dexTypeRes.signature,
            videoPath = videoPathRes.value?.takeIf { it.isNotBlank() && it != "null" },
            videoPathStatus = videoPathRes.status.wire,
            stagedExists = activeFile.isFile && activeFile.length() > 0L,
            stagedSize = activeFile.length(),
        )
    }

    /**
     * Watchdog recovery sequence:
     * 1) Try `NO_CLEAR` if not yet proven ineffective, then verify real SurfaceFlinger frame progression.
     * 2) If `NO_CLEAR` fails or frames do not advance, immediately escalate to safe `CLEAR + REAPPLY` (`which=9`)
     *    and verify real SurfaceFlinger frame progression again.
     */
    private fun executeWatchdogRecovery(wm: Any, activeFile: File, tryNoClearFirst: Boolean): MutationOutcome {
        var escalated = false
        if (tryNoClearFirst) {
            val noClearRes = invokeNoClearResume(wm, activeFile)
            if (noClearRes.startsWith("OK:")) {
                val frameCheck = verifyPlaybackAfterMutation()
                if (frameCheck.confirmed) {
                    return MutationOutcome(
                        ok = true,
                        confirmed = true,
                        code = "OK:NO_CLEAR",
                        afterLayer = frameCheck.layer,
                        afterFrames = frameCheck.validFrames,
                        afterPresentNs = frameCheck.secondPresentNs,
                        advanceMs = frameCheck.advanceMs,
                    )
                }
                escalated = true
                appendLog("WATCHDOG_NO_CLEAR_UNCONFIRMED reason=${frameCheck.reason} -> escalating to CLEAR+REAPPLY")
            } else {
                escalated = true
                appendLog("WATCHDOG_NO_CLEAR_FAILED res=$noClearRes -> escalating to CLEAR+REAPPLY")
            }
        }
        val clearReapply = executeClearReapplyAndVerify(wm, activeFile)
        return clearReapply.copy(escalatedFromNoClear = escalated)
    }

    /**
     * Internal OFF -> ON equivalent reinitialization strictly for DeX (`which=9`):
     * - Preserves staged MP4 file (no transcoding, no file re-copy).
     * - Preserves UI toggle state and `stay_awake_demo_enabled` journal/value.
     * - Verifies phone wallpaper (`which=5`) is untouched before and after clear and reapply.
     * - Retries `setVideoWallpaper` once if `clearWallpaper` succeeded and first reapply failed.
     * - Confirms real playback via two SurfaceFlinger latency samples (`ns2 > ns1`).
     */
    private fun executeClearReapplyAndVerify(wm: Any, activeFile: File): MutationOutcome {
        val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
        if (!apiProfile.setVideoWallpaperSupported || !apiProfile.clearWallpaperSupported) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:UNSAFE_API",
                detail = "setVideo=${apiProfile.setVideoWallpaperSupported},clear=${apiProfile.clearWallpaperSupported}",
            )
        }
        val phoneBefore = SamsungWallpaperCompat.readPhoneSummary(wm)

        val clearRes = SamsungWallpaperCompat.clearDexWallpaper(wm)
        if (!clearRes.isOk) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:CLEAR_FAILED",
                detail = clearRes.error,
            )
        }

        Thread.sleep(REINIT_CLEAR_SETTLE_MS)
        if (SamsungWallpaperCompat.readPhoneSummary(wm) != phoneBefore) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:PHONE_CHANGED_AFTER_CLEAR",
            )
        }

        var setRes = invokeSetVideoForDex(wm, activeFile)
        if (!setRes.isOk) {
            // Safe recovery if clear succeeded but initial reapply raced with SystemUI teardown: retry once.
            appendLog("REINIT_APPLY_RETRY after error=${setRes.error}")
            Thread.sleep(REINIT_APPLY_RETRY_DELAY_MS)
            setRes = invokeSetVideoForDex(wm, activeFile)
        }
        if (!setRes.isOk) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:REAPPLY_FAILED_AFTER_CLEAR",
                detail = setRes.error,
            )
        }

        Thread.sleep(REINIT_POST_APPLY_SETTLE_MS)
        if (SamsungWallpaperCompat.readPhoneSummary(wm) != phoneBefore) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:PHONE_CHANGED_AFTER_REAPPLY",
            )
        }

        val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val afterPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        if (!SamsungWallpaperCompat.isVideoAppliedForDex(afterType, afterPath, activeFile.absolutePath)) {
            return MutationOutcome(
                ok = false,
                confirmed = false,
                code = "ERROR:STATE_MISMATCH_AFTER_REAPPLY",
                detail = "type=${afterType.value ?: -1}(${afterType.status.wire})",
            )
        }

        val frameCheck = verifyPlaybackAfterMutation()
        return MutationOutcome(
            ok = true,
            confirmed = frameCheck.confirmed,
            code = "OK:CLEAR_REAPPLY",
            detail = if (frameCheck.confirmed) "" else frameCheck.reason,
            afterLayer = frameCheck.layer,
            afterFrames = frameCheck.validFrames,
            afterPresentNs = frameCheck.secondPresentNs,
            advanceMs = frameCheck.advanceMs,
        )
    }

    private fun invokeSetVideoForDex(wm: Any, activeFile: File): ApiCallResult<Unit> =
        SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = activeFile.absolutePath,
            themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            videoFileName = activeFile.name,
            callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
            which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
            allowBackup = false,
        )

    private fun invokeNoClearResume(wm: Any, activeFile: File): String {
        val phoneBefore = SamsungWallpaperCompat.readPhoneSummary(wm)
        val setRes = invokeSetVideoForDex(wm, activeFile)
        if (!setRes.isOk) {
            val code = if (setRes.isApiMissing) "NO_SET_VIDEO_METHOD" else "SET_VIDEO"
            return "ERROR:$code:${setRes.error}"
        }
        Thread.sleep(500)
        if (SamsungWallpaperCompat.readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED"
        }
        val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val afterPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        return if (SamsungWallpaperCompat.isVideoAppliedForDex(afterType, afterPath, activeFile.absolutePath)) {
            "OK:NO_CLEAR(size=${activeFile.length()},type=${afterType.value ?: -1})"
        } else {
            "ERROR:STATE_MISMATCH(type=${afterType.value ?: -1},status=${afterType.status.wire})"
        }
    }

    /** Confirms genuine frame progression via SurfaceFlinger `--list` + two `--latency` samples. */
    private fun verifyPlaybackAfterMutation(): PostRecoveryFrameCheck {
        var layer = queryActiveWallpaperLayer()
        if (layer.isBlank()) {
            Thread.sleep(FRAME_VERIFY_INTERVAL_MS)
            layer = queryActiveWallpaperLayer()
        }
        if (layer.isBlank()) {
            return FreezeDiagnostics.verifyPostRecoveryFrames(
                afterLayer = "",
                sample1 = LatencyParseResult(false, -1L, 0, 0, "none"),
                sample2 = LatencyParseResult(false, -1L, 0, 0, "none"),
            )
        }
        val s1 = queryLatencySample(layer)
        Thread.sleep(FRAME_VERIFY_INTERVAL_MS)
        val refreshedLayer = queryActiveWallpaperLayer().ifBlank { layer }
        val s2 = queryLatencySample(refreshedLayer)
        var check = FreezeDiagnostics.verifyPostRecoveryFrames(refreshedLayer, s1, s2)
        if (!check.confirmed && (check.reason == "awaiting_second_frame" || check.reason == "timestamp_regressed")) {
            Thread.sleep(FRAME_VERIFY_INTERVAL_MS)
            val finalLayer = queryActiveWallpaperLayer().ifBlank { refreshedLayer }
            val s3 = queryLatencySample(finalLayer)
            check = FreezeDiagnostics.verifyPostRecoveryFrames(finalLayer, s2, s3)
        }
        return check
    }

    private fun queryActiveWallpaperLayer(): String {
        val sfList = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
        return FreezeDiagnostics.extractWallpaperLayerName(sfList).orEmpty()
    }

    private fun queryLatencySample(layer: String): LatencyParseResult {
        val latencyOut = runShell(
            arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer),
            maxLines = 140,
            maxChars = 16000,
        )
        return FreezeDiagnostics.parseLatency(latencyOut)
    }

    private fun captureCompactBqAndAutoReleaseLogcat(): String {
        val out = runShell(
            arrayOf(
                "logcat", "-d", "-b", "main,system", "-t", "500",
                "-s",
                "BufferQueueProducer:*",
                "ImageWallpaper:*",
                "ImageWallpaper_9:*",
                "VideoWallpaper:*",
            ),
            maxLines = 260,
            maxChars = 24000,
        )
        return FreezeDiagnostics.summarizeBufferQueueAndAutoRelease(out)
    }

    private fun captureStallEvidence(
        displayId: Int,
        layer: String,
        validFrames: Int,
        currNs: String,
        prevNs: String,
    ) {
        appendLog("STALL_EVIDENCE displayId=$displayId layer=$layer validFrames=$validFrames currNs=$currNs prevNs=$prevNs")
        val iwDump = runShell(
            arrayOf("dumpsys", "activity", "service", "com.android.systemui/.wallpapers.ImageWallpaper"),
            maxLines = 250,
            maxChars = 48000,
        )
        if (iwDump.isNotBlank()) {
            val compacted = FreezeDiagnostics.compactImageWallpaperDump(iwDump, maxChars = 4000)
            appendLog("IMAGE_WP_DUMP:\n$compacted")
            val pid = FreezeDiagnostics.extractServicePid(iwDump)
            if (pid != null && pid > 0) {
                val cmd = buildList {
                    add("logcat")
                    add("-d")
                    add("--pid=$pid")
                    add("-v")
                    add("time")
                    add("-t")
                    add("300")
                    for (tag in SYSUI_LOGCAT_SILENCED_TAGS) {
                        add("$tag:S")
                    }
                    add("*:V")
                }.toTypedArray()
                val pidLog = runShell(cmd, maxLines = 320, maxChars = 48000)
                val hits = pidLog.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("---") }
                    .toList()
                    .takeLast(60)
                if (hits.isNotEmpty()) {
                    appendLog("SYSUI_PID($pid)_LOGCAT:\n  ${hits.joinToString("\n  ")}")
                }
            }
        }
        val tagLog = runShell(
            arrayOf(
                "logcat", "-d", "-b", "main,system", "-v", "time", "-t", "2000",
                "-s",
                "ImageWallpaper:*",
                "VideoWallpaper:*",
                "SemWallpaperManagerService:*",
                "WallpaperManagerService:*",
                "BufferQueueProducer:*",
                "ExoPlayerImpl:*",
                "MediaPlayer:*",
            ),
            maxLines = 40,
            maxChars = 4000,
        )
        if (tagLog.isNotBlank()) {
            val tail = tagLog.lineSequence().filter { it.isNotBlank() }.toList().takeLast(20).joinToString("\n  ")
            appendLog("STALL_LOGCAT:\n  $tail")
        }
    }

    private fun appendLog(msg: String) {
        runCatching {
            val f = File(WallpaperLogic.GUARD_LOG_PATH)
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            val existing = if (f.isFile && f.length() > MAX_LOG_BYTES) {
                f.readLines().takeLast(60).joinToString("\n") + "\n"
            } else if (f.isFile) {
                f.readText()
            } else {
                ""
            }
            val updated = "$existing[$ts] $msg\n"
            f.writeText(updated)
            f.setReadable(true, false)
        }
    }

    private fun runShell(cmd: Array<String>, maxLines: Int = 200, maxChars: Int = 16000): String = runCatching {
        val proc = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        var lines = 0
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            while (lines < maxLines && out.length < maxChars) {
                val line = reader.readLine() ?: break
                out.appendLine(line)
                lines++
            }
        }
        proc.destroy()
        out.toString().trimEnd()
    }.getOrDefault("")

    companion object {
        internal val SYSUI_LOGCAT_SILENCED_TAGS = listOf(
            "CCodecConfig",
            "SurfaceControlRegistry",
            "BLASTBufferQueue_Java",
            "DisplayLifecycle",
            "MultiWindowEdgeDetector",
            "ShellDesktopMode",
            "WindowManagerShell",
            "TaskbarDelegate",
            "CentralSurfaces",
            "NavigationBarControllerImpl",
            "RecentTasksController",
            "ShellRecents",
            "ShellSplitScreen",
            "Resources",
            "ShellDragAndDrop",
            "Bubbles",
        )

        internal const val HEALTHY_INTERVAL_MS = 15_000L
        internal const val CONFIRM_INTERVAL_MS = 4_000L
        internal const val REQUIRED_STALLS = 2
        internal const val RECOVERY_COOLDOWN_MS = 60_000L
        internal const val MAX_UNCONFIRMED_RECOVERIES = 2
        internal const val MAX_CONSECUTIVE_RESET_FAILURES = 3
        internal const val REINIT_CLEAR_SETTLE_MS = 250L
        internal const val REINIT_APPLY_RETRY_DELAY_MS = 350L
        internal const val REINIT_POST_APPLY_SETTLE_MS = 650L
        internal const val FRAME_VERIFY_INTERVAL_MS = 800L
        private const val MAX_DETAILED_CAPTURE_EVENTS = 3
        private const val MAX_LOG_BYTES = 32_768L
    }
}
