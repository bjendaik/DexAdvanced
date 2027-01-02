package com.dexadvanced.taskmanager

import kotlin.math.abs

/**
 * Pure read-only parsers for extended Performance tab resources:
 * - CPU per-core ticks and cpufreq scaling frequencies
 * - RAM buffers/cached + Swap/ZRAM (/proc/meminfo, /proc/swaps, /sys/block/zramX/mm_stat)
 * - GPU (Qualcomm Adreno KGSL + generic devfreq fallback; never faked from CPU)
 * - Storage I/O (/proc/diskstats, physical block device filter excluding partitions/dm/loop/zram)
 * - Network (/proc/net/dev excluding loopback and virtual duplicate interfaces, monotonic delta)
 *
 * All calculations guard against division by zero, NaN, Infinity, counter resets, and overflow.
 */
object SystemResourceParsers {
    private val wsRegex = Regex("\\s+")
    private val cpuCoreLineRegex = Regex("^cpu(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)(?:\\s+(\\d+))?(?:\\s+(\\d+))?(?:\\s+(\\d+))?(?:\\s+(\\d+))?")
    private val memInfoLineRegex = Regex("^([A-Za-z0-9_()]+):\\s+(\\d+)\\s+kB")
    private val physicalDiskRegex = Regex("^(sd[a-z]+|mmcblk\\d+|nvme\\d+n\\d+)$")
    private val excludedNetPrefixes = listOf("lo", "tun", "tap", "veth", "dummy", "ip6tnl", "sit", "p2p", "docker", "br-", "ifb")

    // --- CPU per-core ---
    fun parseProcStatCores(raw: String): Map<Int, ProcStatTicks> {
        if (raw.isBlank()) return emptyMap()
        val map = LinkedHashMap<Int, ProcStatTicks>()
        for (line in raw.lineSequence()) {
            val m = cpuCoreLineRegex.find(line.trim()) ?: continue
            val idx = m.groupValues[1].toIntOrNull() ?: continue
            fun g(i: Int): Long = m.groupValues.getOrNull(i)?.toLongOrNull() ?: 0L
            map[idx] = ProcStatTicks(
                user = g(2),
                nice = g(3),
                system = g(4),
                idle = g(5),
                iowait = g(6),
                irq = g(7),
                softirq = g(8),
                steal = g(9),
            )
        }
        return map
    }

    fun computePerCoreUsage(
        previous: Map<Int, ProcStatTicks>?,
        current: Map<Int, ProcStatTicks>,
    ): List<CpuCoreUsage> {
        if (previous.isNullOrEmpty() || current.isEmpty()) return emptyList()
        return current.keys.sorted().mapNotNull { idx ->
            val prev = previous[idx] ?: return@mapNotNull null
            val curr = current[idx] ?: return@mapNotNull null
            val pct = TaskManagerParsers.computeCpuPercentDelta(prev, curr) ?: return@mapNotNull null
            CpuCoreUsage(coreIndex = idx, usagePercent = pct)
        }
    }

    fun parseCpuFreqKhzToMhz(raw: String?): Double? {
        val khz = raw?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val mhz = khz / 1_000.0
        return mhz.takeIf { it.isFinite() && it in 50.0..10_000.0 }
    }

    // --- RAM detail + ZRAM / Swap ---
    data class MemInfoExtended(
        val totalBytes: Long?,
        val availableBytes: Long?,
        val usedBytes: Long?,
        val usagePercent: Double?,
        val buffersBytes: Long?,
        val cachedBytes: Long?,
        val swapTotalBytes: Long?,
        val swapFreeBytes: Long?,
    )

    fun parseMemInfoExtended(raw: String): MemInfoExtended {
        if (raw.isBlank()) {
            return MemInfoExtended(null, null, null, null, null, null, null, null)
        }
        var totalKb: Long? = null
        var availKb: Long? = null
        var freeKb: Long? = null
        var buffersKb: Long? = null
        var cachedKb: Long? = null
        var swapTotalKb: Long? = null
        var swapFreeKb: Long? = null

        for (line in raw.lineSequence()) {
            val m = memInfoLineRegex.find(line.trim()) ?: continue
            val v = m.groupValues[2].toLongOrNull() ?: continue
            when (m.groupValues[1]) {
                "MemTotal" -> totalKb = v
                "MemAvailable" -> availKb = v
                "MemFree" -> freeKb = v
                "Buffers" -> buffersKb = v
                "Cached" -> cachedKb = v
                "SwapTotal" -> swapTotalKb = v
                "SwapFree" -> swapFreeKb = v
            }
        }
        val total = totalKb?.takeIf { it > 0L }
        val avail = availKb ?: if (freeKb != null) {
            (freeKb + (buffersKb ?: 0L) + (cachedKb ?: 0L)).coerceAtMost(total ?: Long.MAX_VALUE)
        } else null
        val clampedAvail = if (total != null && avail != null) avail.coerceIn(0L, total) else null
        val used = if (total != null && clampedAvail != null) (total - clampedAvail).coerceAtLeast(0L) else null
        val pct = if (total != null && total > 0L && used != null) {
            ((used.toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        } else null
        return MemInfoExtended(
            totalBytes = total?.times(1024L),
            availableBytes = clampedAvail?.times(1024L),
            usedBytes = used?.times(1024L),
            usagePercent = pct,
            buffersBytes = buffersKb?.times(1024L),
            cachedBytes = cachedKb?.times(1024L),
            swapTotalBytes = swapTotalKb?.times(1024L),
            swapFreeBytes = swapFreeKb?.times(1024L),
        )
    }

    data class ZramMmStat(
        val origDataBytes: Long,
        val comprDataBytes: Long,
        val memUsedTotalBytes: Long,
    )

    /**
     * Parses `/sys/block/zramX/mm_stat` fields:
     * 0: orig_data_size, 1: compr_data_size, 2: mem_used_total (all in bytes).
     */
    fun parseZramMmStat(raw: String?): ZramMmStat? {
        val parts = raw?.trim()?.split(wsRegex)?.filter { it.isNotEmpty() } ?: return null
        if (parts.size < 3) return null
        val orig = parts[0].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val compr = parts[1].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val memUsed = parts[2].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        return ZramMmStat(origDataBytes = orig, comprDataBytes = compr, memUsedTotalBytes = memUsed)
    }

    fun parseZramSwapsCount(procSwapsRaw: String?): Int {
        if (procSwapsRaw.isNullOrBlank()) return 0
        return procSwapsRaw.lineSequence().count { line ->
            val trimmed = line.trim()
            trimmed.startsWith("/dev/block/zram") || trimmed.startsWith("/dev/zram")
        }
    }

    fun buildZramSnapshot(
        memInfo: MemInfoExtended,
        zramDevices: List<Pair<Long?, ZramMmStat?>>, // (disksizeBytes, mmStat)
        swapZramDeviceCount: Int,
        timestampMs: Long = 0L,
    ): ZramSnapshot {
        val configuredList = zramDevices.mapNotNull { it.first?.takeIf { s -> s > 0L } }
        val statsList = zramDevices.mapNotNull { it.second }
        val swapTotal = memInfo.swapTotalBytes
        val swapFree = memInfo.swapFreeBytes
        val swapUsed = if (swapTotal != null && swapFree != null && swapTotal >= swapFree) {
            swapTotal - swapFree
        } else null

        if (configuredList.isEmpty() && statsList.isEmpty()) {
            return ZramSnapshot(
                available = false,
                swapTotalBytes = swapTotal,
                swapUsedBytes = swapUsed,
                swapFreeBytes = swapFree,
                deviceCount = swapZramDeviceCount,
                timestampMs = timestampMs,
            )
        }

        val diskTotal = configuredList.takeIf { it.isNotEmpty() }?.sum()
        val origTotal = statsList.takeIf { it.isNotEmpty() }?.sumOf { it.origDataBytes }
        val comprTotal = statsList.takeIf { it.isNotEmpty() }?.sumOf { it.comprDataBytes }
        val physUsedTotal = statsList.takeIf { it.isNotEmpty() }?.sumOf { it.memUsedTotalBytes }
        val ratio = if (origTotal != null && comprTotal != null && comprTotal > 0L) {
            (origTotal.toDouble() / comprTotal.toDouble()).takeIf { it.isFinite() && it > 0.0 }
        } else null
        val usagePct = if (diskTotal != null && diskTotal > 0L && origTotal != null) {
            ((origTotal.toDouble() / diskTotal.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        } else null

        return ZramSnapshot(
            available = true,
            configuredBytes = diskTotal,
            origDataBytes = origTotal,
            comprDataBytes = comprTotal,
            memUsedTotalBytes = physUsedTotal,
            compressionRatio = ratio,
            usagePercent = usagePct,
            swapTotalBytes = swapTotal,
            swapUsedBytes = swapUsed,
            swapFreeBytes = swapFree,
            deviceCount = maxOf(zramDevices.size, swapZramDeviceCount),
            timestampMs = timestampMs,
        )
    }

    // --- GPU (KGSL Adreno & generic devfreq) ---
    fun parseKgslBusyPair(raw: String?): Double? {
        val parts = raw?.trim()?.split(wsRegex)?.filter { it.isNotEmpty() } ?: return null
        if (parts.size < 2) return null
        val busy = parts[0].toLongOrNull()?.takeIf { it >= 0L } ?: return null
        val total = parts[1].toLongOrNull()?.takeIf { it > 0L } ?: return null
        return ((busy.toDouble() / total.toDouble()) * 100.0).takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)
    }

    fun parsePercentNumber(raw: String?): Double? {
        val cleaned = raw?.trim()?.removeSuffix("%")?.trim() ?: return null
        val v = cleaned.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return v.coerceIn(0.0, 100.0)
    }

    fun parseFrequencyToMhz(raw: String?, assumeHzIfLarge: Boolean = true): Double? {
        val value = raw?.trim()?.toLongOrNull()?.takeIf { it > 0L } ?: return null
        val mhz = when {
            value in 50L..5_000L -> value.toDouble() // already MHz (e.g. kgsl clock_mhz)
            value in 50_000L..5_000_000L -> value / 1_000.0 // kHz
            assumeHzIfLarge && value >= 50_000_000L -> value / 1_000_000.0 // Hz (e.g. gpuclk / devfreq)
            else -> return null
        }
        return mhz.takeIf { it.isFinite() && it in 50.0..5_000.0 }
    }

    fun parseThermalTempC(raw: String?): Double? {
        val v = raw?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        val c = if (abs(v) > 200.0) v / 1_000.0 else v
        return c.takeIf { it in -40.0..130.0 }
    }

    // --- Storage / Diskstats ---
    data class DiskIoCounter(
        val deviceName: String,
        val readSectors: Long,
        val writeSectors: Long,
        val ioTimeMs: Long,
    )

    data class DiskRateResult(
        val readBytesPerSec: Double?,
        val writeBytesPerSec: Double?,
        val activePercent: Double?,
    )

    /**
     * Parses `/proc/diskstats` keeping ONLY whole physical block devices (`sda`, `mmcblk0`, `nvme0n1`)
     * to avoid double-counting partitions (`sda1`), device-mapper (`dm-0`), loop, or zram devices.
     */
    fun parseDiskStats(raw: String?): List<DiskIoCounter> {
        if (raw.isNullOrBlank()) return emptyList()
        val list = ArrayList<DiskIoCounter>()
        for (line in raw.lineSequence()) {
            val parts = line.trim().split(wsRegex)
            if (parts.size < 13) continue
            val name = parts[2]
            if (!physicalDiskRegex.matches(name)) continue
            val readSectors = parts[5].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            val writeSectors = parts[9].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            val ioMs = parts[12].toLongOrNull()?.takeIf { it >= 0L } ?: 0L
            // Skip completely idle/unmounted placeholder block devices.
            if (readSectors == 0L && writeSectors == 0L && ioMs == 0L) continue
            list.add(DiskIoCounter(name, readSectors, writeSectors, ioMs))
        }
        return list
    }

    fun computeDiskRate(
        prevCounters: List<DiskIoCounter>?,
        currCounters: List<DiskIoCounter>,
        elapsedMs: Long,
    ): DiskRateResult {
        if (prevCounters.isNullOrEmpty() || currCounters.isEmpty() || elapsedMs < 200L) {
            return DiskRateResult(null, null, null)
        }
        val prevByName = prevCounters.associateBy { it.deviceName }
        var readBytes = 0.0
        var writeBytes = 0.0
        var maxActivePct = 0.0
        var validPairs = 0

        for (curr in currCounters) {
            val prev = prevByName[curr.deviceName] ?: continue
            val dRead = curr.readSectors - prev.readSectors
            val dWrite = curr.writeSectors - prev.writeSectors
            val dIoMs = curr.ioTimeMs - prev.ioTimeMs
            if (dRead < 0L || dWrite < 0L || dIoMs < 0L) continue
            readBytes += dRead.toDouble() * 512.0
            writeBytes += dWrite.toDouble() * 512.0
            val active = (dIoMs.toDouble() / elapsedMs.toDouble()) * 100.0
            if (active.isFinite() && active > maxActivePct) maxActivePct = active
            validPairs++
        }
        if (validPairs == 0) return DiskRateResult(null, null, null)
        val seconds = elapsedMs.toDouble() / 1_000.0
        return DiskRateResult(
            readBytesPerSec = (readBytes / seconds).takeIf { it.isFinite() && it >= 0.0 },
            writeBytesPerSec = (writeBytes / seconds).takeIf { it.isFinite() && it >= 0.0 },
            activePercent = maxActivePct.coerceIn(0.0, 100.0),
        )
    }

    // --- Network (/proc/net/dev) ---
    data class NetDevCounter(
        val iface: String,
        val rxBytes: Long,
        val txBytes: Long,
    )

    data class NetRateResult(
        val rxBytesPerSec: Double?,
        val txBytesPerSec: Double?,
        val totalRxDelta: Long,
        val totalTxDelta: Long,
    )

    /**
     * Parses `/proc/net/dev`, filtering loopback and virtual duplicate interfaces (`tun*`, `veth*`, etc.)
     * to prevent double-counting traffic. Never leaks IP/MAC/SSID.
     */
    fun parseProcNetDev(raw: String?): List<NetDevCounter> {
        if (raw.isNullOrBlank()) return emptyList()
        val list = ArrayList<NetDevCounter>()
        for (line in raw.lineSequence()) {
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val iface = line.substring(0, colonIdx).trim()
            if (iface.isEmpty() || excludedNetPrefixes.any { iface.startsWith(it, ignoreCase = true) }) continue
            val cols = line.substring(colonIdx + 1).trim().split(wsRegex)
            if (cols.size < 9) continue
            val rx = cols[0].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            val tx = cols[8].toLongOrNull()?.takeIf { it >= 0L } ?: continue
            list.add(NetDevCounter(iface = iface, rxBytes = rx, txBytes = tx))
        }
        return list
    }

    fun computeNetRateFromCounters(
        prevCounters: List<NetDevCounter>?,
        currCounters: List<NetDevCounter>,
        elapsedMs: Long,
    ): NetRateResult {
        if (prevCounters.isNullOrEmpty() || currCounters.isEmpty() || elapsedMs < 200L) {
            return NetRateResult(null, null, 0L, 0L)
        }
        val prevByIface = prevCounters.associateBy { it.iface }
        var rxDelta = 0L
        var txDelta = 0L
        var validPairs = 0
        for (curr in currCounters) {
            val prev = prevByIface[curr.iface] ?: continue
            val dRx = curr.rxBytes - prev.rxBytes
            val dTx = curr.txBytes - prev.txBytes
            if (dRx < 0L || dTx < 0L) continue
            rxDelta += dRx
            txDelta += dTx
            validPairs++
        }
        if (validPairs == 0) return NetRateResult(null, null, 0L, 0L)
        val seconds = elapsedMs.toDouble() / 1_000.0
        return NetRateResult(
            rxBytesPerSec = (rxDelta.toDouble() / seconds).takeIf { it.isFinite() && it >= 0.0 },
            txBytesPerSec = (txDelta.toDouble() / seconds).takeIf { it.isFinite() && it >= 0.0 },
            totalRxDelta = rxDelta,
            totalTxDelta = txDelta,
        )
    }

    fun computeTrafficStatsDelta(
        prevRx: Long?,
        prevTx: Long?,
        currRx: Long?,
        currTx: Long?,
        elapsedMs: Long,
    ): NetRateResult {
        if (prevRx == null || prevTx == null || currRx == null || currTx == null || elapsedMs < 200L) {
            return NetRateResult(null, null, 0L, 0L)
        }
        val dRx = currRx - prevRx
        val dTx = currTx - prevTx
        if (dRx < 0L || dTx < 0L) return NetRateResult(null, null, 0L, 0L)
        val seconds = elapsedMs.toDouble() / 1_000.0
        return NetRateResult(
            rxBytesPerSec = (dRx.toDouble() / seconds).takeIf { it.isFinite() && it >= 0.0 },
            txBytesPerSec = (dTx.toDouble() / seconds).takeIf { it.isFinite() && it >= 0.0 },
            totalRxDelta = dRx,
            totalTxDelta = dTx,
        )
    }
}
