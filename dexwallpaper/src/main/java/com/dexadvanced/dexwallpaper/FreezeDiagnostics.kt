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

    /** Extracts the active desktop SYSTEM wallpaper SurfaceFlinger layer name (`9_desktop|system`), never lock (`10_desktop|lock`). */
    fun extractWallpaperLayerName(sfListOutput: String): String? {
        val lines = sfListOutput.lineSequence().map { it.trim() }.toList()
        fun isLock(line: String): Boolean {
            val low = line.lowercase()
            return low.contains("|lock") || low.contains("10_desktop")
        }
        val preferred = lines.firstOrNull { line ->
            line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                line.contains("9_desktop", ignoreCase = true) &&
                !isLock(line)
        } ?: lines.firstOrNull { line ->
            line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                line.contains("desktop|system", ignoreCase = true)
        } ?: lines.firstOrNull { line ->
            line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                line.contains("desktop", ignoreCase = true) &&
                !isLock(line)
        } ?: lines.firstOrNull { line ->
            line.contains("Wallpaper BBQ wrapper", ignoreCase = true) &&
                line.contains("9_", ignoreCase = true) &&
                !isLock(line)
        } ?: return null

        // Format is typically: RequestedLayerState{<LayerName>#<id> parentId=...}
        val start = preferred.indexOf('{')
        if (start >= 0) {
            val inner = preferred.substring(start + 1)
            val parentIdx = inner.indexOf(" parentId=")
            val candidate = (if (parentIdx > 0) inner.substring(0, parentIdx) else inner.substringBefore('}')).trim()
            if (candidate.isNotBlank()) return candidate
        }
        return preferred.takeIf { it.isNotBlank() }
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
     * Parses `dumpsys SurfaceFlinger --latency <layer>` output.
     * Row 0 is the display refresh period (ns); subsequent rows have 3 columns:
     * desiredPresentTime, actualPresentTime, frameReadyTime (ns).
     */
    fun summarizeLatency(latencyOutput: String): Pair<Int, String> {
        var validCount = 0
        var latestPresentNs = -1L
        val rows = latencyOutput.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        for (i in 1 until rows.size) {
            val cols = rows[i].split(Regex("\\s+"))
            if (cols.size >= 2) {
                val actual = cols[1].toLongOrNull() ?: continue
                if (actual in 1L..MAX_VALID_TIMESTAMP) {
                    validCount++
                    if (actual > latestPresentNs) {
                        latestPresentNs = actual
                    }
                }
            }
        }
        val latestStr = if (latestPresentNs > 0L) latestPresentNs.toString() else "none"
        return validCount to latestStr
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

    /** True when SurfaceFlinger latency indicates no new frames are being presented. */
    fun isStallDetected(prevPresentNs: String, currValidFrames: Int, currPresentNs: String): Boolean {
        if (currValidFrames <= 0) return true
        if (prevPresentNs.isNotBlank() && prevPresentNs != "none" && currPresentNs == prevPresentNs) {
            return true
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
