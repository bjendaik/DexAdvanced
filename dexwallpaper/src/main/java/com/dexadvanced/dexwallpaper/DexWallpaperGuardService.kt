package com.dexadvanced.dexwallpaper

import android.content.Context
import android.os.Bundle
import android.os.IBinder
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
 * Lightweight Shizuku UID 2000 daemon that watches the active DeX wallpaper layer
 * (`Wallpaper BBQ wrapper 9_desktop|system`) via `dumpsys SurfaceFlinger --latency`.
 *
 * Design guarantees:
 * - Zero WakeLock, zero fake input, zero system power-saving overrides.
 * - Zero blind periodic 5-minute reapply timer: only recovers after confirming real frame stall.
 * - Reuses `/data/local/tmp/dexwallpaper_active.mp4` directly (no re-encode, no clearWallpaper(9), no flicker).
 * - Exits cleanly if DeX disconnects, user switches wallpaper in Settings, active MP4 is deleted, or stopGuard() is called.
 */
class DexWallpaperGuardService @JvmOverloads constructor(
    @Suppress("unused") private val context: Context? = null,
) : IDexWallpaperGuard.Stub() {

    private val running = AtomicBoolean(false)
    private val targetDisplayId = AtomicInteger(-1)
    private val recoveryCount = AtomicInteger(0)
    private val lastRecoveryMs = AtomicLong(0L)
    private val lastCheckMs = AtomicLong(0L)
    @Volatile
    private var lastStateNote: String = "idle"
    @Volatile
    private var worker: Thread? = null

    override fun startGuard(dexDisplayId: Int): String {
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"
        targetDisplayId.set(dexDisplayId)
        if (running.compareAndSet(false, true)) {
            appendLog("START displayId=$dexDisplayId")
            worker = Thread({ monitorLoop() }, "dwp_guard_loop").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
                start()
            }
            return "OK:STARTED|displayId=$dexDisplayId"
        }
        return "OK:ALREADY_RUNNING|displayId=${targetDisplayId.get()}|recoveries=${recoveryCount.get()}"
    }

    override fun stopGuard(): String {
        running.set(false)
        worker?.interrupt()
        worker = null
        lastStateNote = "stopped"
        appendLog("STOP")
        return "OK:STOPPED|recoveries=${recoveryCount.get()}"
    }

    override fun readStatus(): String =
        "running=${running.get()}|displayId=${targetDisplayId.get()}|recoveries=${recoveryCount.get()}|" +
            "lastRecoveryMs=${lastRecoveryMs.get()}|lastCheckMs=${lastCheckMs.get()}|note=$lastStateNote"

    override fun destroy() {
        running.set(false)
        worker?.interrupt()
        exitProcess(0)
    }

    private fun monitorLoop() {
        var cachedLayer = ""
        var prevPresentNs = ""
        var stallCount = 0
        var unconfirmedRecoveries = 0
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

                val wm = resolveIWallpaperManager()
                if (wm == null) {
                    lastStateNote = "skip:no_wm"
                    continue
                }

                val isDesktop = callWpBool(wm, "isDesktopMode")
                if (!isDesktop) {
                    lastStateNote = "exit:desktop_mode_off"
                    appendLog("EXIT isDesktopMode=false")
                    break
                }

                val wpDisplayId = callWpInt1(wm, "getDisplayId", 9)
                if (wpDisplayId <= 0) {
                    lastStateNote = "skip:no_wp_display"
                    stallCount = 0
                    continue
                }
                if (wpDisplayId != lastCheckDisplayId) {
                    lastCheckDisplayId = wpDisplayId
                    targetDisplayId.set(wpDisplayId)
                    cachedLayer = ""
                    prevPresentNs = ""
                    stallCount = 0
                    unconfirmedRecoveries = 0
                }

                val dexType = callWpInt2(wm, "semGetWallpaperType", 9, 0)
                val videoPath = callWpString(wm, "getVideoFilePath", 9)
                if (dexType != 8 || !WallpaperLogic.isManagedVideoPath(videoPath)) {
                    lastStateNote = "exit:not_owned(type=$dexType)"
                    appendLog("EXIT wallpaper no longer managed type=$dexType path=$videoPath")
                    break
                }

                val powerDump = runShell(arrayOf("dumpsys", "power"), maxLines = 250, maxChars = 20000)
                val wakefulness = FreezeDiagnostics.extractKeyValue(powerDump, "mWakefulness")
                if (wakefulness.isNotBlank() && wakefulness != "Awake") {
                    lastStateNote = "paused:wakefulness=$wakefulness"
                    stallCount = 0
                    continue
                }

                val displayDump = runShell(arrayOf("dumpsys", "display"), maxLines = 1800, maxChars = 110000)
                val dexState = FreezeDiagnostics.extractDisplayState(displayDump, wpDisplayId)
                if (dexState.isNotBlank() && dexState != "ON") {
                    lastStateNote = "paused:display_$dexState"
                    stallCount = 0
                    continue
                }

                if (cachedLayer.isBlank()) {
                    val sfList = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
                    cachedLayer = FreezeDiagnostics.extractWallpaperLayerName(sfList).orEmpty()
                }
                if (cachedLayer.isBlank()) {
                    lastStateNote = "skip:no_sf_layer"
                    stallCount = 0
                    continue
                }

                val latencyOut = runShell(
                    arrayOf("dumpsys", "SurfaceFlinger", "--latency", cachedLayer),
                    maxLines = 140,
                    maxChars = 16000,
                )
                if (latencyOut.isBlank()) {
                    // Layer ID may have changed; re-discover on next cycle.
                    cachedLayer = ""
                    lastStateNote = "skip:empty_latency"
                    stallCount = 0
                    continue
                }

                val (validFrames, currPresentNs) = FreezeDiagnostics.summarizeLatency(latencyOut)
                val stalled = FreezeDiagnostics.isStallDetected(prevPresentNs, validFrames, currPresentNs)
                if (!stalled) {
                    prevPresentNs = currPresentNs
                    stallCount = 0
                    unconfirmedRecoveries = 0
                    lastStateNote = "playing:frames=$validFrames"
                    continue
                }

                stallCount++
                lastStateNote = "stall#$stallCount:frames=$validFrames,ns=$currPresentNs"

                val canRecover = FreezeDiagnostics.shouldTriggerRecovery(
                    stallCount = stallCount,
                    nowMs = now,
                    lastRecoveryMs = lastRecoveryMs.get(),
                    consecutiveUnconfirmedRecoveries = unconfirmedRecoveries,
                    requiredStalls = REQUIRED_STALLS,
                    cooldownMs = RECOVERY_COOLDOWN_MS,
                    maxUnconfirmed = MAX_UNCONFIRMED_RECOVERIES,
                )
                if (!canRecover) continue

                // Capture real Samsung ImageWallpaper evidence right at stall detection before resuming!
                if (recoveryCount.get() < MAX_DETAILED_CAPTURE_EVENTS) {
                    captureStallEvidence(wpDisplayId, cachedLayer, validFrames, currPresentNs, prevPresentNs)
                }

                // Try non-destructive which=9 wake/resume commands first (avoids black flash if accepted).
                val zeroFlashHit = tryZeroFlashCommands(wm, cachedLayer, phoneCheck = true)
                val res = if (zeroFlashHit != null) {
                    "OK:ZERO_FLASH($zeroFlashHit)"
                } else {
                    invokeNoClearResume(wm, activeFile)
                }
                lastRecoveryMs.set(System.currentTimeMillis())
                recoveryCount.incrementAndGet()
                stallCount = 0
                prevPresentNs = ""
                unconfirmedRecoveries++
                lastStateNote = "recovered:$res"
                appendLog("RECOVER #$recoveryCount displayId=$wpDisplayId result=$res")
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

    private fun tryZeroFlashCommands(wm: Any, layer: String, phoneCheck: Boolean): String? {
        val sendCmd = wm.javaClass.methods.firstOrNull {
            it.name == "semSendWallpaperCommand" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Int::class.javaPrimitiveType &&
                it.parameterTypes[1] == String::class.java &&
                it.parameterTypes[2] == Bundle::class.java
        } ?: return null

        val phoneBefore = if (phoneCheck) readPhoneSummary(wm) else ""
        for (cmd in ZERO_FLASH_COMMANDS) {
            if (!running.get()) return null
            val callRes = runCatching {
                sendCmd.invoke(wm, 9, cmd, Bundle())
                "OK"
            }.getOrElse { t ->
                val c = t.cause ?: t
                "ERR(${c.javaClass.simpleName}:${c.message})"
            }
            if (phoneCheck && readPhoneSummary(wm) != phoneBefore) {
                appendLog("ZERO_FLASH_ABORT cmd=$cmd reason=phone_changed")
                return null
            }
            try {
                Thread.sleep(2_000L)
            } catch (_: InterruptedException) {
                return null
            }
            val lat = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer), maxLines = 140, maxChars = 16000)
            val (vf, lastNs) = FreezeDiagnostics.summarizeLatency(lat)
            appendLog("ZERO_FLASH_TRY cmd=$cmd call=$callRes validFrames=$vf lastNs=$lastNs")
            if (vf > 0) {
                return "$cmd|frames=$vf"
            }
        }
        return null
    }

    private fun invokeNoClearResume(wm: Any, activeFile: File): String {
        val phoneBefore = readPhoneSummary(wm)
        val setVideoMethod = wm.javaClass.methods.firstOrNull {
            it.name == "setVideoWallpaper" && it.parameterTypes.size == 8
        } ?: return "ERROR:NO_SET_VIDEO_METHOD"

        val err = runCatching {
            setVideoMethod.invoke(
                wm,
                activeFile.absolutePath,
                "com.android.shell",
                activeFile.name,
                "com.android.shell",
                0, // userId = 0
                9, // which = FLAG_SYSTEM (1) | SEM_FLAG_DEX (8)
                false, // isPreloaded
                Bundle(),
            )
        }.exceptionOrNull()
        if (err != null) {
            val c = err.cause ?: err
            return "ERROR:SET_VIDEO:${c.javaClass.simpleName}:${c.message}"
        }
        Thread.sleep(500)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED"
        }
        val afterType = callWpInt2(wm, "semGetWallpaperType", 9, 0)
        val afterPath = callWpString(wm, "getVideoFilePath", 9)
        return if (afterType == 8 && afterPath == activeFile.absolutePath) {
            "OK:NO_CLEAR(size=${activeFile.length()})"
        } else {
            "ERROR:STATE_MISMATCH(type=$afterType)"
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
                val pidLog = runShell(
                    arrayOf(
                        "logcat", "-d", "--pid=$pid", "-v", "time",
                        "CCodecConfig:S",
                        "SurfaceControlRegistry:S",
                        "BLASTBufferQueue_Java:S",
                        "DisplayLifecycle:S",
                        "MultiWindowEdgeDetector:S",
                        "ShellDesktopMode:S",
                        "WindowManagerShell:S",
                        "TaskbarDelegate:S",
                        "CentralSurfaces:S",
                        "NavigationBarControllerImpl:S",
                        "*:V",
                    ),
                    maxLines = 4000,
                    maxChars = 300000,
                )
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

    private fun resolveIWallpaperManager(): Any? = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "wallpaper") as? IBinder ?: return null
        Class.forName("android.app.IWallpaperManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder)
    }.getOrNull()

    private fun callWpBool(wm: Any, name: String): Boolean = runCatching {
        wm.javaClass.getMethod(name).invoke(wm) as? Boolean ?: false
    }.getOrDefault(false)

    private fun callWpInt1(wm: Any, name: String, arg0: Int): Int = runCatching {
        wm.javaClass.getMethod(name, Int::class.javaPrimitiveType).invoke(wm, arg0) as? Int ?: -1
    }.getOrDefault(-1)

    private fun callWpInt2(wm: Any, name: String, arg0: Int, arg1: Int): Int = runCatching {
        wm.javaClass.getMethod(name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(wm, arg0, arg1) as? Int ?: -1
    }.getOrDefault(-1)

    private fun callWpString(wm: Any, name: String, arg0: Int): String = runCatching {
        wm.javaClass.getMethod(name, Int::class.javaPrimitiveType).invoke(wm, arg0) as? String ?: ""
    }.getOrDefault("")

    private fun readPhoneSummary(wm: Any): String {
        val t = callWpInt2(wm, "semGetWallpaperType", 5, 0)
        val c = runCatching {
            wm.javaClass.getMethod("semGetWallpaperComponent", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .invoke(wm, 5, 0)?.toString()
        }.getOrNull().orEmpty()
        return "type=$t comp=$c"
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
        internal val ZERO_FLASH_COMMANDS = listOf(
            "android.wallpaper.wakingup",
            "android.wallpaper.reapply",
            "android.wallpaper.keyguardgoingaway",
            "com.samsung.android.wallpaper.resume",
            "samsung.android.wallpaper.resume",
        )

        private const val HEALTHY_INTERVAL_MS = 15_000L
        private const val CONFIRM_INTERVAL_MS = 4_000L
        private const val REQUIRED_STALLS = 2
        private const val RECOVERY_COOLDOWN_MS = 60_000L
        private const val MAX_UNCONFIRMED_RECOVERIES = 2
        private const val MAX_DETAILED_CAPTURE_EVENTS = 3
        private const val MAX_LOG_BYTES = 32_768L
    }
}
