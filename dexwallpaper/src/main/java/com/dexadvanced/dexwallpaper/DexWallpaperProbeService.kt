package com.dexadvanced.dexwallpaper

import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.view.WindowManager
import com.dexadvanced.shizuku.SamsungDexSession
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Modifier
import kotlin.system.exitProcess

/**
 * Shizuku UserService (UID 2000) used strictly for POC capability inspection on real firmware.
 * Performs no persistent system modifications and never alters the user's wallpaper.
 */
class DexWallpaperProbeService @JvmOverloads constructor(
    private val context: Context? = null,
) : IDexWallpaperProbe.Stub() {

    override fun runReadOnlyProbe(dexDisplayId: Int): String {
        val sb = StringBuilder()
        val nowWall = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
        val elapsedMs = android.os.SystemClock.elapsedRealtime()
        val uptimeMs = android.os.SystemClock.uptimeMillis()

        val platformVersion = OneUiPlaybackPolicy.readPlatformVersion()
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager()
        val apiProfile = wm?.let { SamsungWallpaperCompat.detectCapabilities(it) }
        val policy = OneUiPlaybackPolicy.resolve(platformVersion, apiProfile)

        sb.appendLine("=== Shizuku UID 2000 Probe (0.2.4-dev.2) ===")
        sb.appendLine("timestamp=$nowWall elapsedRealtimeMs=$elapsedMs uptimeMs=$uptimeMs")
        sb.appendLine("uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT}")
        sb.appendLine("desktopmode=${SamsungDexSession.state()}")
        sb.appendLine("oneui=${readProp("ro.build.version.oneui")} platform=$platformVersion")
        sb.appendLine("policy=${policy.toCompactSummary()}")
        sb.appendLine("displayId.requested=$dexDisplayId")
        sb.appendLine("watchdog.enabled=${policy.watchdogEnabled} periodicReset=${policy.periodicResetEnabled}")

        val liveStayAwake = readGlobalSettingRaw(StayAwakeDemoPolicy.SETTING_KEY)
        sb.appendLine("stay_awake_demo_enabled.live=$liveStayAwake")

        sb.appendLine("api.profile=${apiProfile?.toCompactSummary() ?: "NO_WM"}")
        sb.appendLine("api.setVideoDetail=${apiProfile?.setVideoWallpaperDetail ?: "NO_WM"}")

        val stagedFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val stagedExists = stagedFile.isFile
        val stagedSize = if (stagedExists) stagedFile.length() else 0L
        val stagedModified = if (stagedExists) {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(stagedFile.lastModified()))
        } else {
            "missing"
        }

        val dexTypeRes = wm?.let { SamsungWallpaperCompat.semGetWallpaperType(it, SamsungWallpaperCompat.WHICH_DEX_SYSTEM) }
        val videoPathRes = wm?.let { SamsungWallpaperCompat.getVideoFilePath(it, SamsungWallpaperCompat.WHICH_DEX_SYSTEM) }
        val isVideoRes = wm?.let { SamsungWallpaperCompat.isVideoWallpaper(it) }
        val hasVideoRes = wm?.let { SamsungWallpaperCompat.hasVideoWallpaper(it) }
        val dexType = dexTypeRes?.value ?: -1
        val videoPath = videoPathRes?.value.orEmpty()
        val isVideoWp = isVideoRes?.toDiagnosticString() ?: "NO_WM"
        val hasVideoWp = hasVideoRes?.toDiagnosticString() ?: "NO_WM"
        val phoneSummary = wm?.let { readPhoneSummary(it) } ?: "NO_WM"

        sb.appendLine("\n--- Active MP4 cache ---")
        sb.appendLine("path=${stagedFile.absolutePath} exists=$stagedExists size=$stagedSize lastModified=$stagedModified")

        sb.appendLine("\n--- Auto-recovery guard log (${WallpaperLogic.GUARD_LOG_PATH}) ---")
        val guardLogFile = java.io.File(WallpaperLogic.GUARD_LOG_PATH)
        if (guardLogFile.isFile && guardLogFile.length() > 0L) {
            sb.appendLine(runCatching { guardLogFile.readLines().takeLast(80).joinToString("\n") }.getOrDefault("(unreadable)"))
        } else {
            sb.appendLine("(no guard events recorded yet)")
        }

        sb.appendLine("\n--- IWallpaperManager read-only state (phone=5, dex=9) ---")
        sb.appendLine("phone(which=5) $phoneSummary")
        sb.appendLine("dex.semGetWallpaperType=${dexTypeRes?.toDiagnosticString() ?: "NO_WM"}")
        sb.appendLine("dex.getVideoFilePath=${videoPathRes?.toDiagnosticString() ?: "NO_WM"}")
        sb.appendLine(readDexWallpaperViaBinder())

        sb.appendLine("\n--- IWallpaperManager video/command/ambient/loop methods ---")
        sb.appendLine(inspectWallpaperControlSignatures())

        sb.appendLine("\n--- dumpsys wallpaper (DEX WallpaperDataManager block) ---")
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1800, maxChars = 120000)
        val dexWpSection = extractDexWallpaperSection(wpDump)
        sb.appendLine(dexWpSection)
        val lastDiedTime = extractLastField(dexWpSection, "mLastDiedTime")
        val engineSummary = extractEngineSummary(dexWpSection)

        sb.appendLine("\n--- dumpsys display (state summary) ---")
        val displayDump = runShell(arrayOf("dumpsys", "display"), maxLines = 3000, maxChars = 160000)
        val displaySummary = filterInterestingLines(
            displayDump,
            listOf(
                "DisplayDeviceInfo{",
                "mDisplayId=",
                "mState=",
                "mCommittedState=",
                "mScreenState=",
                "mActualState=",
                "Display Power:",
                "mDoze",
                "mBrightness=",
                "mRefreshRate",
                "mActiveModeId=",
                "mBaseDisplayInfo=",
            ),
            maxLines = 70,
        )
        sb.appendLine(displaySummary.ifBlank { "(no matching display lines)" })
        val display0State = FreezeDiagnostics.extractDisplayState(displayDump, 0)
        val dexDisplayState = if (dexDisplayId > 0) FreezeDiagnostics.extractDisplayState(displayDump, dexDisplayId) else "none"

        sb.appendLine("\n--- dumpsys power (wake/idle/timeout summary) ---")
        val powerDump = runShell(arrayOf("dumpsys", "power"), maxLines = 1500, maxChars = 90000)
        val powerSummary = filterInterestingLines(
            powerDump,
            listOf(
                "mWakefulness=",
                "mInteractive=",
                "mHoldingWakeLockSuspendBlocker=",
                "mHoldingDisplaySuspendBlocker=",
                "mDeviceIdleMode=",
                "mLightDeviceIdleMode=",
                "mLowPowerModeEnabled=",
                "mScreenOffTimeoutSetting=",
                "mSleepTimeoutSetting=",
                "mUserActivityTimeoutOverrideFromWindowManager=",
                "mLastUserActivityTime=",
                "mLastSleepTime=",
                "mLastWakeTime=",
                "mHalAutoSuspendModeEnabled=",
                "Display Power:",
                "Power Group",
                "mState=",
            ),
            maxLines = 60,
        )
        sb.appendLine(powerSummary.ifBlank { "(no matching power lines)" })
        val wakefulness = FreezeDiagnostics.extractKeyValue(powerDump, "mWakefulness")
        val interactive = FreezeDiagnostics.extractKeyValue(powerDump, "mInteractive")
        val deviceIdleMode = FreezeDiagnostics.extractKeyValue(powerDump, "mDeviceIdleMode")
        val lowPowerMode = FreezeDiagnostics.extractKeyValue(powerDump, "mLowPowerModeEnabled")
        val screenOffTimeout = FreezeDiagnostics.extractKeyValue(powerDump, "mScreenOffTimeoutSetting")
        val lastUserActivity = extractLineContaining(powerDump, "mLastUserActivityTime=")
        val dexDisplayPowerState = extractDexDisplayPowerState(powerDump, dexDisplayId)

        sb.appendLine("\n--- dumpsys deviceidle (concise) ---")
        val idleDump = runShell(arrayOf("dumpsys", "deviceidle"), maxLines = 150, maxChars = 12000)
        sb.appendLine(
            filterInterestingLines(
                idleDump,
                listOf("mState=", "mLightState=", "mScreenOn=", "mDeepEnabled=", "mLightEnabled=", "mForceIdle=", "mCharging="),
                maxLines = 20,
            ).ifBlank { "(no matching deviceidle lines)" },
        )

        sb.appendLine("\n--- WindowManager wallpaper layers (displayId=$dexDisplayId) ---")
        val winDump = runShell(arrayOf("dumpsys", "window", "windows"), maxLines = 4500, maxChars = 220000)
        sb.appendLine(
            filterInterestingLines(
                winDump,
                listOf("ty=WALLPAPER", "mIsWallpaper=true", "ImageWallpaper", "mWallpaperToken", "mHasSurface=", "mViewVisibility=", "mShown=", "WallpaperService-", "displayId=$dexDisplayId mSession"),
                maxLines = 50,
            ).ifBlank { "(no matching window lines)" },
        )

        sb.appendLine("\n--- SurfaceFlinger --list (wallpaper/video layers) ---")
        val sfList = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
        val sfHits = filterInterestingLines(
            sfList,
            listOf("wallpaper", "video", "imagewallpaper"),
            maxLines = 35,
        )
        sb.appendLine(sfHits.ifBlank { "(no matching layers)" })

        val sfLayerName = FreezeDiagnostics.extractWallpaperLayerName(sfList).orEmpty()
        var sfValidFrames = 0
        var sfLastPresentNs = "none"
        sb.appendLine("\n--- SurfaceFlinger --latency (active DeX wallpaper layer) ---")
        if (sfLayerName.isNotBlank()) {
            val latencyOut = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--latency", sfLayerName), maxLines = 140, maxChars = 16000)
            val parsed = FreezeDiagnostics.summarizeLatency(latencyOut)
            sfValidFrames = parsed.first
            sfLastPresentNs = parsed.second
            sb.appendLine("layer=$sfLayerName validFrames=$sfValidFrames lastPresentNs=$sfLastPresentNs")
            if (sfValidFrames == 0 && latencyOut.isNotBlank()) {
                sb.appendLine("raw.head=${latencyOut.lineSequence().take(6).joinToString(" | ")}")
            }
        } else {
            sb.appendLine("(no active wallpaper BBQ layer found)")
        }

        sb.appendLine("\n--- dumpsys media.player (filtered) ---")
        val mediaPlayerDump = runShell(arrayOf("dumpsys", "media.player"), maxLines = 600, maxChars = 40000)
        val mediaPlayerHits = filterInterestingLines(
            mediaPlayerDump,
            listOf("client", "pid", "systemui", "dexwallpaper", "video", "avc", "state", "pause", "stop", "loop", "error", "duration", "position", "surface", "timeout"),
            maxLines = 40,
        )
        sb.appendLine(mediaPlayerHits.ifBlank { "(no active media.player matches)" })
        val mediaPlayerSummary = mediaPlayerHits.lineSequence().take(3).joinToString(" ; ").take(160)

        sb.appendLine("\n--- dumpsys media.codec (filtered) ---")
        val mediaCodecDump = runShell(arrayOf("dumpsys", "media.codec"), maxLines = 400, maxChars = 30000)
        sb.appendLine(
            filterInterestingLines(
                mediaCodecDump,
                listOf("video", "avc", "hevc", "c2.", "decoder", "systemui", "error", "state", "client"),
                maxLines = 30,
            ).ifBlank { "(no media.codec matches)" },
        )

        sb.appendLine("\n--- dumpsys media.metrics (recent video/codec/wallpaper) ---")
        val mediaMetricsDump = runShell(arrayOf("dumpsys", "media.metrics"), maxLines = 800, maxChars = 60000)
        val metricLines = mediaMetricsDump.lineSequence()
            .map { it.trim() }
            .filter { line ->
                val low = line.lowercase()
                listOf("video", "avc", "hevc", "codec", "mediaplayer", "systemui", "wallpaper", "dexwallpaper", "pause", "timeout", "error")
                    .any { low.contains(it) }
            }
            .toList()
        sb.appendLine(metricLines.takeLast(30).joinToString("\n").ifBlank { "(no media.metrics matches)" })

        sb.appendLine("\n--- dumpsys activity service com.android.systemui/.wallpapers.ImageWallpaper (compacted) ---")
        val iwServiceDump = runShell(
            arrayOf("dumpsys", "activity", "service", "com.android.systemui/.wallpapers.ImageWallpaper"),
            maxLines = 400,
            maxChars = 64000,
        )
        sb.appendLine(
            if (iwServiceDump.isNotBlank()) {
                FreezeDiagnostics.compactImageWallpaperDump(iwServiceDump, maxChars = 12000)
            } else {
                "(empty ImageWallpaper service dump)"
            },
        )
        val sysuiPid = FreezeDiagnostics.extractServicePid(iwServiceDump)
        if (sysuiPid != null && sysuiPid > 0) {
            sb.appendLine("\n--- logcat (SystemUI pid=$sysuiPid, tail=400, spam silenced) ---")
            val cmd = buildList {
                add("logcat")
                add("-d")
                add("--pid=$sysuiPid")
                add("-v")
                add("time")
                add("-t")
                add("400")
                for (tag in DexWallpaperGuardService.SYSUI_LOGCAT_SILENCED_TAGS) {
                    add("$tag:S")
                }
                add("*:V")
            }.toTypedArray()
            val pidLog = runShell(cmd, maxLines = 420, maxChars = 64000)
            val pidHits = pidLog.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("---") }
                .toList()
                .takeLast(120)
            sb.appendLine(pidHits.joinToString("\n").ifBlank { "(no matching SystemUI PID logcat lines)" })
        }

        sb.appendLine("\n--- settings (system/secure/global wallpaper/dex/video) ---")
        val sKeys = listOf("wallpaper", "dex_mode", "desktop", "video_wall", "timeout", "stay_awake_demo")
        for (ns in listOf("system", "secure", "global")) {
            val out = runShell(arrayOf("settings", "list", ns), maxLines = 600, maxChars = 40000)
            val hits = filterInterestingLines(out, sKeys, maxLines = 25)
            if (hits.isNotBlank()) {
                sb.appendLine("[$ns]")
                sb.appendLine(hits)
            }
        }

        sb.appendLine("\n--- logcat (native tag filter across ring buffer) ---")
        val lcTagged = runShell(
            arrayOf(
                "logcat", "-d", "-b", "main,system", "-v", "time",
                "-s",
                "ImageWallpaper:*",
                "VideoWallpaper:*",
                "SemWallpaperManagerService:*",
                "WallpaperManagerService:*",
                "ExoPlayerImpl:*",
                "MediaPlayer:*",
                "NuPlayerDriver:*",
            ),
            maxLines = 250,
            maxChars = 32000,
        )
        val lcTaggedTail = lcTagged.lineSequence().filter { it.isNotBlank() }.toList().takeLast(120).joinToString("\n")
        sb.appendLine(lcTaggedTail.ifBlank { "(no matching tag-filtered logcat lines)" })

        sb.appendLine("\n--- logcat (main,system tail 1200, wallpaper/video/codec/power/timeout) ---")
        val lc = runShell(arrayOf("logcat", "-d", "-b", "main,system", "-v", "time", "-t", "1200"), maxLines = 1250, maxChars = 180000)
        val lcHits = filterFreezeLogcat(lc, maxLines = 60)
        sb.appendLine(lcHits.ifBlank { "(no matching logcat lines)" })

        val snapshot = FreezeSnapshot(
            timestamp = nowWall,
            elapsedRealtimeMs = elapsedMs,
            uptimeMs = uptimeMs,
            dexDisplayId = dexDisplayId,
            dexType = dexType,
            videoPath = videoPath,
            isVideoWallpaper = isVideoWp,
            hasVideoWallpaper = hasVideoWp,
            stagedSize = stagedSize,
            phoneSummary = phoneSummary,
            lastDiedTime = lastDiedTime,
            engineSummary = engineSummary,
            display0State = display0State,
            dexDisplayState = dexDisplayState,
            wakefulness = wakefulness,
            interactive = interactive,
            deviceIdleMode = deviceIdleMode,
            lowPowerMode = lowPowerMode,
            screenOffTimeoutMs = screenOffTimeout,
            lastUserActivity = lastUserActivity,
            dexDisplayPowerState = dexDisplayPowerState,
            sfLayerName = sfLayerName,
            sfLastPresentNs = sfLastPresentNs,
            sfValidFrames = sfValidFrames,
            mediaPlayerState = mediaPlayerSummary,
        )
        sb.appendLine("\n${FreezeDiagnostics.META_BEGIN}")
        sb.appendLine(FreezeDiagnostics.serializeSnapshot(snapshot))
        sb.appendLine(FreezeDiagnostics.META_END)

        return sb.toString()
    }

    override fun testDexWallpaperPermissionGate(dexDisplayId: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== IWallpaperManager API Signatures & Layer Check (read-only) ===")
        sb.appendLine("dexDisplayId=$dexDisplayId")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()

        val filters = listOf("backup", "getWallpaper", "setWallpaper", "clearWallpaper", "setVideo", "semSetUri")
        sb.appendLine("\n[1] Matching IWallpaperManager methods:")
        runCatching {
            val iface = Class.forName("android.app.IWallpaperManager")
            iface.declaredMethods
                .filter { m -> filters.any { key -> m.name.contains(key, ignoreCase = true) } }
                .map { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}" }
                .sorted()
                .forEach { sb.appendLine(it) }
        }.onFailure {
            sb.appendLine("ERROR: ${it.javaClass.simpleName}: ${it.message}")
        }

        sb.appendLine("\n[2] Current phone (which=5) and DeX (which=9) state (unchanged):")
        appendWhich9AndPhoneCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        return sb.toString()
    }

    override fun testLiveComponentOnDex(dexDisplayId: Int, componentFlat: String): String {
        val sb = StringBuilder()
        sb.appendLine("=== Live WallpaperService Test on DeX (which=9, displayId=$dexDisplayId) ===")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()
        val target = android.content.ComponentName.unflattenFromString(componentFlat)
            ?: return sb.appendLine("FAILED: invalid component '$componentFlat'").toString()

        val backupKey = backupDexWallpaper(sb, wm)
        val hasFileBackup = java.io.File(BACKUP_IMAGE_PATH).let { it.isFile && it.length() > 0L }
        sb.appendLine("backupKey=$backupKey hasFileBackup=$hasFileBackup")
        if (backupKey < 0 && !hasFileBackup) {
            sb.appendLine("backup=unavailable (restore will use clearWallpaper(which=9) or DeX Settings)")
        }

        runCatching {
            val desc = buildWallpaperDescription(target)
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "setWallpaperComponentChecked" && it.parameterTypes.size == 5
            } ?: error("setWallpaperComponentChecked not found")
            method.invoke(wm, desc, "com.android.shell", 9, 0, null)
            sb.appendLine("CALL_OK: setWallpaperComponentChecked($componentFlat, which=9, userId=0)")
        }.onFailure { t ->
            val cause = t.cause ?: t
            sb.appendLine("CALL_ERROR: ${cause.javaClass.simpleName}: ${cause.message}")
        }

        Thread.sleep(1500)
        appendWhich9AndPhoneCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1200, maxChars = 80000)
        sb.appendLine("\n--- Post-test DEX WallpaperDataManager ---")
        sb.appendLine(extractDexWallpaperSection(wpDump))
        return sb.toString()
    }

    override fun testNativeVideoOnDex(dexDisplayId: Int, videoPath: String): String {
        val sb = StringBuilder()
        sb.appendLine("=== Samsung Native setVideoWallpaper Test on DeX (which=9, displayId=$dexDisplayId) ===")
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()
        val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
        sb.appendLine("api.profile=${apiProfile.toCompactSummary()}")
        sb.appendLine("api.setVideoDetail=${apiProfile.setVideoWallpaperDetail}")
        if (!apiProfile.setVideoWallpaperSupported) {
            return sb.appendLine("FAILED: unsupported setVideoWallpaper signature(s): ${apiProfile.setVideoWallpaperDetail}").toString()
        }

        val src = java.io.File(videoPath)
        if (!src.isFile || src.length() <= 0L) {
            return sb.appendLine("FAILED: video file unreadable from UID 2000: $videoPath").toString()
        }

        val staged = java.io.File(STAGED_VIDEO_PATH)
        runCatching {
            src.copyTo(staged, overwrite = true)
            staged.setReadable(true, false)
            runShell(arrayOf("chmod", "644", staged.absolutePath), maxLines = 5, maxChars = 200)
        }.onFailure {
            return sb.appendLine("FAILED: stage copy error: ${it.javaClass.simpleName}: ${it.message}").toString()
        }

        val phoneBefore = readPhoneSummary(wm)
        sb.appendLine("phone.before=$phoneBefore")
        sb.appendLine("staged=${staged.absolutePath} (${staged.length()} bytes) orig=$videoPath")

        data class VideoCall(
            val label: String,
            val path: String,
            val pkg: String?,
            val fileName: String?,
            val callingPkg: String,
            val userId: Int,
            val which: Int,
            val allowBackup: Boolean,
        )

        val attempts = listOf(
            VideoCall("A1(staged,shell,name,user=0,which=9,false)", staged.absolutePath, "com.android.shell", staged.name, "com.android.shell", 0, 9, false),
            VideoCall("A2(staged,null,null,user=0,which=9,false)", staged.absolutePath, null, null, "com.android.shell", 0, 9, false),
            VideoCall("A3(orig,null,null,user=0,which=9,false)", src.absolutePath, null, null, "com.android.shell", 0, 9, false),
            VideoCall("A4(staged,shell,name,user=0,which=9,true)", staged.absolutePath, "com.android.shell", staged.name, "com.android.shell", 0, 9, true),
        )

        var applied = false
        for (a in attempts) {
            val callRes = SamsungWallpaperCompat.setVideoWallpaper(
                wm = wm,
                videoFilePath = a.path,
                themePackage = a.pkg,
                videoFileName = a.fileName,
                callingPackage = a.callingPkg,
                userId = a.userId,
                which = a.which,
                allowBackup = a.allowBackup,
            )
            Thread.sleep(900)
            val wpTypeRes = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
            val vidPathRes = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
            val isVidRes = SamsungWallpaperCompat.isVideoWallpaper(wm)
            val hasVidRes = SamsungWallpaperCompat.hasVideoWallpaper(wm)
            sb.appendLine(
                "${a.label} -> ${callRes.toDiagnosticString()} | type(9)=${wpTypeRes.toDiagnosticString()} " +
                    "videoPath(9)=${vidPathRes.toDiagnosticString()} isVideo=${isVidRes.toDiagnosticString()} hasVideo=${hasVidRes.toDiagnosticString()}",
            )

            if (readPhoneSummary(wm) != phoneBefore) {
                sb.appendLine("STOPPED: phone(which=5) changed unexpectedly!")
                break
            }
            if (SamsungWallpaperCompat.isVideoAppliedForDex(wpTypeRes, vidPathRes, a.path)) {
                applied = true
                sb.appendLine("DETECTED_VIDEO_STATE=true (stopping further attempts)")
                break
            }
        }

        sb.appendLine("videoApplied=$applied")
        appendWhich9AndPhoneCheck(sb, wm)
        appendVideoStateCheck(sb, wm)
        appendWallpaperDiagnostics(sb, dexDisplayId, includeLogcat = true)
        val wpDump = runShell(arrayOf("dumpsys", "wallpaper"), maxLines = 1200, maxChars = 80000)
        sb.appendLine("\n--- Post-test DEX WallpaperDataManager ---")
        sb.appendLine(extractDexWallpaperSection(wpDump))
        return sb.toString()
    }

    override fun restoreDexWallpaper(backupKey: Int): String {
        val sb = StringBuilder()
        sb.appendLine("=== Restore DeX Wallpaper (which=9) ===")
        val wm = resolveIWallpaperManager()
            ?: return sb.appendLine("FAILED: IWallpaperManager is null").toString()

        var restored = false
        var cleared = false
        val savedKey = if (backupKey > 0) backupKey else readSavedBackupKey()
        if (savedKey > 0) {
            runCatching {
                val m = wm.javaClass.methods.firstOrNull {
                    it.name.contains("RestoreBackup", ignoreCase = true) && it.parameterTypes.size == 2
                }
                if (m != null) {
                    val res = m.invoke(wm, savedKey, 0)
                    sb.appendLine("restoreBackup(key=$savedKey, user=0)=$res")
                    restored = (res as? Boolean) == true
                } else {
                    val m1 = wm.javaClass.methods.firstOrNull {
                        it.name.contains("RestoreBackup", ignoreCase = true) && it.parameterTypes.size == 1
                    }
                    if (m1 != null) {
                        val res = m1.invoke(wm, savedKey)
                        sb.appendLine("restoreBackup(key=$savedKey)=$res")
                        restored = (res as? Boolean) == true
                    } else {
                        sb.appendLine("restoreBackup method not found on IWallpaperManager")
                    }
                }
            }.onFailure {
                val c = it.cause ?: it
                sb.appendLine("restoreBackup.error=${c.javaClass.simpleName}: ${c.message}")
            }
        }

        if (!restored) {
            val file = java.io.File(BACKUP_IMAGE_PATH)
            if (file.isFile && file.length() > 0L) {
                runCatching {
                    val pfd = wm.javaClass.methods.firstOrNull {
                        it.name == "setWallpaper" &&
                            it.parameterTypes.size == 9 &&
                            it.parameterTypes[0] == String::class.java &&
                            it.parameterTypes[1] == String::class.java &&
                            it.parameterTypes[5] == Int::class.javaPrimitiveType &&
                            it.parameterTypes[7] == Int::class.javaPrimitiveType
                    }?.invoke(
                        wm, null, "com.android.shell", null, false, android.os.Bundle(),
                        9, null, 0, null,
                    ) as? android.os.ParcelFileDescriptor
                    if (pfd != null) {
                        android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                            file.inputStream().use { input -> input.copyTo(out) }
                        }
                        restored = true
                        sb.appendLine("fallback.setWallpaper(which=9)=OK (${file.length()} bytes)")
                    } else {
                        sb.appendLine("fallback.setWallpaper(which=9)=null pfd (or signature mismatch)")
                    }
                }.onFailure {
                    val c = it.cause ?: it
                    sb.appendLine("fallback.error=${c.javaClass.simpleName}: ${c.message}")
                }
            } else {
                sb.appendLine("fallback.fileBackup=unavailable")
            }
        }

        if (!restored) {
            runCatching {
                val clear = wm.javaClass.methods.firstOrNull {
                    it.name == "clearWallpaper" &&
                        it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == String::class.java &&
                        it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        it.parameterTypes[2] == Int::class.javaPrimitiveType
                } ?: error("clearWallpaper(String,int,int) not found")
                clear.invoke(wm, "com.android.shell", 9, 0)
                cleared = true
                sb.appendLine("clearWallpaper(callingPkg=com.android.shell, which=9, userId=0)=OK")
            }.onFailure {
                val c = it.cause ?: it
                sb.appendLine("clearWallpaper.error=${c.javaClass.simpleName}: ${c.message}")
            }
        }

        runCatching { java.io.File(STAGED_VIDEO_PATH).delete() }
        Thread.sleep(600)
        appendWhich9AndPhoneCheck(sb, wm)
        sb.appendLine("restored=$restored cleared=$cleared")
        return sb.toString()
    }

    private fun readActiveVideoStateModel(wm: Any, stagedFile: java.io.File): ActiveVideoState {
        val typeRes = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val pathRes = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val phone = readPhoneSummary(wm)
        val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
        val stagedExists = stagedFile.isFile && stagedFile.length() > 0L
        return ActiveVideoState(
            dexType = typeRes.value ?: -1,
            dexTypeStatus = typeRes.status.wire,
            dexTypeSignature = typeRes.signature,
            videoPath = pathRes.value?.takeIf { it.isNotBlank() && it != "null" },
            videoPathStatus = pathRes.status.wire,
            stagedExists = stagedExists,
            stagedSize = if (stagedExists) stagedFile.length() else 0L,
            phoneSummary = phone,
            apiProfile = apiProfile.toCompactSummary(),
        )
    }

    override fun applyActiveVideo(dexDisplayId: Int, stagingPath: String, forceReapply: Boolean): String {
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
        if (!apiProfile.setVideoWallpaperSupported) {
            return "ERROR:UNSUPPORTED_SET_VIDEO_API|sigs=${apiProfile.setVideoWallpaperDetail}|api=${apiProfile.toCompactSummary()}"
        }

        val phoneBefore = readPhoneSummary(wm)
        val activeFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val tmpFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_TMP_PATH)
        val hasNewStaging = stagingPath.isNotBlank()

        if (hasNewStaging) {
            val src = java.io.File(stagingPath)
            if (!src.isFile || src.length() <= 0L) {
                return "ERROR:STAGING_UNREADABLE:$stagingPath"
            }
            val copyErr = runCatching {
                src.copyTo(tmpFile, overwrite = true)
                tmpFile.setReadable(true, false)
                runShell(arrayOf("chmod", "644", tmpFile.absolutePath), maxLines = 5, maxChars = 200)
                if (!tmpFile.renameTo(activeFile)) {
                    activeFile.delete()
                    check(tmpFile.renameTo(activeFile)) { "renameTo failed" }
                }
                activeFile.setReadable(true, false)
                runShell(arrayOf("chmod", "644", activeFile.absolutePath), maxLines = 5, maxChars = 200)
            }.exceptionOrNull()
            if (copyErr != null) {
                runCatching { tmpFile.delete() }
                return "ERROR:STAGE_COPY:${copyErr.javaClass.simpleName}:${copyErr.message}"
            }
        } else if (!activeFile.isFile || activeFile.length() <= 0L) {
            return "ERROR:ACTIVE_FILE_MISSING"
        }

        val beforeState = readActiveVideoStateModel(wm, activeFile)
        val beforeComponent = SamsungWallpaperCompat.semGetWallpaperComponent(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM).value
        if (!forceReapply && !hasNewStaging && beforeState.isManagedActive) {
            return "OK:ALREADY_ACTIVE|size=${activeFile.length()}|type=${beforeState.dexType}|typeStatus=${beforeState.dexTypeStatus}|typeSig=${beforeState.dexTypeSignature}|path=${beforeState.videoPath.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        }

        // Direct apply first without calling clearWallpaper(9) beforehand to avoid black flashes
        // and preserve the user's previous wallpaper if the firmware rejects setVideoWallpaper.
        val directRes = SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = activeFile.absolutePath,
            themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            videoFileName = activeFile.name,
            callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
            which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
            allowBackup = false,
        )
        if (!directRes.isOk) {
            val code = if (directRes.isApiMissing) "UNSUPPORTED_SET_VIDEO_API" else "SET_VIDEO"
            return "ERROR:$code:${directRes.error}|sig=${directRes.signature}|api=${apiProfile.toCompactSummary()}"
        }

        Thread.sleep(800)
        val phoneAfterDirect = readPhoneSummary(wm)
        if (phoneAfterDirect != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_APPLY|before=$phoneBefore|after=$phoneAfterDirect"
        }

        val afterDirectType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val afterDirectPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        if (SamsungWallpaperCompat.isVideoAppliedForDex(afterDirectType, afterDirectPath, activeFile.absolutePath)) {
            runCatching { java.io.File(WallpaperLogic.LEGACY_POC_VIDEO_PATH).delete() }
            return "OK:APPLIED|mode=direct|size=${activeFile.length()}|type=${afterDirectType.value ?: -1}|typeStatus=${afterDirectType.status.wire}|typeSig=${afterDirectType.signature}|path=${afterDirectPath.value.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        }

        // Only attempt clearWallpaper(which=9) fallback when we have safe, verified grounds
        // (e.g. replacing our own active managed video or clearing an active live wallpaper component).
        val allowClearFallback = SamsungWallpaperCompat.shouldAttemptClearFallback(
            beforeState = beforeState,
            beforeComponent = beforeComponent,
            clearSupported = apiProfile.clearWallpaperSupported,
            phoneUnchanged = phoneAfterDirect == phoneBefore,
        )
        if (!allowClearFallback) {
            return "ERROR:NOT_APPLIED_DIRECT|beforeType=${beforeState.dexType}|afterType=${afterDirectType.value ?: -1}|afterTypeStatus=${afterDirectType.status.wire}|afterTypeSig=${afterDirectType.signature}|afterPath=${afterDirectPath.value.orEmpty()}|afterPathStatus=${afterDirectPath.status.wire}|api=${apiProfile.toCompactSummary()}"
        }

        val clearRes = SamsungWallpaperCompat.clearDexWallpaper(wm)
        if (!clearRes.isOk) {
            return "ERROR:PRECLEAR:${clearRes.error}|sig=${clearRes.signature}|api=${apiProfile.toCompactSummary()}"
        }
        Thread.sleep(450)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_PRECLEAR"
        }

        val retryRes = SamsungWallpaperCompat.setVideoWallpaper(
            wm = wm,
            videoFilePath = activeFile.absolutePath,
            themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            videoFileName = activeFile.name,
            callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
            userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
            which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
            allowBackup = false,
        )
        if (!retryRes.isOk) {
            return "ERROR:SET_VIDEO_AFTER_CLEAR:${retryRes.error}|sig=${retryRes.signature}|api=${apiProfile.toCompactSummary()}"
        }

        Thread.sleep(800)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_APPLY"
        }
        runCatching { java.io.File(WallpaperLogic.LEGACY_POC_VIDEO_PATH).delete() }

        val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val afterPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        return if (SamsungWallpaperCompat.isVideoAppliedForDex(afterType, afterPath, activeFile.absolutePath)) {
            "OK:APPLIED|mode=clear_fallback|size=${activeFile.length()}|type=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|typeSig=${afterType.signature}|path=${afterPath.value.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        } else {
            "ERROR:NOT_APPLIED_AFTER_CLEAR|type=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|typeSig=${afterType.signature}|path=${afterPath.value.orEmpty()}|pathStatus=${afterPath.status.wire}|api=${apiProfile.toCompactSummary()}"
        }
    }

    override fun clearActiveVideo(onlyIfOwned: Boolean): String {
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val phoneBefore = readPhoneSummary(wm)
        val activeFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val currentState = readActiveVideoStateModel(wm, activeFile)

        if (onlyIfOwned) {
            when (currentState.ownership) {
                WallpaperOwnership.NOT_MANAGED -> {
                    cleanupStagedFiles()
                    return "OK:SKIPPED_NOT_OWNED|type=${currentState.dexType}|typeStatus=${currentState.dexTypeStatus}|path=${currentState.videoPath.orEmpty()}"
                }
                WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE -> {
                    cleanupStagedFiles()
                    return "OK:SKIPPED_UNKNOWN_API|type=${currentState.dexType}|typeStatus=${currentState.dexTypeStatus}|pathStatus=${currentState.videoPathStatus}"
                }
                WallpaperOwnership.MANAGED_ACTIVE -> Unit
            }
        }

        val clearRes = SamsungWallpaperCompat.clearDexWallpaper(wm)
        cleanupStagedFiles()
        if (!clearRes.isOk) {
            val code = if (clearRes.isApiMissing) "NO_CLEAR_METHOD" else "CLEAR"
            return "ERROR:$code:${clearRes.error}|sig=${clearRes.signature}"
        }
        Thread.sleep(500)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_CLEAR"
        }
        val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        return "OK:CLEARED|type=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|typeSig=${afterType.signature}"
    }

    override fun readActiveVideoState(): String {
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val staged = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        val state = readActiveVideoStateModel(wm, staged)
        return "dexType=${state.dexType}|dexTypeStatus=${state.dexTypeStatus}|dexTypeSig=${state.dexTypeSignature}|" +
            "videoPath=${state.videoPath.orEmpty()}|videoPathStatus=${state.videoPathStatus}|" +
            "stagedExists=${state.stagedExists}|stagedSize=${state.stagedSize}|phone=${state.phoneSummary}|api=${state.apiProfile}"
    }

    override fun recoverActiveVideo(dexDisplayId: Int, preferNoClear: Boolean): String {
        if (dexDisplayId <= 0) return "ERROR:NO_DEX_DISPLAY"
        val platformVersion = OneUiPlaybackPolicy.readPlatformVersion()
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager() ?: return "ERROR:NO_WALLPAPER_MANAGER"
        val apiProfile = SamsungWallpaperCompat.detectCapabilities(wm)
        val policy = OneUiPlaybackPolicy.resolve(platformVersion, apiProfile)
        if (policy.mode != OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT) {
            return "SKIPPED:${policy.reason}|platform=$platformVersion"
        }
        if (!apiProfile.setVideoWallpaperSupported) {
            return "ERROR:UNSUPPORTED_SET_VIDEO_API|sigs=${apiProfile.setVideoWallpaperDetail}|api=${apiProfile.toCompactSummary()}"
        }
        val activeFile = java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH)
        if (!activeFile.isFile || activeFile.length() <= 0L) {
            return "ERROR:ACTIVE_FILE_MISSING"
        }

        val phoneBefore = readPhoneSummary(wm)
        val beforeState = readActiveVideoStateModel(wm, activeFile)
        val beforeComponent = SamsungWallpaperCompat.semGetWallpaperComponent(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM).value

        if (preferNoClear) {
            val noClearRes = SamsungWallpaperCompat.setVideoWallpaper(
                wm = wm,
                videoFilePath = activeFile.absolutePath,
                themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
                videoFileName = activeFile.name,
                callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
                userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
                which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
                allowBackup = false,
            )
            if (noClearRes.isOk) {
                Thread.sleep(600)
                if (readPhoneSummary(wm) != phoneBefore) {
                    return "ERROR:PHONE_CHANGED_AFTER_RECOVER_NO_CLEAR"
                }
                val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
                val afterPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
                if (SamsungWallpaperCompat.isVideoAppliedForDex(afterType, afterPath, activeFile.absolutePath)) {
                    val frameCheck = verifyPlaybackFrames()
                    if (frameCheck.confirmed) {
                        return "OK:RECOVERED_NO_CLEAR|confirmed=true|advMs=${frameCheck.advanceMs}|layer=${frameCheck.layer}|frames=${frameCheck.validFrames}|ns=${frameCheck.secondPresentNs}|size=${activeFile.length()}|beforeType=${beforeState.dexType}|afterType=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|typeSig=${afterType.signature}|path=${afterPath.value.orEmpty()}|api=${apiProfile.toCompactSummary()}"
                    }
                    // API returned OK but frames did NOT advance — fall through to safe CLEAR + REAPPLY.
                }
            } else if (noClearRes.isApiMissing) {
                return "ERROR:UNSUPPORTED_SET_VIDEO_API:${noClearRes.error}|api=${apiProfile.toCompactSummary()}"
            }
        }

        val allowClearFallback = SamsungWallpaperCompat.shouldAttemptClearFallback(
            beforeState = beforeState,
            beforeComponent = beforeComponent,
            clearSupported = apiProfile.clearWallpaperSupported,
            phoneUnchanged = readPhoneSummary(wm) == phoneBefore,
        )
        if (!allowClearFallback) {
            return "ERROR:RECOVER_DIRECT_NOT_APPLIED|beforeType=${beforeState.dexType}|beforePath=${beforeState.videoPath.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        }

        val clearRes = SamsungWallpaperCompat.clearDexWallpaper(wm)
        if (!clearRes.isOk) {
            return "ERROR:RECOVER_CLEAR:${clearRes.error}|sig=${clearRes.signature}"
        }
        Thread.sleep(DexWallpaperGuardService.REINIT_CLEAR_SETTLE_MS)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_RECOVER_CLEAR"
        }

        var setRes = SamsungWallpaperCompat.setVideoWallpaper(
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
            Thread.sleep(DexWallpaperGuardService.REINIT_APPLY_RETRY_DELAY_MS)
            setRes = SamsungWallpaperCompat.setVideoWallpaper(
                wm = wm,
                videoFilePath = activeFile.absolutePath,
                themePackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
                videoFileName = activeFile.name,
                callingPackage = SamsungWallpaperCompat.CALLING_PACKAGE_SHELL,
                userId = SamsungWallpaperCompat.DEFAULT_USER_ID,
                which = SamsungWallpaperCompat.WHICH_DEX_SYSTEM,
                allowBackup = false,
            )
        }
        if (!setRes.isOk) {
            return "ERROR:RECOVER_SET_VIDEO_AFTER_CLEAR:${setRes.error}|sig=${setRes.signature}"
        }
        Thread.sleep(DexWallpaperGuardService.REINIT_POST_APPLY_SETTLE_MS)
        if (readPhoneSummary(wm) != phoneBefore) {
            return "ERROR:PHONE_CHANGED_AFTER_RECOVER_APPLY"
        }
        val afterType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val afterPath = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        if (!SamsungWallpaperCompat.isVideoAppliedForDex(afterType, afterPath, activeFile.absolutePath)) {
            return "ERROR:RECOVER_NOT_APPLIED|afterType=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|path=${afterPath.value.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        }
        val frameCheck = verifyPlaybackFrames()
        return if (frameCheck.confirmed) {
            "OK:RECOVERED_WITH_CLEAR|confirmed=true|advMs=${frameCheck.advanceMs}|layer=${frameCheck.layer}|frames=${frameCheck.validFrames}|ns=${frameCheck.secondPresentNs}|size=${activeFile.length()}|beforeType=${beforeState.dexType}|beforePath=${beforeState.videoPath.orEmpty()}|afterType=${afterType.value ?: -1}|typeStatus=${afterType.status.wire}|typeSig=${afterType.signature}|path=${afterPath.value.orEmpty()}|api=${apiProfile.toCompactSummary()}"
        } else {
            "ERROR:RECOVER_UNCONFIRMED_FRAMES|frameReason=${frameCheck.reason}|layer=${frameCheck.layer}|frames=${frameCheck.validFrames}|ns=${frameCheck.secondPresentNs}|afterType=${afterType.value ?: -1}|api=${apiProfile.toCompactSummary()}"
        }
    }

    private fun verifyPlaybackFrames(): PostRecoveryFrameCheck {
        var layer = FreezeDiagnostics.extractWallpaperLayerName(
            runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000),
        ).orEmpty()
        if (layer.isBlank()) {
            Thread.sleep(DexWallpaperGuardService.FRAME_VERIFY_INTERVAL_MS)
            layer = FreezeDiagnostics.extractWallpaperLayerName(
                runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000),
            ).orEmpty()
        }
        if (layer.isBlank()) {
            return FreezeDiagnostics.verifyPostRecoveryFrames(
                afterLayer = "",
                sample1 = LatencyParseResult(false, -1L, 0, 0, "none"),
                sample2 = LatencyParseResult(false, -1L, 0, 0, "none"),
            )
        }
        val s1 = FreezeDiagnostics.parseLatency(
            runShell(arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer), maxLines = 140, maxChars = 16000),
        )
        Thread.sleep(DexWallpaperGuardService.FRAME_VERIFY_INTERVAL_MS)
        val layer2 = FreezeDiagnostics.extractWallpaperLayerName(
            runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000),
        ).orEmpty().ifBlank { layer }
        val s2 = FreezeDiagnostics.parseLatency(
            runShell(arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer2), maxLines = 140, maxChars = 16000),
        )
        var check = FreezeDiagnostics.verifyPostRecoveryFrames(layer2, s1, s2)
        if (!check.confirmed && (check.reason == "awaiting_second_frame" || check.reason == "timestamp_regressed")) {
            Thread.sleep(DexWallpaperGuardService.FRAME_VERIFY_INTERVAL_MS)
            val layer3 = FreezeDiagnostics.extractWallpaperLayerName(
                runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000),
            ).orEmpty().ifBlank { layer2 }
            val s3 = FreezeDiagnostics.parseLatency(
                runShell(arrayOf("dumpsys", "SurfaceFlinger", "--latency", layer3), maxLines = 140, maxChars = 16000),
            )
            check = FreezeDiagnostics.verifyPostRecoveryFrames(layer3, s2, s3)
        }
        return check
    }

    override fun readGlobalSetting(key: String?): String {
        if (key != StayAwakeDemoPolicy.SETTING_KEY) {
            return "ERROR:KEY_NOT_ALLOWED"
        }
        val (exitCode, out) = runShellChecked(arrayOf("settings", "get", "global", key))
        if (exitCode != 0) {
            return "ERROR:READ_FAILED(exit=$exitCode):$out"
        }
        return "VALUE:${StayAwakeDemoPolicy.normalizeSettingValue(out)}"
    }

    override fun writeGlobalSetting(key: String?, value: String?): String {
        if (key != StayAwakeDemoPolicy.SETTING_KEY) {
            return "ERROR:KEY_NOT_ALLOWED"
        }
        val clean = value?.trim().orEmpty()
        if (!StayAwakeDemoPolicy.isSafeGlobalValue(clean)) {
            return "ERROR:INVALID_VALUE"
        }
        val (exitCode, out) = runShellChecked(arrayOf("settings", "put", "global", key, clean))
        if (exitCode != 0) {
            return "ERROR:WRITE_FAILED(exit=$exitCode):$out"
        }
        val (readExit, readOut) = runShellChecked(arrayOf("settings", "get", "global", key))
        if (readExit != 0) {
            return "ERROR:VERIFY_READ_FAILED(exit=$readExit):$readOut"
        }
        val actual = StayAwakeDemoPolicy.normalizeSettingValue(readOut)
        return if (actual == clean) {
            "OK:VERIFIED=$actual"
        } else {
            "ERROR:VERIFY_MISMATCH|expected=$clean|actual=$actual"
        }
    }

    override fun deleteGlobalSetting(key: String?): String {
        if (key != StayAwakeDemoPolicy.SETTING_KEY) {
            return "ERROR:KEY_NOT_ALLOWED"
        }
        val (exitCode, out) = runShellChecked(arrayOf("settings", "delete", "global", key))
        if (exitCode != 0) {
            return "ERROR:DELETE_FAILED(exit=$exitCode):$out"
        }
        val (readExit, readOut) = runShellChecked(arrayOf("settings", "get", "global", key))
        if (readExit != 0) {
            return "ERROR:VERIFY_READ_FAILED(exit=$readExit):$readOut"
        }
        val actual = StayAwakeDemoPolicy.normalizeSettingValue(readOut)
        return if (actual == StayAwakeDemoPolicy.NULL_SENTINEL) {
            "OK:DELETED|actual=$actual"
        } else {
            "ERROR:DELETE_MISMATCH|actual=$actual"
        }
    }

    override fun stopLegacyWatchdog(hostPackage: String?): String {
        val pkg = hostPackage?.trim().orEmpty()
        if (!pkg.matches(Regex("^[A-Za-z0-9._]+$"))) {
            return "ERROR:INVALID_PACKAGE"
        }
        val (psExit, psOut) = runShellChecked(arrayOf("ps", "-A", "-o", "PID,NAME"), maxLines = 2000, maxChars = 160000)
        if (psExit != 0 && psOut.isBlank()) {
            return "ERROR:PS_FAILED(exit=$psExit)"
        }
        val platformVersion = OneUiPlaybackPolicy.readPlatformVersion()
        val stopGuardV2Too = platformVersion >= OneUiPlaybackPolicy.ONE_UI_9_PLATFORM_MIN || platformVersion <= 0
        val pids = StayAwakeDemoPolicy.parseWatchdogPids(
            psOutput = psOut,
            hostPackage = pkg,
            selfPid = Process.myPid(),
            includeGuardV2 = stopGuardV2Too,
        )
        if (pids.isEmpty()) {
            return "OK:NOT_RUNNING"
        }
        val stopped = mutableListOf<Int>()
        val failed = mutableListOf<String>()
        for (pid in pids) {
            val (killExit, killOut) = runShellChecked(arrayOf("kill", "-15", pid.toString()), maxLines = 10, maxChars = 400)
            if (killExit == 0) {
                stopped += pid
            } else {
                failed += "$pid:$killExit(${killOut.take(60)})"
            }
        }
        return if (failed.isEmpty()) {
            "OK:STOPPED(pids=${stopped.joinToString(",")})"
        } else {
            "ERROR:STOP_PARTIAL(stopped=${stopped.joinToString(",")},failed=${failed.joinToString(",")})"
        }
    }

    private fun readGlobalSettingRaw(key: String): String {
        val (exitCode, out) = runShellChecked(arrayOf("settings", "get", "global", key), maxLines = 5, maxChars = 200)
        return if (exitCode == 0) StayAwakeDemoPolicy.normalizeSettingValue(out) else "ERR(exit=$exitCode)"
    }

    private fun runShellChecked(
        cmd: Array<String>,
        maxLines: Int = 50,
        maxChars: Int = 4000,
    ): Pair<Int, String> = runCatching {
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
        val exitCode = proc.waitFor()
        exitCode to out.toString().trim()
    }.getOrElse { -1 to "EXEC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }

    private fun callWpInt(wm: Any, name: String, arg0: Int, arg1: Int): Int = runCatching {
        wm.javaClass.getMethod(name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(wm, arg0, arg1) as? Int ?: -1
    }.getOrDefault(-1)

    private fun callWpString(wm: Any, name: String, arg0: Int): String = runCatching {
        wm.javaClass.getMethod(name, Int::class.javaPrimitiveType)
            .invoke(wm, arg0) as? String ?: ""
    }.getOrDefault("")

    private fun callWpNoArg(wm: Any, name: String): String = runCatching {
        wm.javaClass.getMethod(name).invoke(wm)?.toString() ?: "null"
    }.getOrElse { "ERR(${(it.cause ?: it).javaClass.simpleName})" }

    private fun inspectWallpaperControlSignatures(): String = runCatching {
        val iface = Class.forName("android.app.IWallpaperManager")
        val keys = listOf("video", "command", "ambient", "pause", "resume", "play", "loop", "timeout", "semsend", "sleep")
        iface.declaredMethods
            .filter { m -> keys.any { k -> m.name.contains(k, ignoreCase = true) } }
            .map { m -> "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})->${m.returnType.simpleName}" }
            .sorted()
            .joinToString("\n")
            .ifBlank { "(none matched)" }
    }.getOrElse { "ERR(${it.javaClass.simpleName}: ${it.message})" }

    private fun cleanupStagedFiles() {
        runCatching { java.io.File(WallpaperLogic.ACTIVE_VIDEO_PATH).delete() }
        runCatching { java.io.File(WallpaperLogic.ACTIVE_VIDEO_TMP_PATH).delete() }
        runCatching { java.io.File(WallpaperLogic.LEGACY_POC_VIDEO_PATH).delete() }
        runCatching { java.io.File(WallpaperLogic.GUARD_LOG_PATH).delete() }
    }

    private fun buildWallpaperDescription(component: android.content.ComponentName): Any {
        val descBuilderCls = Class.forName("android.app.wallpaper.WallpaperDescription\$Builder")
        val builder = descBuilderCls.getDeclaredConstructor().newInstance()
        descBuilderCls.getMethod("setComponent", android.content.ComponentName::class.java).invoke(builder, component)
        return descBuilderCls.getMethod("build").invoke(builder)!!
    }

    private fun backupDexWallpaper(sb: StringBuilder, wm: Any): Int {
        var key = -1
        runCatching {
            val m = wm.javaClass.methods.firstOrNull {
                it.name.contains("MakeBackup", ignoreCase = true) && it.parameterTypes.size == 2
            }
            val m1 = wm.javaClass.methods.firstOrNull {
                it.name.contains("MakeBackup", ignoreCase = true) && it.parameterTypes.size == 1
            }
            val res = when {
                m != null -> m.invoke(wm, 9, 0)
                m1 != null -> m1.invoke(wm, 9)
                else -> null
            }
            if (res is Int && res > 0) {
                key = res
                runCatching { java.io.File(BACKUP_KEY_PATH).writeText(res.toString()) }
            }
            sb.appendLine("makeBackup(9)=$res")
        }.onFailure {
            val c = it.cause ?: it
            sb.appendLine("makeBackup.error=${c.javaClass.simpleName}: ${c.message}")
        }

        // Probe exact getWallpaper* signatures on IWallpaperManager and attempt raw backup only on known arg orders.
        runCatching {
            val iface = Class.forName("android.app.IWallpaperManager")
            val getters = iface.declaredMethods
                .filter { it.name.startsWith("getWallpaper", ignoreCase = false) && !it.name.contains("Info") && !it.name.contains("Id") && !it.name.contains("Colors") && !it.name.contains("Component") && !it.name.contains("File") && !it.name.contains("Height") && !it.name.contains("Width") && !it.name.contains("Min") && !it.name.contains("Dimensions") }
                .sortedBy { it.name }
            sb.appendLine("getWallpaper.sigs=${getters.joinToString("; ") { "${it.name}(${it.parameterTypes.joinToString(",") { p -> p.simpleName }})->${it.returnType.simpleName}" }}")

            val dest = java.io.File(BACKUP_IMAGE_PATH)
            var saved = false
            for (g in getters) {
                if (saved || g.returnType != android.os.ParcelFileDescriptor::class.java) continue
                val pts = g.parameterTypes
                val pfd = when {
                    g.name == "getWallpaperWithFeature" &&
                        pts.size == 6 &&
                        pts[0] == String::class.java &&
                        pts[1] == String::class.java &&
                        pts[3] == Int::class.javaPrimitiveType &&
                        pts[4] == android.os.Bundle::class.java &&
                        pts[5] == Int::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, null, 9, android.os.Bundle(), 0) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/6).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    g.name == "getWallpaperWithFeature" &&
                        pts.size == 7 &&
                        pts[0] == String::class.java &&
                        pts[1] == String::class.java &&
                        pts[3] == Int::class.javaPrimitiveType &&
                        pts[4] == android.os.Bundle::class.java &&
                        pts[5] == Int::class.javaPrimitiveType &&
                        pts[6] == Boolean::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, null, 9, android.os.Bundle(), 0, true) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/7).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    g.name == "getWallpaper" &&
                        pts.size == 5 &&
                        pts[0] == String::class.java &&
                        pts[2] == Int::class.javaPrimitiveType &&
                        pts[3] == android.os.Bundle::class.java &&
                        pts[4] == Int::class.javaPrimitiveType ->
                        runCatching { g.invoke(wm, "com.android.shell", null, 9, android.os.Bundle(), 0) as? android.os.ParcelFileDescriptor }
                            .onFailure { sb.appendLine("fileBackup(${g.name}/5).err=${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message}") }
                            .getOrNull()
                    else -> null
                }
                if (pfd != null) {
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        dest.outputStream().use { out -> input.copyTo(out) }
                    }
                    sb.appendLine("fileBackup(${g.name}/${pts.size})=${dest.length()} bytes")
                    saved = dest.length() > 0L
                }
            }
            if (!saved) {
                sb.appendLine("fileBackup=unavailable")
            }
        }.onFailure {
            val c = it.cause ?: it
            sb.appendLine("fileBackup.error=${c.javaClass.simpleName}: ${c.message}")
        }
        return key
    }

    private fun readSavedBackupKey(): Int = runCatching {
        java.io.File(BACKUP_KEY_PATH).takeIf { it.isFile }?.readText()?.trim()?.toInt() ?: -1
    }.getOrDefault(-1)

    private fun appendWhich9AndPhoneCheck(sb: StringBuilder, wm: Any) {
        val phoneType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_PHONE_SYSTEM)
        val phoneComp = SamsungWallpaperCompat.semGetWallpaperComponent(wm, SamsungWallpaperCompat.WHICH_PHONE_SYSTEM)
        val dexType = SamsungWallpaperCompat.semGetWallpaperType(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val dexComp = SamsungWallpaperCompat.semGetWallpaperComponent(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val dexVid = SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM)
        val getInfo = wm.javaClass.methods.firstOrNull { it.name == "getWallpaperInfoWithFlags" && it.parameterTypes.size == 2 }
        val infoVal = runCatching { getInfo?.invoke(wm, 9, 0) }.getOrNull()
        sb.appendLine("phone(which=5) type=${phoneType.toDiagnosticString()} comp=${phoneComp.toDiagnosticString()}")
        sb.appendLine("dex(which=9) type=${dexType.toDiagnosticString()} comp=${dexComp.toDiagnosticString()} info=$infoVal video=${dexVid.toDiagnosticString()}")
    }

    private fun appendVideoStateCheck(sb: StringBuilder, wm: Any) {
        sb.appendLine("isVideoWallpaper()=${SamsungWallpaperCompat.isVideoWallpaper(wm).toDiagnosticString()}")
        sb.appendLine("hasVideoWallpaper()=${SamsungWallpaperCompat.hasVideoWallpaper(wm).toDiagnosticString()}")
        sb.appendLine("getVideoFilePath(9)=${SamsungWallpaperCompat.getVideoFilePath(wm, SamsungWallpaperCompat.WHICH_DEX_SYSTEM).toDiagnosticString()}")
        runCatching { sb.appendLine("getVideoPackage(9)=${wm.javaClass.getMethod("getVideoPackage", Int::class.javaPrimitiveType).invoke(wm, 9)}") }
        runCatching { sb.appendLine("getVideoFileName(9)=${wm.javaClass.getMethod("getVideoFileName", Int::class.javaPrimitiveType).invoke(wm, 9)}") }
    }

    private fun readPhoneSummary(wm: Any): String = SamsungWallpaperCompat.readPhoneSummary(wm)

    private fun appendWallpaperDiagnostics(sb: StringBuilder, dexDisplayId: Int, includeLogcat: Boolean) {
        sb.appendLine("\n--- WindowManager wallpaper layers (displayId=$dexDisplayId) ---")
        val winDump = runShell(arrayOf("dumpsys", "window", "windows"), maxLines = 4500, maxChars = 220000)
        val winHits = filterInterestingLines(
            winDump,
            listOf("wallpaper", "aiwallpaper", "infinitywallpaper", "mWallpaperToken", "displayId=$dexDisplayId", "mDisplayId=$dexDisplayId"),
            maxLines = 45,
        )
        sb.appendLine(winHits.ifBlank { "(no matching lines)" })

        sb.appendLine("\n--- SurfaceFlinger --list (wallpaper/video layers) ---")
        val sfDump = runShell(arrayOf("dumpsys", "SurfaceFlinger", "--list"), maxLines = 2500, maxChars = 120000)
        val sfHits = filterInterestingLines(
            sfDump,
            listOf("wallpaper", "aiwallpaper", "infinity", "video"),
            maxLines = 35,
        )
        sb.appendLine(sfHits.ifBlank { "(no matching layers)" })

        if (includeLogcat) {
            sb.appendLine("\n--- logcat (main,system tail 400, wallpaper/video/avc) ---")
            val lc = runShell(arrayOf("logcat", "-d", "-b", "main,system", "-v", "time", "-t", "400"), maxLines = 450, maxChars = 90000)
            val lcHits = filterInterestingLines(
                lc,
                listOf("wallpaper", "semwallpaper", "setvideo", "imagewallpaper", "videowallpaper", "mediaplayer", "exoplayer", "dexwp", "avc:"),
                maxLines = 80,
            )
            sb.appendLine(lcHits.ifBlank { "(no matching logcat lines)" })
        }
    }

    override fun testWallpaperToken(dexDisplayId: Int): String {
        if (dexDisplayId <= 0) {
            return "SKIPPED: no active secondary DeX display (displayId=$dexDisplayId)"
        }
        val token = Binder()
        var added = false
        val wm = try {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as? IBinder
                ?: return "FAILED: window service binder is null"
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
                ?: return "FAILED: IWindowManager is null"
        } catch (t: Throwable) {
            return "FAILED: resolve IWindowManager: ${t.javaClass.simpleName}: ${t.message}"
        }

        val bundleClass = android.os.Bundle::class.java
        return try {
            val method = wm.javaClass.methods.firstOrNull {
                it.name == "addWindowToken" &&
                    it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == IBinder::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Int::class.javaPrimitiveType &&
                    it.parameterTypes[3] == bundleClass
            } ?: wm.javaClass.methods.firstOrNull {
                it.name == "addWindowToken" && it.parameterTypes.size == 3
            } ?: return "FAILED: addWindowToken signature not found"

            if (method.parameterTypes.size == 4) {
                method.invoke(wm, token, WindowManager.LayoutParams.TYPE_WALLPAPER, dexDisplayId, null)
            } else {
                method.invoke(wm, token, WindowManager.LayoutParams.TYPE_WALLPAPER, dexDisplayId)
            }
            added = true
            "ALLOWED: addWindowToken(TYPE_WALLPAPER, displayId=$dexDisplayId) succeeded (immediately removed)."
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            "DENIED: ${cause.javaClass.simpleName}: ${cause.message}"
        } finally {
            if (added) {
                runCatching {
                    val remove4 = wm.javaClass.methods.firstOrNull {
                        it.name == "removeWindowToken" && it.parameterTypes.size == 3
                    }
                    val remove2 = wm.javaClass.methods.firstOrNull {
                        it.name == "removeWindowToken" && it.parameterTypes.size == 2
                    }
                    when {
                        remove4 != null -> remove4.invoke(wm, token, false, dexDisplayId)
                        remove2 != null -> remove2.invoke(wm, token, dexDisplayId)
                    }
                }
            }
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun checkUidPermission(permission: String, uid: Int): String = runCatching {
        val binder = Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, "package") as? IBinder ?: return "ERR_NO_PM"
        val ipm = Class.forName("android.content.pm.IPackageManager\$Stub")
            .getMethod("asInterface", IBinder::class.java)
            .invoke(null, binder) ?: return "ERR_NO_IPM"
        val res = ipm.javaClass.getMethod("checkUidPermission", String::class.java, Int::class.javaPrimitiveType)
            .invoke(ipm, permission, uid) as Int
        if (res == 0) "GRANTED" else "DENIED($res)"
    }.getOrElse { "ERR(${(it.cause ?: it).javaClass.simpleName}: ${(it.cause ?: it).message})" }

    private fun resolveIWallpaperManager(): Any? = SamsungWallpaperCompat.resolveIWallpaperManager()

    private fun readDexWallpaperViaBinder(): String {
        val wm = SamsungWallpaperCompat.resolveIWallpaperManager() ?: return "IWallpaperManager=null"
        val sb = StringBuilder()
        fun call(label: String, block: () -> Any?) {
            val value = runCatching { block() }.getOrElse { t ->
                val c = t.cause ?: t
                "ERR(${c.javaClass.simpleName}: ${c.message})"
            }
            sb.appendLine("$label=$value")
        }
        val whichDex = SamsungWallpaperCompat.WHICH_DEX_SYSTEM
        sb.appendLine("apiProfile=${SamsungWallpaperCompat.detectCapabilities(wm).toCompactSummary()}")
        sb.appendLine("isDesktopMode=${SamsungWallpaperCompat.isDesktopMode(wm).toDiagnosticString()}")
        sb.appendLine("isDesktopModeEnabled(9)=${SamsungWallpaperCompat.isDesktopModeEnabled(wm, whichDex).toDiagnosticString()}")
        sb.appendLine("getDisplayId(9)=${SamsungWallpaperCompat.getDisplayId(wm, whichDex).toDiagnosticString()}")
        sb.appendLine("isVideoWallpaper=${SamsungWallpaperCompat.isVideoWallpaper(wm).toDiagnosticString()}")
        sb.appendLine("hasVideoWallpaper=${SamsungWallpaperCompat.hasVideoWallpaper(wm).toDiagnosticString()}")
        sb.appendLine("semGetWallpaperType(9)=${SamsungWallpaperCompat.semGetWallpaperType(wm, whichDex).toDiagnosticString()}")
        sb.appendLine("semGetWallpaperComponent(9)=${SamsungWallpaperCompat.semGetWallpaperComponent(wm, whichDex).toDiagnosticString()}")
        call("getWallpaperInfoWithFlags(9,0)") { wm.javaClass.getMethod("getWallpaperInfoWithFlags", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(wm, whichDex, 0) }
        sb.appendLine("getVideoFilePath(9)=${SamsungWallpaperCompat.getVideoFilePath(wm, whichDex).toDiagnosticString()}")
        call("getVideoPackage(9)") { wm.javaClass.getMethod("getVideoPackage", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("getVideoFileName(9)") { wm.javaClass.getMethod("getVideoFileName", Int::class.javaPrimitiveType).invoke(wm, whichDex) }
        call("semGetUri(9)") { wm.javaClass.getMethod("semGetUri", Int::class.javaPrimitiveType, String::class.java).invoke(wm, whichDex, "com.android.shell") }
        return sb.toString().trimEnd()
    }

    private fun readProp(key: String): String = runCatching {
        val c = Class.forName("android.os.SystemProperties")
        c.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")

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
    }.getOrElse { "EXEC_ERROR: ${it.javaClass.simpleName}: ${it.message}" }

    companion object {
        const val BACKUP_KEY_PATH = "/data/local/tmp/dexwp_backup_key"
        const val BACKUP_IMAGE_PATH = "/data/local/tmp/dexwp_orig_backup.bin"
        const val STAGED_VIDEO_PATH = "/data/local/tmp/dexwp_poc.mp4"

        internal fun extractGrantedPermissions(dumpsysPackage: String): Set<String> {
            val result = mutableSetOf<String>()
            var inSection = false
            var inOtherUser = false
            for (raw in dumpsysPackage.lineSequence()) {
                val line = raw.trim()
                if (line.startsWith("User ")) {
                    inOtherUser = !line.startsWith("User 0:")
                    inSection = false
                    continue
                }
                if (line.startsWith("Shared users:") || line.startsWith("Queries:")) {
                    inSection = false
                    inOtherUser = false
                    continue
                }
                if (line.startsWith("install permissions:") || line.startsWith("runtime permissions:")) {
                    inSection = !inOtherUser
                    continue
                }
                if (inSection && line.contains(": granted=true")) {
                    result.add(line.substringBefore(":").trim())
                }
            }
            return result
        }

        internal fun extractDexWallpaperSection(dumpsysWallpaper: String): String {
            val out = mutableListOf<String>()
            var capturing = false
            for (raw in dumpsysWallpaper.lineSequence()) {
                val trimmed = raw.trim()
                if (trimmed.startsWith("WallpaperDataManager (") || trimmed.startsWith("mLastDexWallpaper")) {
                    capturing = trimmed.contains("DEX", ignoreCase = true) || trimmed.contains("DESKTOP", ignoreCase = true)
                } else if (trimmed.startsWith("SemWallpaperManagerService end")) {
                    capturing = false
                }
                if (capturing) {
                    out.add(raw)
                    if (out.size >= 220) break
                }
            }
            return if (out.isEmpty()) "(no DEX WallpaperDataManager block matched)" else out.joinToString("\n")
        }

        internal fun extractLastField(section: String, fieldName: String): String {
            var last = ""
            for (raw in section.lineSequence()) {
                val idx = raw.indexOf("$fieldName=")
                if (idx >= 0) {
                    last = raw.substring(idx + fieldName.length + 1).trim().substringBefore(' ')
                }
            }
            return last
        }

        internal fun extractEngineSummary(section: String): String {
            val hits = section.lineSequence()
                .map { it.trim() }
                .filter {
                    it.startsWith("mEngine=") ||
                        it.startsWith("mService=") ||
                        it.startsWith("mDisplayId=") ||
                        it.startsWith("mBindSource=") ||
                        it.startsWith("mWpType=")
                }
                .take(8)
                .toList()
            return hits.joinToString(" | ").take(240)
        }

        internal fun extractDisplayStateForId(displayDump: String, targetDisplayId: Int): String {
            var inTarget = false
            val targetMarkers = listOf("displayId=$targetDisplayId ", "mDisplayId=$targetDisplayId", "Display $targetDisplayId:")
            for (raw in displayDump.lineSequence()) {
                val line = raw.trim()
                if (targetMarkers.any { line.contains(it) }) {
                    inTarget = true
                    val inline = FreezeDiagnostics.extractKeyValue(line, "state")
                    if (inline.isNotBlank()) return inline
                    val mState = FreezeDiagnostics.extractKeyValue(line, "mState")
                    if (mState.isNotBlank()) return mState
                    continue
                }
                if (inTarget) {
                    if (line.startsWith("DisplayDeviceInfo{") || line.startsWith("LogicalDisplay{") || line.startsWith("mDisplayId=")) {
                        inTarget = false
                        continue
                    }
                    val st = FreezeDiagnostics.extractKeyValue(line, "mState")
                        .ifBlank { FreezeDiagnostics.extractKeyValue(line, "mCommittedState") }
                        .ifBlank { FreezeDiagnostics.extractKeyValue(line, "mScreenState") }
                    if (st.isNotBlank()) return st
                }
            }
            return ""
        }

        internal fun extractLineContaining(text: String, needle: String): String =
            text.lineSequence().map { it.trim() }.firstOrNull { it.contains(needle) }.orEmpty().take(120)

        internal fun extractDexDisplayPowerState(powerDump: String, dexDisplayId: Int): String {
            val lines = powerDump.lineSequence().map { it.trim() }.toList()
            if (dexDisplayId > 0) {
                lines.firstOrNull {
                    it.contains("Display Power:") && it.contains("$dexDisplayId")
                }?.let { return it.take(120) }
            }
            return lines.firstOrNull { it.startsWith("Display Power:") || it.contains("Power Group") && it.contains("state=") }
                .orEmpty()
                .take(120)
        }

        internal fun filterFreezeLogcat(logcat: String, maxLines: Int): String {
            val strongKeys = listOf(
                "imagewallpaper",
                "videowallpaper",
                "semwallpaper",
                "setvideo",
                "wallpaper_svc",
                "wallpaperservice",
                "wallpapermanager",
                "dexwallpaper",
                "dexwp",
                "300000",
                "displaypower",
                "powermanagerservice",
                "deviceidle",
                "blastbufferqueue",
                "onvisibilitychanged",
                "setinambientmode",
            )
            val secondaryTags = listOf("mediaplayer", "exoplayer", "ccodec", "mediacodec", "surfaceflinger", "systemui")
            val secondaryEvents = listOf("pause", "stop", "timeout", "idle", "suspend", "freeze", "died", "error", "release", "destroy", "video", "wallpaper")
            return logcat.lineSequence()
                .map { it.trim() }
                .filter { line ->
                    val low = line.lowercase()
                    strongKeys.any { low.contains(it) } ||
                        (secondaryTags.any { low.contains(it) } && secondaryEvents.any { low.contains(it) })
                }
                .toList()
                .takeLast(maxLines)
                .joinToString("\n")
        }

        internal fun filterInterestingLines(text: String, keywords: List<String>, maxLines: Int): String {
            val lowerKeys = keywords.map { it.lowercase() }
            return text.lineSequence()
                .map { it.trim() }
                .filter { line ->
                    val low = line.lowercase()
                    lowerKeys.any { low.contains(it) }
                }
                .take(maxLines)
                .joinToString("\n")
        }
    }
}
