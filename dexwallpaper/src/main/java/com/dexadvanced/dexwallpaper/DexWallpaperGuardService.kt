package com.dexadvanced.dexwallpaper

import android.content.Context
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
 * Lightweight Shizuku UID 2000 daemon (`:dwp_guard_v2`) that monitors the active DeX wallpaper layer
 * via `dumpsys SurfaceFlinger --latency` and recovers only after confirming a genuine frame stall.
 *
 * Design guarantees:
 * - Zero WakeLock, zero fake input, zero blind periodic reapply timer.
 * - Uses [SamsungWallpaperCompat] and [WallpaperLogic.evaluateOwnership] so `dexType=-1` with a
 *   verified managed DeX video path works reliably without false exits.
 * - Never treats missing/invalid/unavailable SurfaceFlinger data, occluded wallpaper, or display-off
 *   as a video stall.
 * - Recovers via no-clear `setVideoWallpaper(which=9)` only, preserving phone wallpaper and confirming
 *   subsequent frame progression after recovery.
 * - Serializes recovery calls against [stopGuard] so controller and watchdog never overlap.
 */
/** Pure JVM-testable state holder for [DexWallpaperGuardService] start/stop/status transitions. */
internal class GuardSessionState {
    val running = AtomicBoolean(false)
    val targetDisplayId = AtomicInteger(-1)
    val recoveryCount = AtomicInteger(0)
    val confirmedRecoveries = AtomicInteger(0)
    val unconfirmedRecoveriesCount = AtomicInteger(0)
    val lastRecoveryMs = AtomicLong(0L)
    val lastCheckMs = AtomicLong(0L)

    @Volatile var lastStateNote: String = "idle"
    @Volatile var lastPlaybackStatus: String = "idle"
    @Volatile var lastVisibility: String = "UNKNOWN"
    @Volatile var lastLayerName: String = ""
    @Volatile var lastValidFrames: Int = 0
    @Volatile var lastPresentNs: String = "none"
    @Volatile var lastRecoveryReason: String = "none"
    @Volatile var lastRecoveryBefore: String = "none"
    @Volatile var lastRecoveryAfter: String = "none"
    @Volatile var lastApiProfile: String = "unknown"

    fun tryStart(dexDisplayId: Int, watchdogEnabled: Boolean = WallpaperLogic.WATCHDOG_ENABLED): String {
        if (!watchdogEnabled) {
            lastStateNote = "disabled"
            return "SKIPPED:WATCHDOG_DISABLED"
        }
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"
        targetDisplayId.set(dexDisplayId)
        return if (running.compareAndSet(false, true)) {
            lastStateNote = "starting"
            "OK:STARTED|displayId=$dexDisplayId"
        } else {
            "OK:ALREADY_RUNNING|displayId=${targetDisplayId.get()}|recoveries=${recoveryCount.get()}"
        }
    }

    fun markStopped(): String {
        running.set(false)
        lastStateNote = "stopped"
        return "OK:STOPPED|recoveries=${recoveryCount.get()}|confirmed=${confirmedRecoveries.get()}"
    }

    fun formatStatus(): String = buildString {
        append("running=").append(running.get())
        append("|displayId=").append(targetDisplayId.get())
        append("|recoveries=").append(recoveryCount.get())
        append("|confirmed=").append(confirmedRecoveries.get())
        append("|unconfirmed=").append(unconfirmedRecoveriesCount.get())
        append("|lastRecoveryMs=").append(lastRecoveryMs.get())
        append("|lastCheckMs=").append(lastCheckMs.get())
        append("|playback=").append(sanitize(lastPlaybackStatus))
        append("|vis=").append(sanitize(lastVisibility))
        append("|layer=").append(sanitize(lastLayerName))
        append("|frames=").append(lastValidFrames)
        append("|ns=").append(sanitize(lastPresentNs))
        append("|reason=").append(sanitize(lastRecoveryReason))
        append("|before=").append(sanitize(lastRecoveryBefore))
        append("|after=").append(sanitize(lastRecoveryAfter))
        append("|api=").append(sanitize(lastApiProfile))
        append("|note=").append(sanitize(lastStateNote))
    }

    private fun sanitize(value: String): String =
        value.replace('|', ';').replace('\n', ' ').replace('\r', ' ').trim()
}

class DexWallpaperGuardService @JvmOverloads constructor(
    @Suppress("unused") private val context: Context? = null,
) : IDexWallpaperGuard.Stub() {

    private val session = GuardSessionState()
    private val running get() = session.running
    private val operationLock = Any()
    private val targetDisplayId get() = session.targetDisplayId
    private val recoveryCount get() = session.recoveryCount
    private val confirmedRecoveries get() = session.confirmedRecoveries
    private val unconfirmedRecoveriesCount get() = session.unconfirmedRecoveriesCount
    private val lastRecoveryMs get() = session.lastRecoveryMs
    private val lastCheckMs get() = session.lastCheckMs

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
    private var lastRecoveryReason: String
        get() = session.lastRecoveryReason
        set(value) { session.lastRecoveryReason = value }
    private var lastRecoveryBefore: String
        get() = session.lastRecoveryBefore
        set(value) { session.lastRecoveryBefore = value }
    private var lastRecoveryAfter: String
        get() = session.lastRecoveryAfter
        set(value) { session.lastRecoveryAfter = value }
    private var lastApiProfile: String
        get() = session.lastApiProfile
        set(value) { session.lastApiProfile = value }

    @Volatile
    private var worker: Thread? = null

    override fun startGuard(dexDisplayId: Int): String {
        val result = session.tryStart(dexDisplayId)
        if (result.startsWith("OK:STARTED")) {
            appendLog("START displayId=$dexDisplayId")
            worker = Thread({ monitorLoop() }, "dwp_guard_v2_loop").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
        }
        return result
    }

    override fun stopGuard(): String {
        running.set(false)
        val currentWorker = worker
        currentWorker?.interrupt()
        // Wait for any in-flight recovery Binder call to finish before returning to controller.
        val result = synchronized(operationLock) {
            session.markStopped()
        }
        runCatching { currentWorker?.join(500L) }
        worker = null
        appendLog("STOP")
        return result
    }

    override fun readStatus(): String = session.formatStatus()

    override fun destroy() {
        running.set(false)
        worker?.interrupt()
        synchronized(operationLock) {}
        exitProcess(0)
    }

    private fun monitorLoop() {
        var cachedLayer = ""
        var prevPresentNs = ""
        var stallCount = 0
        var unconfirmedRecoveries = 0
        var awaitingRecoveryConfirmation = false
        var lastRecoveryResult = ""
        var lastCheckDisplayId = -1

        try {
            while (running.get()) {
                val sleepMs = if (stallCount == 1) CONFIRM_INTERVAL_MS else HEALTHY_INTERVAL_MS
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    if (!running.get()) break
                }
                if (!running.get()) break

                val now = System.currentTimeMillis()
                lastCheckMs.set(now)

                val activeFile = File(WallpaperLogic.ACTIVE_VIDEO_PATH)
                if (!activeFile.isFile || activeFile.length() <= 0L) {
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
                if (!apiProfile.setVideoWallpaperSupported) {
                    lastStateNote = "exit:unsupported_api"
                    appendLog("EXIT unsupported setVideoWallpaper: ${apiProfile.setVideoWallpaperDetail}")
                    break
                }

                val desktopRes = SamsungWallpaperCompat.isDesktopMode(wm)
                if (desktopRes.isOk && desktopRes.value == false) {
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
                    continue
                }
                if (activeDisplayId != lastCheckDisplayId) {
                    lastCheckDisplayId = activeDisplayId
                    targetDisplayId.set(activeDisplayId)
                    cachedLayer = ""
                    prevPresentNs = ""
                    stallCount = 0
                    unconfirmedRecoveries = 0
                    unconfirmedRecoveriesCount.set(0)
                    awaitingRecoveryConfirmation = false
                }

                val dexTypeRes = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
                val videoPathRes = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
                val state = ActiveVideoState(
                    dexType = dexTypeRes.value ?: -1,
                    dexTypeStatus = dexTypeRes.status.wire,
                    dexTypeSignature = dexTypeRes.signature,
                    videoPath = videoPathRes.value?.takeIf { it.isNotBlank() && it != "null" },
                    videoPathStatus = videoPathRes.status.wire,
                    stagedExists = activeFile.isFile && activeFile.length() > 0L,
                    stagedSize = activeFile.length(),
                )
                when (state.ownership) {
                    WallpaperOwnership.NOT_MANAGED -> {
                        lastStateNote = "exit:not_owned(type=${state.dexType},status=${state.dexTypeStatus})"
                        appendLog("EXIT wallpaper no longer managed type=${state.dexType}(${state.dexTypeStatus}) path=${state.videoPath}")
                        break
                    }
                    WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE -> {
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
                    continue
                }

                if (cachedLayer.isBlank()) {
                    val sfList = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
                    cachedLayer = FreezeDiagnostics.extractWallpaperLayerName(sfList).orEmpty()
                }
                lastLayerName = cachedLayer
                if (cachedLayer.isBlank()) {
                    lastStateNote = "skip:no_sf_layer"
                    lastPlaybackStatus = "unavailable"
                    stallCount = 0
                    prevPresentNs = ""
                    continue
                }

                val latencyOut = runShell(
                    arrayOf("dumpsys", "SurfaceFlinger", "--latency", cachedLayer),
                    maxLines = 140,
                    maxChars = 16000,
                )
                val sample = FreezeDiagnostics.parseLatency(latencyOut)
                val playback = FreezeDiagnostics.evaluatePlayback(prevPresentNs, sample)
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
                        stallCount = 0
                        lastStateNote = "baseline:frames=${sample.validFrames}"
                        continue
                    }
                    PlaybackCheckStatus.PLAYING -> {
                        prevPresentNs = sample.lastPresentNs
                        stallCount = 0
                        unconfirmedRecoveries = 0
                        unconfirmedRecoveriesCount.set(0)
                        if (awaitingRecoveryConfirmation) {
                            awaitingRecoveryConfirmation = false
                            confirmedRecoveries.incrementAndGet()
                            lastRecoveryAfter = "result=$lastRecoveryResult,confirmed=true,type=${state.dexType},layer=$cachedLayer,frames=${sample.validFrames},ns=${sample.lastPresentNs}"
                            appendLog("RECOVER_CONFIRMED #${recoveryCount.get()} displayId=$activeDisplayId layer=$cachedLayer frames=${sample.validFrames} ns=${sample.lastPresentNs}")
                        }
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
                    nowMs = now,
                    lastRecoveryMs = lastRecoveryMs.get(),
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

                val reason = "stall#$stallCount(frames=${sample.validFrames},prevNs=$prevPresentNs,currNs=${sample.lastPresentNs})"
                val beforeDiag = "type=${state.dexType}(${state.dexTypeStatus}),path=managed,layer=$cachedLayer,frames=${sample.validFrames},ns=${sample.lastPresentNs}"

                var res: String? = null
                synchronized(operationLock) {
                    if (!running.get()) return@synchronized
                    res = invokeNoClearResume(wm, activeFile)
                }
                val finalRes = res ?: break

                lastRecoveryMs.set(System.currentTimeMillis())
                val count = recoveryCount.incrementAndGet()
                lastRecoveryReason = reason
                lastRecoveryBefore = beforeDiag
                lastRecoveryResult = finalRes
                awaitingRecoveryConfirmation = finalRes.startsWith("OK:")
                unconfirmedRecoveries++
                unconfirmedRecoveriesCount.set(unconfirmedRecoveries)
                lastRecoveryAfter = "result=$finalRes,confirmed=${if (awaitingRecoveryConfirmation) "pending" else "failed"}"
                cachedLayer = ""
                stallCount = 0
                prevPresentNs = ""
                lastStateNote = "recovered:$finalRes"
                appendLog("RECOVER #$count displayId=$activeDisplayId reason=$reason result=$finalRes")
            }
        } catch (t: Throwable) {
            appendLog("LOOP_ERROR ${t.javaClass.simpleName}: ${t.message}")
            lastStateNote = "err:${t.javaClass.simpleName}"
        } finally {
            running.set(false)
            worker = null
            if (lastStateNote.startsWith("exit:")) {
                exitProcess(0)
            }
        }
    }

    private fun invokeNoClearResume(wm: Any, activeFile: File): String {
        val phoneBefore = SamsungWallpaperCompat.readPhoneSummary(wm)
        val setRes = SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = activeFile.absolutePath,
            themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            videoFileName = activeFile.name,
            callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
            which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
            allowBackup = false,
        )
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

    private fun sanitizeField(value: String): String =
        value.replace('|', ';').replace('\n', ' ').replace('\r', ' ').trim()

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
        private const val MAX_DETAILED_CAPTURE_EVENTS = 3
        private const val MAX_LOG_BYTES = 32_768L
    }
}
