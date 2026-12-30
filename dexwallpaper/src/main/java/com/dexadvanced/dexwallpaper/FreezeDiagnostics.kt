package com.dexadvanced.dexwallpaper

/**
 * Pure JVM-testable parser and diff formatter for DeX wallpaper freeze diagnostics.
 * Captures before/during/after snapshots via Shizuku UID 2000 without continuous polling or WakeLocks.
 */
data class FreezeSnapshot(
    val timestamp: String = "",
    val elapsedRealtimeMs: Long = -1L,
    val uptimeMs: Long = -1L,
    val dexDisplayId: Int = -1,
    val dexType: Int = -1,
    val videoPath: String = "",
    val isVideoWallpaper: String = "",
    val hasVideoWallpaper: String = "",
    val stagedSize: Long = 0L,
    val phoneSummary: String = "",
    val lastDiedTime: String = "",
    val engineSummary: String = "",
    val display0State: String = "",
    val dexDisplayState: String = "",
    val wakefulness: String = "",
    val interactive: String = "",
    val deviceIdleMode: String = "",
    val lowPowerMode: String = "",
    val screenOffTimeoutMs: String = "",
    val lastUserActivity: String = "",
    val dexDisplayPowerState: String = "",
    val sfLayerName: String = "",
    val sfLastPresentNs: String = "",
    val sfValidFrames: Int = 0,
    val mediaPlayerState: String = "",
)

object FreezeDiagnostics {
    const val META_BEGIN = "--- FREEZE_META_BEGIN ---"
    const val META_END = "--- FREEZE_META_END ---"
    private const val MAX_VALID_TIMESTAMP = Long.MAX_VALUE - 1_000_000L

    private const val MIN_REFRESH_PERIOD_NS = 1_000_000L       // 1000 Hz upper bound
    private const val MAX_REFRESH_PERIOD_NS = 1_000_000_000L   // 1 Hz lower bound

    /** Extracts the active desktop SYSTEM wallpaper SurfaceFlinger layer name (`9_desktop|system`), never lock (`10_desktop|lock`) or phone. */
    fun extractWallpaperLayerName(sfListOutput: String): String? {
        val lines = sfListOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        fun isExcluded(line: String): Boolean {
            val low = line.lowercase()
            return low.contains("|lock") ||
                low.contains("10_desktop") ||
                low.contains("keyguard") ||
                low.contains("lockscreen") ||
                low.contains("_phone") ||
                low.contains("phone|") ||
                low.contains("5_phone") ||
                low.contains("7_phone")
        }
        val tiers: List<(String) -> Boolean> = listOf(
            { line ->
                line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                    line.contains("9_desktop", ignoreCase = true) &&
                    !isExcluded(line)
            },
            { line ->
                line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                    line.contains("desktop|system", ignoreCase = true) &&
                    !isExcluded(line)
            },
            { line ->
                line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                    line.contains("desktop", ignoreCase = true) &&
                    !isExcluded(line)
            },
            { line ->
                line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                    line.contains("9_", ignoreCase = true) &&
                    !isExcluded(line)
            },
            { line ->
                val low = line.lowercase()
                low.contains("desktop") &&
                    (low.contains("wallpaper") || low.contains("videowallpaper")) &&
                    !low.contains("launcher") &&
                    !low.contains("taskbar") &&
                    !isExcluded(line)
            },
        )

        var preferred: String? = null
        for (predicate in tiers) {
            val matches = lines.filter(predicate)
            if (matches.isNotEmpty()) {
                preferred = matches.maxByOrNull { extractLayerNumericId(it) } ?: matches.last()
                break
            }
        }
        val selected = preferred ?: return null

        // Format is typically: RequestedLayerState{<LayerName>#<id> parentId=...}
        val start = selected.indexOf('{')
        if (start >= 0) {
            val inner = selected.substring(start + 1)
            val parentIdx = inner.indexOf(" parentId=")
            val candidate = (if (parentIdx > 0) inner.substring(0, parentIdx) else inner.substringBefore('}')).trim()
            if (candidate.isNotBlank()) return candidate
        }
        return selected.takeIf { it.isNotBlank() }
    }

    private fun extractLayerNumericId(line: String): Long {
        val m = Regex("""#(\d+)\b""").find(line)
        return m?.groupValues?.getOrNull(1)?.toLongOrNull() ?: -1L
    }

    /** Extracts PID from `dumpsys activity service` header (`SERVICE ... pid=4373 user=0`). */
    fun extractServicePid(serviceDump: String): Int? {
        val match = Regex("""\bpid=(\d+)\b""").find(serviceDump)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    /**
     * Strips verbose `supportedModes [...]` and `mConfiguration={...}` lines from
     * `dumpsys activity service ImageWallpaper` so the inner VideoEngine/ImageEngine state is never truncated.
     */
    fun compactImageWallpaperDump(rawDump: String, maxChars: Int = 8000): String {
        val sb = StringBuilder()
        for (raw in rawDump.lineSequence()) {
            val line = raw.trimEnd()
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val compact = when {
                trimmed.startsWith("mDisplay=") -> {
                    val head = trimmed.substringBefore("supportedModes").trimEnd(',', ' ')
                    val statePart = Regex("""state\s+[A-Z_]+,\s*committedState\s+[A-Z_]+""").find(trimmed)?.value.orEmpty()
                    "        $head ${if (statePart.isNotBlank()) "[$statePart]" else ""}".trimEnd()
                }
                trimmed.startsWith("mConfiguration=") -> "        mConfiguration=(omitted)"
                trimmed.startsWith("ClientWindowFrames{") -> line.take(120)
                else -> line
            }
            if (sb.length + compact.length + 1 > maxChars) break
            sb.appendLine(compact)
        }
        return sb.toString().trimEnd()
    }

    /**
     * Strictly parses `dumpsys SurfaceFlinger --latency <layer>` output.
     * Row 0 must be a valid positive display refresh period (ns); subsequent rows must have 3 integer columns:
     * desiredPresentTime, actualPresentTime, frameReadyTime (ns).
     * Rejects empty, error, or malformed output with `validFormat = false`.
     */
    fun parseLatency(latencyOutput: String): LatencyParseResult {
        val rows = latencyOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (rows.size < 2) {
            return LatencyParseResult(validFormat = false, refreshPeriodNs = -1L, dataRowCount = 0, validFrames = 0, lastPresentNs = "none")
        }
        val refreshPeriodNs = rows[0].toLongOrNull() ?: -1L
        if (refreshPeriodNs !in MIN_REFRESH_PERIOD_NS..MAX_REFRESH_PERIOD_NS) {
            return LatencyParseResult(validFormat = false, refreshPeriodNs = refreshPeriodNs, dataRowCount = 0, validFrames = 0, lastPresentNs = "none")
        }
        var dataRows = 0
        var validCount = 0
        var latestPresentNs = -1L
        for (i in 1 until rows.size) {
            val cols = rows[i].split(Regex("\\s+"))
            if (cols.size != 3) continue
            val desired = cols[0].toLongOrNull() ?: continue
            val actual = cols[1].toLongOrNull() ?: continue
            val ready = cols[2].toLongOrNull() ?: continue
            if (desired < 0L || actual < 0L || ready < 0L) continue
            dataRows++
            if (actual in 1L..MAX_VALID_TIMESTAMP) {
                validCount++
                if (actual > latestPresentNs) {
                    latestPresentNs = actual
                }
            }
        }
        if (dataRows == 0) {
            return LatencyParseResult(validFormat = false, refreshPeriodNs = refreshPeriodNs, dataRowCount = 0, validFrames = 0, lastPresentNs = "none")
        }
        val latestStr = if (latestPresentNs > 0L) latestPresentNs.toString() else "none"
        return LatencyParseResult(
            validFormat = true,
            refreshPeriodNs = refreshPeriodNs,
            dataRowCount = dataRows,
            validFrames = validCount,
            lastPresentNs = latestStr,
        )
    }

    /**
     * Parses `dumpsys SurfaceFlinger --latency <layer>` output.
     * Row 0 is the display refresh period (ns); subsequent rows have 3 columns:
     * desiredPresentTime, actualPresentTime, frameReadyTime (ns).
     */
    fun summarizeLatency(latencyOutput: String): Pair<Int, String> {
        val parsed = parseLatency(latencyOutput)
        return parsed.validFrames to parsed.lastPresentNs
    }

    /**
     * Evaluates playback progression from a parsed SurfaceFlinger latency sample.
     * Never classifies missing, malformed, inaccessible, or never-initialized SurfaceFlinger data as stalled.
     */
    fun evaluatePlayback(prevPresentNs: String, sample: LatencyParseResult): PlaybackCheckStatus {
        if (!sample.validFormat) return PlaybackCheckStatus.INVALID_OR_UNAVAILABLE
        val hasBaseline = prevPresentNs.isNotBlank() && prevPresentNs != "none" && prevPresentNs.toLongOrNull() != null
        if (sample.validFrames > 0) {
            val currNs = sample.lastPresentNs.toLongOrNull() ?: return PlaybackCheckStatus.INVALID_OR_UNAVAILABLE
            if (!hasBaseline) return PlaybackCheckStatus.BASELINE_RECORDED
            val prevNs = prevPresentNs.toLong()
            return when {
                currNs > prevNs -> PlaybackCheckStatus.PLAYING
                currNs == prevNs -> PlaybackCheckStatus.STALLED
                else -> PlaybackCheckStatus.BASELINE_RECORDED // Layer/clock reset; re-baseline safely.
            }
        }
        // validFrames == 0 with a valid SurfaceFlinger ring buffer:
        // only treat as STALLED if we previously observed real frames on this layer!
        return if (hasBaseline && sample.dataRowCount > 0) {
            PlaybackCheckStatus.STALLED
        } else {
            PlaybackCheckStatus.INVALID_OR_UNAVAILABLE
        }
    }

    fun serializeSnapshot(s: FreezeSnapshot): String = buildString {
        appendLine("timestamp=${sanitize(s.timestamp)}")
        appendLine("elapsedRealtimeMs=${s.elapsedRealtimeMs}")
        appendLine("uptimeMs=${s.uptimeMs}")
        appendLine("dexDisplayId=${s.dexDisplayId}")
        appendLine("dexType=${s.dexType}")
        appendLine("videoPath=${sanitize(s.videoPath)}")
        appendLine("isVideoWallpaper=${sanitize(s.isVideoWallpaper)}")
        appendLine("hasVideoWallpaper=${sanitize(s.hasVideoWallpaper)}")
        appendLine("stagedSize=${s.stagedSize}")
        appendLine("phoneSummary=${sanitize(s.phoneSummary)}")
        appendLine("lastDiedTime=${sanitize(s.lastDiedTime)}")
        appendLine("engineSummary=${sanitize(s.engineSummary)}")
        appendLine("display0State=${sanitize(s.display0State)}")
        appendLine("dexDisplayState=${sanitize(s.dexDisplayState)}")
        appendLine("wakefulness=${sanitize(s.wakefulness)}")
        appendLine("interactive=${sanitize(s.interactive)}")
        appendLine("deviceIdleMode=${sanitize(s.deviceIdleMode)}")
        appendLine("lowPowerMode=${sanitize(s.lowPowerMode)}")
        appendLine("screenOffTimeoutMs=${sanitize(s.screenOffTimeoutMs)}")
        appendLine("lastUserActivity=${sanitize(s.lastUserActivity)}")
        appendLine("dexDisplayPowerState=${sanitize(s.dexDisplayPowerState)}")
        appendLine("sfLayerName=${sanitize(s.sfLayerName)}")
        appendLine("sfLastPresentNs=${sanitize(s.sfLastPresentNs)}")
        appendLine("sfValidFrames=${s.sfValidFrames}")
        appendLine("mediaPlayerState=${sanitize(s.mediaPlayerState)}")
    }.trimEnd()

    fun deserializeSnapshot(raw: String?): FreezeSnapshot? {
        if (raw.isNullOrBlank()) return null
        val map = mutableMapOf<String, String>()
        for (line in raw.lineSequence()) {
            val eq = line.indexOf('=')
            if (eq > 0) {
                map[line.substring(0, eq).trim()] = line.substring(eq + 1).trim()
            }
        }
        if (map.isEmpty() || (!map.containsKey("elapsedRealtimeMs") && !map.containsKey("dexType"))) {
            return null
        }
        return FreezeSnapshot(
            timestamp = map["timestamp"].orEmpty(),
            elapsedRealtimeMs = map["elapsedRealtimeMs"]?.toLongOrNull() ?: -1L,
            uptimeMs = map["uptimeMs"]?.toLongOrNull() ?: -1L,
            dexDisplayId = map["dexDisplayId"]?.toIntOrNull() ?: -1,
            dexType = map["dexType"]?.toIntOrNull() ?: -1,
            videoPath = map["videoPath"].orEmpty(),
            isVideoWallpaper = map["isVideoWallpaper"].orEmpty(),
            hasVideoWallpaper = map["hasVideoWallpaper"].orEmpty(),
            stagedSize = map["stagedSize"]?.toLongOrNull() ?: 0L,
            phoneSummary = map["phoneSummary"].orEmpty(),
            lastDiedTime = map["lastDiedTime"].orEmpty(),
            engineSummary = map["engineSummary"].orEmpty(),
            display0State = map["display0State"].orEmpty(),
            dexDisplayState = map["dexDisplayState"].orEmpty(),
            wakefulness = map["wakefulness"].orEmpty(),
            interactive = map["interactive"].orEmpty(),
            deviceIdleMode = map["deviceIdleMode"].orEmpty(),
            lowPowerMode = map["lowPowerMode"].orEmpty(),
            screenOffTimeoutMs = map["screenOffTimeoutMs"].orEmpty(),
            lastUserActivity = map["lastUserActivity"].orEmpty(),
            dexDisplayPowerState = map["dexDisplayPowerState"].orEmpty(),
            sfLayerName = map["sfLayerName"].orEmpty(),
            sfLastPresentNs = map["sfLastPresentNs"].orEmpty(),
            sfValidFrames = map["sfValidFrames"]?.toIntOrNull() ?: 0,
            mediaPlayerState = map["mediaPlayerState"].orEmpty(),
        )
    }

    fun parseSnapshotFromReport(report: String): FreezeSnapshot? {
        val startIdx = report.indexOf(META_BEGIN)
        val endIdx = report.indexOf(META_END)
        if (startIdx < 0 || endIdx <= startIdx) return null
        val block = report.substring(startIdx + META_BEGIN.length, endIdx)
        return deserializeSnapshot(block)
    }

    fun formatDiff(baseline: FreezeSnapshot, current: FreezeSnapshot): String = buildString {
        appendLine("=== Baseline vs Current Diff ===")
        appendLine("baseline.time=${baseline.timestamp.ifBlank { "?" }}  current.time=${current.timestamp.ifBlank { "?" }}")
        if (baseline.elapsedRealtimeMs >= 0L && current.elapsedRealtimeMs >= 0L) {
            val deltaMs = current.elapsedRealtimeMs - baseline.elapsedRealtimeMs
            appendLine("delta.elapsedRealtime=${formatDurationMs(deltaMs)} (${deltaMs}ms)")
        }
        if (baseline.uptimeMs >= 0L && current.uptimeMs >= 0L) {
            val deltaMs = current.uptimeMs - baseline.uptimeMs
            appendLine("delta.uptime=${formatDurationMs(deltaMs)} (${deltaMs}ms)")
        }

        fun compare(label: String, a: String, b: String) {
            val av = a.ifBlank { "(empty)" }
            val bv = b.ifBlank { "(empty)" }
            if (av == bv) {
                appendLine("  $label: $av")
            } else {
                appendLine("  $label: $av -> $bv  [CHANGED]")
            }
        }

        compare("dexDisplayId", baseline.dexDisplayId.toString(), current.dexDisplayId.toString())
        compare("dexType(9)", baseline.dexType.toString(), current.dexType.toString())
        compare("videoPath(9)", baseline.videoPath, current.videoPath)
        compare("isVideoWallpaper", baseline.isVideoWallpaper, current.isVideoWallpaper)
        compare("hasVideoWallpaper", baseline.hasVideoWallpaper, current.hasVideoWallpaper)
        compare("stagedSize", baseline.stagedSize.toString(), current.stagedSize.toString())
        compare("phone(5)", baseline.phoneSummary, current.phoneSummary)
        compare("mLastDiedTime", baseline.lastDiedTime, current.lastDiedTime)
        compare("engine", baseline.engineSummary, current.engineSummary)
        compare("display0.state", baseline.display0State, current.display0State)
        compare("dexDisplay.state", baseline.dexDisplayState, current.dexDisplayState)
        compare("power.wakefulness", baseline.wakefulness, current.wakefulness)
        compare("power.interactive", baseline.interactive, current.interactive)
        compare("power.deviceIdle", baseline.deviceIdleMode, current.deviceIdleMode)
        compare("power.lowPower", baseline.lowPowerMode, current.lowPowerMode)
        compare("power.screenOffTimeoutMs", baseline.screenOffTimeoutMs, current.screenOffTimeoutMs)
        compare("power.lastUserActivity", baseline.lastUserActivity, current.lastUserActivity)
        compare("power.dexDisplayState", baseline.dexDisplayPowerState, current.dexDisplayPowerState)
        compare("sf.layer", baseline.sfLayerName, current.sfLayerName)
        compare("sf.validFrames", baseline.sfValidFrames.toString(), current.sfValidFrames.toString())
        compare("sf.lastPresentNs", baseline.sfLastPresentNs, current.sfLastPresentNs)
        compare("media.player", baseline.mediaPlayerState, current.mediaPlayerState)

        val baseNs = baseline.sfLastPresentNs.toLongOrNull()
        val curNs = current.sfLastPresentNs.toLongOrNull()
        if (baseNs != null && curNs != null && baseNs > 0L && curNs > 0L) {
            val frameDeltaMs = (curNs - baseNs) / 1_000_000L
            appendLine("  sf.frameAdvanceMs=${frameDeltaMs}ms (${if (frameDeltaMs > 0L) "frames advanced" else "NO new frame timestamp"})")
        }
    }.trimEnd()

    /**
     * Parses display power state (ON/OFF/DOZE/...) for a display ID from `dumpsys display`.
     * Supports both `mBaseDisplayInfo=DisplayInfo{..., displayId 77, ..., state ON, committedState ON}`
     * and `mDisplayId=77` / `mState=ON` layouts on One UI 9.0 / Android 17.
     */
    fun extractDisplayState(displayDump: String, targetDisplayId: Int): String {
        val infoPattern = Regex("""\bdisplayId\s+$targetDisplayId\b.*?\bstate\s+([A-Z_]+)""")
        for (raw in displayDump.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("mBaseDisplayInfo=") || line.contains("DisplayInfo{")) {
                infoPattern.find(line)?.groupValues?.getOrNull(1)?.let { return it }
            }
        }
        var inTarget = false
        for (raw in displayDump.lineSequence()) {
            val line = raw.trim()
            if (line == "mDisplayId=$targetDisplayId" || line.contains("displayId=$targetDisplayId ")) {
                inTarget = true
                val inline = extractKeyValue(line, "mState").ifBlank { extractKeyValue(line, "state") }
                if (inline.isNotBlank()) return inline
                continue
            }
            if (inTarget) {
                if (line.startsWith("mDisplayId=") || line.startsWith("DisplayDeviceInfo{") || line.startsWith("LogicalDisplay{")) {
                    inTarget = false
                    continue
                }
                val st = extractKeyValue(line, "mState")
                    .ifBlank { extractKeyValue(line, "mCommittedState") }
                    .ifBlank { extractKeyValue(line, "mScreenState") }
                if (st.isNotBlank()) return st
            }
        }
        return ""
    }

    /**
     * True when SurfaceFlinger latency indicates a genuine frame stall relative to a previously observed frame.
     * Never treats missing/uninitialized baseline (`prevPresentNs` blank or `"none"`) as a stall.
     */
    fun isStallDetected(prevPresentNs: String, currValidFrames: Int, currPresentNs: String): Boolean {
        val hasBaseline = prevPresentNs.isNotBlank() && prevPresentNs != "none" && prevPresentNs.toLongOrNull() != null
        if (!hasBaseline) return false
        if (currValidFrames <= 0) return true
        return currPresentNs == prevPresentNs
    }

    /**
     * Parses `dumpsys window windows` to determine whether the DeX wallpaper window on [dexDisplayId]
     * is currently visible or hidden/occluded (e.g., covered by a maximized app or offscreen).
     */
    fun extractWallpaperVisibility(windowDump: String, dexDisplayId: Int): WallpaperVisibility {
        if (windowDump.isBlank() || dexDisplayId <= 0) return WallpaperVisibility.UNKNOWN
        val lines = windowDump.lines()
        val blocks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        for (raw in lines) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("Window #")) {
                if (current.isNotEmpty()) blocks += current
                current = mutableListOf(trimmed)
            } else if (current.isNotEmpty()) {
                current += trimmed
            }
        }
        if (current.isNotEmpty()) blocks += current

        for (block in blocks) {
            val text = block.joinToString("\n")
            val low = text.lowercase()
            val matchesDisplay = Regex("""\b(?:mDisplayId|displayId)\s*=\s*$dexDisplayId\b""").containsMatchIn(text)
            if (!matchesDisplay) continue
            val isWallpaperWindow = text.contains("ty=WALLPAPER") ||
                text.contains("mIsWallpaper=true") ||
                low.contains("imagewallpaper") ||
                low.contains("wallpaperservice")
            if (!isWallpaperWindow) continue
            if (low.contains("keyguard") || low.contains("lockscreen")) continue

            val hidden = text.contains("isVisible=false") ||
                text.contains("isOnScreen=false") ||
                text.contains("mHasSurface=false") ||
                text.contains("mShown=false") ||
                text.contains("mViewVisibility=0x8") ||
                text.contains("mViewVisibility=0x4")
            if (hidden) return WallpaperVisibility.HIDDEN_OR_OCCLUDED

            val visible = text.contains("isVisible=true") ||
                (text.contains("isOnScreen=true") &&
                    text.contains("mHasSurface=true") &&
                    text.contains("mViewVisibility=0x0"))
            if (visible) return WallpaperVisibility.VISIBLE
        }
        return WallpaperVisibility.UNKNOWN
    }

    /**
     * Returns true only when the DeX display itself is confirmed ON (or wakefulness is Awake when
     * per-display state is unavailable). Returns false if DeX display is OFF/DOZE or state is unreadable.
     */
    fun isDexScreenActive(dexDisplayState: String, wakefulness: String): Boolean {
        val cleanDex = dexDisplayState.trim()
        if (cleanDex.isNotEmpty()) {
            return cleanDex.equals("ON", ignoreCase = true)
        }
        val cleanWake = wakefulness.trim()
        if (cleanWake.isNotEmpty()) {
            return cleanWake.equals("Awake", ignoreCase = true)
        }
        return false
    }

    /** Guardrail preventing rapid loops or blind timer-based wallpaper reapplication. */
    fun shouldTriggerRecovery(
        stallCount: Int,
        nowMs: Long,
        lastRecoveryMs: Long,
        consecutiveUnconfirmedRecoveries: Int,
        requiredStalls: Int = 2,
        cooldownMs: Long = 60_000L,
        maxUnconfirmed: Int = 2,
    ): Boolean =
        stallCount >= requiredStalls &&
            consecutiveUnconfirmedRecoveries < maxUnconfirmed &&
            (lastRecoveryMs <= 0L || nowMs - lastRecoveryMs >= cooldownMs)

    /**
     * Verifies whether video frames are ACTUALLY advancing after a reset/recovery using two
     * consecutive SurfaceFlinger latency samples on the current active DeX wallpaper layer.
     *
     * Never accepts API success or a single stagnant frame timestamp as proof of resumed playback.
     */
    fun verifyPostRecoveryFrames(
        afterLayer: String,
        sample1: LatencyParseResult,
        sample2: LatencyParseResult,
    ): PostRecoveryFrameCheck {
        if (afterLayer.isBlank()) {
            return PostRecoveryFrameCheck(
                confirmed = false,
                reason = "layer_missing",
                layer = "",
                validFrames = 0,
                firstPresentNs = "none",
                secondPresentNs = "none",
                advanceMs = 0L,
            )
        }
        if (!sample2.validFormat) {
            return PostRecoveryFrameCheck(
                confirmed = false,
                reason = "sf_invalid_after",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = 0L,
            )
        }
        val ns2 = sample2.lastPresentNs.toLongOrNull()
        if (sample2.validFrames <= 0 || ns2 == null || ns2 <= 0L) {
            return PostRecoveryFrameCheck(
                confirmed = false,
                reason = "no_valid_frames",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = 0L,
            )
        }
        val ns1 = if (sample1.validFormat && sample1.validFrames > 0) sample1.lastPresentNs.toLongOrNull() else null
        if (ns1 == null || ns1 <= 0L) {
            return PostRecoveryFrameCheck(
                confirmed = false,
                reason = "awaiting_second_frame",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = 0L,
            )
        }
        val deltaMs = (ns2 - ns1) / 1_000_000L
        return when {
            ns2 > ns1 -> PostRecoveryFrameCheck(
                confirmed = true,
                reason = "frames_advancing",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = deltaMs,
            )
            ns2 == ns1 -> PostRecoveryFrameCheck(
                confirmed = false,
                reason = "frames_stalled",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = 0L,
            )
            else -> PostRecoveryFrameCheck(
                confirmed = false,
                reason = "timestamp_regressed",
                layer = afterLayer,
                validFrames = sample2.validFrames,
                firstPresentNs = sample1.lastPresentNs,
                secondPresentNs = sample2.lastPresentNs,
                advanceMs = deltaMs,
            )
        }
    }

    /** Summarizes BufferQueueProducer timeout/detach and ImageWallpaper auto-release lines from logcat. */
    fun summarizeBufferQueueAndAutoRelease(logcatOutput: String): String {
        if (logcatOutput.isBlank()) return "none"
        var bqTimeout = 0
        var bqDetach = 0
        var autoRelease = 0
        var playerReleased = 0
        var lastEvent = ""
        for (raw in logcatOutput.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val low = line.lowercase()
            if (low.contains("bufferqueueproducer") && low.contains("waitforfreeslotthenrelock")) {
                bqTimeout++
                lastEvent = "bq_timeout"
            } else if (low.contains("bufferqueueproducer") && low.contains("detachbuffer")) {
                bqDetach++
                lastEvent = "bq_detach"
            } else if (low.contains("auto release timer expired") || low.contains("mautoreleasehandler")) {
                autoRelease++
                lastEvent = "auto_release_expired"
            } else if (low.contains("player_ready -> released") || low.contains("semmediaplayer.release")) {
                playerReleased++
                lastEvent = "player_released"
            }
        }
        if (bqTimeout == 0 && bqDetach == 0 && autoRelease == 0 && playerReleased == 0) return "none"
        return "bqTimeout=$bqTimeout,bqDetach=$bqDetach,autoRelease=$autoRelease,released=$playerReleased,last=$lastEvent"
    }

    /** Extracts a single value after `key=` on the first matching line, stopping at whitespace/comma/semicolon. */
    fun extractKeyValue(text: String, key: String): String {
        val regex = Regex("""\b${Regex.escape(key)}=([^\s,;\)]+)""")
        return regex.find(text)?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun formatDurationMs(ms: Long): String {
        val sign = if (ms < 0L) "-" else "+"
        val absSec = kotlin.math.abs(ms) / 1000.0
        return String.format(java.util.Locale.US, "%s%.1fs", sign, absSec)
    }

    private fun sanitize(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').trim()
}

data class PostRecoveryFrameCheck(
    val confirmed: Boolean,
    val reason: String,
    val layer: String,
    val validFrames: Int,
    val firstPresentNs: String,
    val secondPresentNs: String,
    val advanceMs: Long,
)

data class LatencyParseResult(
    val validFormat: Boolean,
    val refreshPeriodNs: Long,
    val dataRowCount: Int,
    val validFrames: Int,
    val lastPresentNs: String,
)

enum class PlaybackCheckStatus {
    PLAYING,
    BASELINE_RECORDED,
    STALLED,
    INVALID_OR_UNAVAILABLE,
}

enum class WallpaperVisibility {
    VISIBLE,
    HIDDEN_OR_OCCLUDED,
    UNKNOWN,
}
