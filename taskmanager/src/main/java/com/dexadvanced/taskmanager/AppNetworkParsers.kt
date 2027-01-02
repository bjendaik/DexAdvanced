package com.dexadvanced.taskmanager

/**
 * Pure parsers for per-UID network statistics from read-only Android shell sources:
 * - `dumpsys netstats detail` / `dumpsys netstats --uid` (preferred on Android 12–17)
 * - `/proc/net/xt_qtaguid/stats` (legacy fallback when readable)
 * - Thermal zone classification (strictly separates CPU, GPU, and Storage; never uses battery temp)
 *
 * Never derives per-app traffic from total device bytes and never stores SSID/IP/MAC.
 */
object AppNetworkParsers {
    private val wsRegex = Regex("\\s+")
    private val identLineRegex = Regex("""ident=\[\{[^}]*?\btype=([0-9A-Z_]+)[^}]*}""", RegexOption.IGNORE_CASE)
    private val identUidRegex = Regex("uid=(\\d+)\\s+set=([A-Z_0-9]+)", RegexOption.IGNORE_CASE)
    private val rxBytesRegex = Regex("rb=(\\d+)")
    private val txBytesRegex = Regex("tb=(\\d+)")

    data class UidNetworkBytes(
        val uid: Int,
        val wifiRx: Long = 0L,
        val wifiTx: Long = 0L,
        val mobileRx: Long = 0L,
        val mobileTx: Long = 0L,
        val otherRx: Long = 0L,
        val otherTx: Long = 0L,
    ) {
        val totalRx: Long get() = wifiRx + mobileRx + otherRx
        val totalTx: Long get() = wifiTx + mobileTx + otherTx
    }

    data class AppNetParseResult(
        val available: Boolean = false,
        val formatLabel: String = "none",
        val byUid: Map<Int, UidNetworkBytes> = emptyMap(),
    )

    /**
     * Parses `dumpsys netstats` UID stats blocks:
     *   ident=[{type=WIFI, ...}] uid=10200 set=FOREGROUND tag=0x0
     *     NetworkStatsHistory: ...
     *       st=... rb=12345 rp=10 tb=6789 tp=8 ...
     * Counts ONLY `tag=0x0` (aggregate UID rows) to avoid double-counting tagged buckets.
     */
    fun parseDumpsysNetstats(raw: String?): AppNetParseResult {
        if (raw.isNullOrBlank()) return AppNetParseResult()
        val totals = HashMap<Int, LongArray>() // [wifiRx, wifiTx, mobRx, mobTx, otherRx, otherTx]
        var currentTransport = -1 // 0=mobile, 1=wifi, 2=other
        var currentUid = -1
        var isAggregateTag = false
        var sawHistory = false

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("ident=", ignoreCase = true)) {
                val identMatch = identLineRegex.find(trimmed)
                val uidMatch = identUidRegex.find(trimmed)
                isAggregateTag = !trimmed.contains("tag=0x") || trimmed.contains("tag=0x0 ") || trimmed.endsWith("tag=0x0")
                if (identMatch != null && uidMatch != null) {
                    val typeToken = identMatch.groupValues[1].uppercase()
                    currentTransport = when {
                        typeToken == "1" || typeToken == "WIFI" || typeToken == "TYPE_WIFI" -> 1
                        typeToken == "0" || typeToken == "MOBILE" || typeToken == "CELLULAR" || typeToken == "TYPE_MOBILE" -> 0
                        else -> 2
                    }
                    currentUid = uidMatch.groupValues[1].toIntOrNull() ?: -1
                } else {
                    currentUid = -1
                }
                continue
            }
            if (currentUid < 0 || !isAggregateTag) continue
            if (!trimmed.startsWith("st=") && !trimmed.contains(" rb=")) continue
            val rb = rxBytesRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L } ?: continue
            val tb = txBytesRegex.find(trimmed)?.groupValues?.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
            sawHistory = true
            val arr = totals.getOrPut(currentUid) { LongArray(6) }
            when (currentTransport) {
                1 -> { arr[0] += rb; arr[1] += tb }
                0 -> { arr[2] += rb; arr[3] += tb }
                else -> { arr[4] += rb; arr[5] += tb }
            }
        }

        if (!sawHistory || totals.isEmpty()) return AppNetParseResult(formatLabel = "netstats_unrecognized")
        val map = totals.mapValues { (uid, a) ->
            UidNetworkBytes(uid, wifiRx = a[0], wifiTx = a[1], mobileRx = a[2], mobileTx = a[3], otherRx = a[4], otherTx = a[5])
        }
        return AppNetParseResult(available = true, formatLabel = "dumpsys_netstats", byUid = map)
    }

    /** Legacy `/proc/net/xt_qtaguid/stats` parser (counts acct_tag_hex == 0x0 only). */
    fun parseXtQtaguid(raw: String?): AppNetParseResult {
        if (raw.isNullOrBlank()) return AppNetParseResult()
        val totals = HashMap<Int, LongArray>()
        var sawRows = false
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("idx ")) continue
            val parts = trimmed.split(wsRegex)
            if (parts.size < 8) continue
            val iface = parts[1]
            val tag = parts[2]
            if (tag != "0x0" || iface == "lo" || iface.startsWith("tun")) continue
            val uid = parts[3].toIntOrNull()?.takeIf { it >= 0 } ?: continue
            val rx = parts[5].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            val tx = parts[7].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            sawRows = true
            val arr = totals.getOrPut(uid) { LongArray(6) }
            when {
                iface.startsWith("wlan") -> { arr[0] += rx; arr[1] += tx }
                iface.startsWith("rmnet") || iface.startsWith("ccmni") -> { arr[2] += rx; arr[3] += tx }
                else -> { arr[4] += rx; arr[5] += tx }
            }
        }
        if (!sawRows || totals.isEmpty()) return AppNetParseResult()
        return AppNetParseResult(
            available = true,
            formatLabel = "xt_qtaguid",
            byUid = totals.mapValues { (uid, a) -> UidNetworkBytes(uid, a[0], a[1], a[2], a[3], a[4], a[5]) },
        )
    }

    /**
     * Computes per-UID delta rates and updates cumulative session deltas safely.
     * Drops negative deltas (counter reset / reboot) without producing NaN or negative rates.
     */
    fun computePerUidDelta(
        previous: Map<Int, UidNetworkBytes>?,
        current: Map<Int, UidNetworkBytes>,
        prevSession: Map<Int, Pair<Long, Long>>,
        elapsedMs: Long,
        sourceLabel: String,
    ): Pair<Map<Int, AppNetworkStats>, Map<Int, Pair<Long, Long>>> {
        val nextSession = HashMap<Int, Pair<Long, Long>>(prevSession)
        val out = HashMap<Int, AppNetworkStats>(current.size)
        val validElapsed = elapsedMs >= 200L
        val seconds = if (validElapsed) elapsedMs / 1_000.0 else 1.0

        for ((uid, curr) in current) {
            val prev = previous?.get(uid)
            val dRx = if (prev != null && curr.totalRx >= prev.totalRx) curr.totalRx - prev.totalRx else 0L
            val dTx = if (prev != null && curr.totalTx >= prev.totalTx) curr.totalTx - prev.totalTx else 0L
            val existing = nextSession[uid] ?: (0L to 0L)
            val sessRx = existing.first + dRx
            val sessTx = existing.second + dTx
            nextSession[uid] = sessRx to sessTx

            val rxRate = if (prev != null && validElapsed && curr.totalRx >= prev.totalRx) (dRx / seconds).takeIf { it.isFinite() } else null
            val txRate = if (prev != null && validElapsed && curr.totalTx >= prev.totalTx) (dTx / seconds).takeIf { it.isFinite() } else null

            out[uid] = AppNetworkStats(
                uid = uid,
                rxBytesPerSec = rxRate,
                txBytesPerSec = txRate,
                sessionRxBytes = sessRx,
                sessionTxBytes = sessTx,
                wifiRxBytes = curr.wifiRx.takeIf { it > 0L || curr.wifiTx > 0L },
                wifiTxBytes = curr.wifiTx.takeIf { it > 0L || curr.wifiRx > 0L },
                mobileRxBytes = curr.mobileRx.takeIf { it > 0L || curr.mobileTx > 0L },
                mobileTxBytes = curr.mobileTx.takeIf { it > 0L || curr.mobileRx > 0L },
                isAverageRate = true,
                sourceLabel = sourceLabel,
            )
        }
        return out to nextSession
    }

    enum class ThermalSensorKind {
        CPU,
        GPU,
        STORAGE,
        OTHER,
    }

    /** Strictly identifies thermal zone sensor kind; never classifies battery or skin sensors as CPU/GPU/Storage. */
    fun classifyThermalZoneType(rawType: String?): ThermalSensorKind {
        val t = rawType?.trim()?.lowercase().orEmpty()
        if (t.isEmpty() || t.contains("battery") || t.contains("batt") || t.contains("chg") || t.contains("skin") || t.contains("quiet")) {
            return ThermalSensorKind.OTHER
        }
        return when {
            t.startsWith("gpuss") || t == "gpu" || t.contains("gpu-thermal") || t.contains("gpu_therm") -> ThermalSensorKind.GPU
            t.startsWith("cpuss") || t.startsWith("cpu-") || t.startsWith("cpu_") || t.matches(Regex("cpu\\d+.*")) || t.startsWith("ap-") || t.startsWith("socd") || t.startsWith("soc_therm") -> ThermalSensorKind.CPU
            t.contains("ufs") || t.contains("emmc") || t.contains("nvme") || t.contains("flash_therm") || t.contains("storage") -> ThermalSensorKind.STORAGE
            else -> ThermalSensorKind.OTHER
        }
    }

    /**
     * Parses `dumpsys activity processes` lines conservatively to identify verified TOP/foreground
     * vs non-TOP background processes. Unmatched packages stay `AppRunState.UNKNOWN`.
     */
    fun parseVerifiedProcessStates(raw: String?): Map<Pair<Int, String>, AppRunState> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = HashMap<Pair<Int, String>, AppRunState>()
        val procLineRegex = Regex("""\*APP\*\s+UID\s+(\d+)\s+ProcessRecord\{[^\s]+\s+\d+:([^/:\s]+)""")
        val stateRegex = Regex("""curProcState=(\d+)""")
        var currentKey: Pair<Int, String>? = null
        for (line in raw.lineSequence()) {
            val m = procLineRegex.find(line)
            if (m != null) {
                val uid = m.groupValues[1].toIntOrNull()
                val proc = m.groupValues[2].substringBefore(':').trim()
                currentKey = if (uid != null && proc.isNotEmpty()) uid to proc else null
                continue
            }
            val key = currentKey ?: continue
            val sm = stateRegex.find(line) ?: continue
            val procState = sm.groupValues[1].toIntOrNull() ?: continue
            // Android ActivityManager.PROCESS_STATE_TOP == 2
            val state = when {
                procState in 0..2 -> AppRunState.FOREGROUND
                procState >= 4 -> AppRunState.BACKGROUND
                else -> AppRunState.UNKNOWN
            }
            val prev = result[key]
            // If any process of the same (uid, pkg) is verified FOREGROUND, keep FOREGROUND.
            if (prev != AppRunState.FOREGROUND) {
                result[key] = state
            }
            currentKey = null
        }
        return result
    }
}
