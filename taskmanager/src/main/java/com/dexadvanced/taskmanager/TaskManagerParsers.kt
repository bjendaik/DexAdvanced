package com.dexadvanced.taskmanager

import kotlin.math.abs

/**
 * Pure parsers for real Android/Linux telemetry sources:
 * - /proc/stat & /proc/<pid>/stat (with PID-reuse starttime detection)
 * - /proc/meminfo
 * - dumpsys cpuinfo (normalized to 0–100% total device CPU)
 * - dumpsys meminfo (Total PSS by process)
 * - ps -A (RSS fallback & active PID inventory)
 * - dumpsys batterystats --checkin (pwi mAh, fg/bg times, wake locks, network bytes)
 * - cmd package list users & pm list packages -U
 */
object TaskManagerParsers {
    private val wsRegex = Regex("\\s+")
    private val procStatCpuRegex = Regex("^cpu\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)\\s+(\\d+)(?:\\s+(\\d+))?(?:\\s+(\\d+))?(?:\\s+(\\d+))?(?:\\s+(\\d+))?")
    private val memInfoLineRegex = Regex("^([A-Za-z0-9_()]+):\\s+(\\d+)\\s+kB")
    private val dumpsysCpuTotalRegex = Regex("TOTAL:\\s*(\\d+(?:\\.\\d+)?)%\\s*cpu", RegexOption.IGNORE_CASE)
    private val dumpsysCpuTotalAltRegex = Regex("^(\\d+(?:\\.\\d+)?)%\\s+TOTAL:", RegexOption.IGNORE_CASE)
    private val dumpsysCpuRowRegex = Regex("^\\s*(?:\\+?)\\s*(\\d+(?:\\.\\d+)?)%\\s+(\\d+)/([^:\\s]+):\\s*(.*)$")
    private val dumpsysMemPssLineRegex = Regex("^\\s*([\\d,]+)\\s*[Kk]:\\s*(\\S+)(?:\\s*\\(pid\\s+(\\d+)[^)]*\\))?")
    private val userLineRegex = Regex("UserInfo\\{(\\d+):([^:}]+):([0-9a-fA-F]+)\\}")
    private val pkgUidLineRegex = Regex("^package:([a-zA-Z0-9._-]+)\\s+uid:([0-9,]+)")
    private val cpuWindowHeaderRegex = Regex("CPU usage from\\s+(\\d+)ms\\s+to\\s+(\\d+)ms", RegexOption.IGNORE_CASE)

    fun parseProcStatTotal(raw: String): ProcStatTicks? {
        val firstLine = raw.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
        val m = procStatCpuRegex.find(firstLine.trim()) ?: return null
        fun groupLong(idx: Int): Long = m.groupValues.getOrNull(idx)?.toLongOrNull() ?: 0L
        return ProcStatTicks(
            user = groupLong(1),
            nice = groupLong(2),
            system = groupLong(3),
            idle = groupLong(4),
            iowait = groupLong(5),
            irq = groupLong(6),
            softirq = groupLong(7),
            steal = groupLong(8),
        )
    }

    fun computeCpuPercentDelta(previous: ProcStatTicks?, current: ProcStatTicks?): Double? {
        if (previous == null || current == null) return null
        val totalDelta = current.grandTotal - previous.grandTotal
        val busyDelta = current.busyTotal - previous.busyTotal
        if (totalDelta <= 0L || busyDelta < 0L) return null
        return ((busyDelta.toDouble() / totalDelta.toDouble()) * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * Parses a single `/proc/<pid>/stat` line.
     * Uses `lastIndexOf(')')` so process names containing spaces or parentheses cannot shift columns.
     * Field indices after `) `: state=0, ..., utime=11, stime=12, ..., starttime=19.
     */
    fun parseProcPidStat(pid: Int, rawLine: String): ProcessStatSample? {
        val closeParen = rawLine.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= rawLine.length) return null
        val rest = rawLine.substring(closeParen + 1).trim().split(wsRegex)
        if (rest.size < 20) return null
        val utime = rest[11].toLongOrNull() ?: return null
        val stime = rest[12].toLongOrNull() ?: return null
        val startTime = rest[19].toLongOrNull() ?: return null
        if (utime < 0L || stime < 0L || startTime < 0L) return null
        return ProcessStatSample(pid = pid, startTimeTicks = startTime, cpuTicks = utime + stime)
    }

    /**
     * Computes normalized per-process CPU% (0..100 of total device CPU).
     * Returns null when the PID was reused (`startTimeTicks` changed) or ticks went backwards.
     */
    fun computeProcessCpuPercent(
        previous: ProcessStatSample?,
        current: ProcessStatSample?,
        totalDeviceTickDelta: Long,
    ): Double? {
        if (previous == null || current == null || totalDeviceTickDelta <= 0L) return null
        if (previous.pid != current.pid) return null
        if (previous.startTimeTicks != current.startTimeTicks) return null
        val delta = current.cpuTicks - previous.cpuTicks
        if (delta < 0L) return null
        return ((delta.toDouble() / totalDeviceTickDelta.toDouble()) * 100.0).coerceIn(0.0, 100.0)
    }

    fun parseProcMeminfo(raw: String, timestampMs: Long = 0L): DeviceRamSnapshot? {
        if (raw.isBlank()) return null
        var totalKb: Long? = null
        var availableKb: Long? = null
        var freeKb: Long? = null
        var buffersKb: Long? = null
        var cachedKb: Long? = null

        for (line in raw.lineSequence()) {
            val m = memInfoLineRegex.find(line.trim()) ?: continue
            val value = m.groupValues[2].toLongOrNull() ?: continue
            when (m.groupValues[1]) {
                "MemTotal" -> totalKb = value
                "MemAvailable" -> availableKb = value
                "MemFree" -> freeKb = value
                "Buffers" -> buffersKb = value
                "Cached" -> cachedKb = value
            }
        }
        val total = totalKb?.takeIf { it > 0L } ?: return null
        val avail = availableKb
            ?: if (freeKb != null) (freeKb + (buffersKb ?: 0L) + (cachedKb ?: 0L)).coerceAtMost(total) else return null
        val clampedAvail = avail.coerceIn(0L, total)
        val used = (total - clampedAvail).coerceAtLeast(0L)
        val pct = (used.toDouble() / total.toDouble()) * 100.0
        return DeviceRamSnapshot(
            totalBytes = total * 1024L,
            usedBytes = used * 1024L,
            availableBytes = clampedAvail * 1024L,
            usagePercent = pct.coerceIn(0.0, 100.0),
            source = RamSource.PROC_MEMINFO,
            timestampMs = timestampMs,
        )
    }

    data class DumpsysCpuResult(
        val totalPercent: Double? = null,
        val windowMs: Long? = null,
        val perPidPercent: Map<Int, Double> = emptyMap(),
        val perProcessNamePercent: Map<String, Double> = emptyMap(),
    )

    /**
     * Parses `dumpsys cpuinfo`.
     * Note: Android's `dumpsys cpuinfo` reports per-process percentages relative to 1 core
     * (can exceed 100% on multi-core devices) OR normalized depending on firmware.
     * We normalize each row consistently by dividing by `coreCount.coerceAtLeast(1)` whenever
     * the total or sum uses multi-core scale.
     */
    fun parseDumpsysCpuinfo(raw: String, coreCount: Int): DumpsysCpuResult {
        if (raw.isBlank()) return DumpsysCpuResult()
        val cores = coreCount.coerceAtLeast(1)
        var rawTotal: Double? = null
        var windowMs: Long? = null
        val rawPid = HashMap<Int, Double>()
        val rawName = HashMap<String, Double>()

        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (windowMs == null) {
                cpuWindowHeaderRegex.find(trimmed)?.let { hm ->
                    val from = hm.groupValues[1].toLongOrNull()
                    val to = hm.groupValues[2].toLongOrNull()
                    if (from != null && to != null) {
                        val diff = abs(from - to)
                        if (diff > 0L) windowMs = diff
                    }
                }
            }
            if (rawTotal == null) {
                dumpsysCpuTotalAltRegex.find(trimmed)?.let { rawTotal = it.groupValues[1].toDoubleOrNull() }
                    ?: dumpsysCpuTotalRegex.find(trimmed)?.let { rawTotal = it.groupValues[1].toDoubleOrNull() }
            }
            val row = dumpsysCpuRowRegex.find(line) ?: continue
            val pct = row.groupValues[1].toDoubleOrNull() ?: continue
            val pid = row.groupValues[2].toIntOrNull() ?: continue
            val procName = row.groupValues[3].trim()
            if (procName.isEmpty() || procName.startsWith("[")) continue
            rawPid[pid] = pct
            rawName[procName] = (rawName[procName] ?: 0.0) + pct
        }

        val scaleByCores = (rawTotal ?: 0.0) > 100.0 || rawPid.values.any { it > 100.0 } || rawPid.values.sum() > 100.0
        val divisor = if (scaleByCores) cores.toDouble() else 1.0
        val normalizedTotal = rawTotal?.let { (it / divisor).coerceIn(0.0, 100.0) }
            ?: if (rawPid.isNotEmpty()) (rawPid.values.sum() / divisor).coerceIn(0.0, 100.0) else null
        val normalizedPid = rawPid.mapValues { (it.value / divisor).coerceIn(0.0, 100.0) }
        val normalizedName = rawName.mapValues { (it.value / divisor).coerceIn(0.0, 100.0) }

        return DumpsysCpuResult(
            totalPercent = normalizedTotal,
            windowMs = windowMs,
            perPidPercent = normalizedPid,
            perProcessNamePercent = normalizedName,
        )
    }

    /**
     * Parses `dumpsys meminfo` section `Total PSS by process:` without double-counting shared memory.
     * Returns map of PID -> PSS bytes (and fallback processName -> PSS bytes when PID is absent).
     */
    data class DumpsysMeminfoResult(
        val pssBytesByPid: Map<Int, Long> = emptyMap(),
        val pssBytesByProcessName: Map<String, Long> = emptyMap(),
    )

    fun parseDumpsysMeminfoPss(raw: String): DumpsysMeminfoResult {
        if (raw.isBlank()) return DumpsysMeminfoResult()
        val byPid = HashMap<Int, Long>()
        val byName = HashMap<String, Long>()
        var inSection = false
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Total PSS by process:", ignoreCase = true)) {
                inSection = true
                continue
            }
            if (!inSection) continue
            if (trimmed.isEmpty() ||
                trimmed.startsWith("Total PSS by OOM", ignoreCase = true) ||
                trimmed.startsWith("Total PSS by category", ignoreCase = true) ||
                trimmed.startsWith("Total RAM:", ignoreCase = true)
            ) {
                if (byPid.isNotEmpty() || byName.isNotEmpty()) break
                continue
            }
            val m = dumpsysMemPssLineRegex.find(trimmed) ?: continue
            val kb = m.groupValues[1].replace(",", "").toLongOrNull() ?: continue
            val procName = m.groupValues[2].trim()
            val pid = m.groupValues.getOrNull(3)?.toIntOrNull()
            val bytes = kb * 1024L
            if (bytes < 0L || procName.isEmpty()) continue
            if (pid != null && pid > 0) {
                byPid[pid] = bytes
            } else {
                byName[procName] = bytes
            }
        }
        return DumpsysMeminfoResult(byPid, byName)
    }

    /**
     * Parses toybox `ps -A -o PID,PPID,UID,RSS,VSZ,S,ARGS` output.
     */
    fun parsePsOutput(raw: String): List<RawProcessEntry> {
        if (raw.isBlank()) return emptyList()
        val result = ArrayList<RawProcessEntry>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parts = trimmed.split(wsRegex, limit = 7)
            if (parts.size < 7) continue
            val pid = parts[0].toIntOrNull() ?: continue
            val ppid = parts[1].toIntOrNull() ?: continue
            val uid = parts[2].toIntOrNull() ?: continue
            val rssKb = parts[3].toLongOrNull()?.takeIf { it >= 0L }
            val vszKb = parts[4].toLongOrNull()?.takeIf { it >= 0L }
            val state = parts[5]
            val args = parts[6].trim()
            if (args.isEmpty() || args.startsWith("[")) continue
            val processName = args.substringBefore(' ').trim()
            if (processName.isEmpty()) continue
            val packageName = processName.substringBefore(':').trim()
            if (packageName.isEmpty() || (!TaskManagerSafetyPolicy.isValidPackageName(packageName) && packageName != "android")) {
                continue
            }
            result.add(
                RawProcessEntry(
                    pid = pid,
                    ppid = ppid,
                    uid = uid,
                    userId = TaskManagerSafetyPolicy.userIdOf(uid),
                    processName = processName,
                    packageName = packageName,
                    rssKb = rssKb,
                    vszKb = vszKb,
                    state = state,
                ),
            )
        }
        return result
    }

    fun parseUsers(raw: String): List<AndroidUserInfo> {
        val users = ArrayList<AndroidUserInfo>()
        for (line in raw.lineSequence()) {
            val m = userLineRegex.find(line) ?: continue
            val id = m.groupValues[1].toIntOrNull() ?: continue
            val name = m.groupValues[2].trim()
            val flags = m.groupValues[3].trim()
            users.add(
                AndroidUserInfo(
                    userId = id,
                    name = name,
                    flagsHex = flags,
                    badge = TaskManagerSafetyPolicy.classifyUserBadge(id, name, flags),
                ),
            )
        }
        return users.distinctBy { it.userId }.sortedBy { it.userId }
    }

    fun parsePackagesWithUids(raw: String): Map<String, Set<Int>> {
        val map = LinkedHashMap<String, Set<Int>>()
        for (line in raw.lineSequence()) {
            val m = pkgUidLineRegex.find(line.trim()) ?: continue
            val pkg = m.groupValues[1].trim()
            val uids = m.groupValues[2]
                .split(',')
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it >= 0 }
                .toSet()
            if (pkg.isNotEmpty() && uids.isNotEmpty()) {
                map[pkg] = uids
            }
        }
        return map
    }

    /**
     * Parses `dumpsys batterystats --checkin` compact format.
     * Supports:
     * - `bt`: battery window realtime ms & start clock time
     * - `pwi`: computed UID energy consumption in mAh
     * - `fg`: foreground count & time (ms)
     * - `st`: state time (foreground/background/cached)
     * - `wl`: wake lock total duration (ms) & count
     * - `nt`: mobile/Wi-Fi RX/TX bytes
     * Detects stats reset or reboot by comparing with previous snapshot.
     */
    fun parseBatteryStatsCheckin(
        raw: String,
        bootId: String,
        nominalVoltageV: Double = BatteryStatsSnapshot.DEFAULT_NOMINAL_VOLTAGE_V,
        previous: BatteryStatsSnapshot? = null,
        timestampMs: Long = 0L,
    ): BatteryStatsSnapshot {
        if (raw.isBlank()) {
            return BatteryStatsSnapshot(available = false, bootId = bootId, error = "empty_output", timestampMs = timestampMs)
        }
        val safeVoltage = nominalVoltageV.takeIf { it.isFinite() && it in 2.5..5.0 }
            ?: BatteryStatsSnapshot.DEFAULT_NOMINAL_VOLTAGE_V

        var windowMs: Long? = null
        var startClockMs: Long? = null
        val mahByUid = HashMap<Int, Double>()
        val fgMsByUid = HashMap<Int, Long>()
        val bgMsByUid = HashMap<Int, Long>()
        val wlMsByUid = HashMap<Int, Long>()
        val wlCountByUid = HashMap<Int, Int>()
        val netByUid = HashMap<Int, LongArray>() // [mobRx, mobTx, wifiRx, wifiTx]

        var sawCheckinHeader = false
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val cols = trimmed.split(',')
            if (cols.size < 4) continue
            val tag = cols[3]
            val uid = cols[1].toIntOrNull()

            when (tag) {
                "bt" -> {
                    sawCheckinHeader = true
                    // Checkin format: 9,0,i,bt,chargeCount,batteryRealtime,batteryUptime,totalRealtime,totalUptime,startClockTime,...
                    val totalRealtimeMs = cols.getOrNull(7)?.toLongOrNull()?.takeIf { it > 0L }
                    val batteryRealtimeMs = cols.getOrNull(5)?.toLongOrNull()?.takeIf { it > 0L }
                    windowMs = batteryRealtimeMs ?: totalRealtimeMs
                    startClockMs = cols.getOrNull(9)?.toLongOrNull()?.takeIf { it > 0L }
                }
                "pwi" -> {
                    if (uid == null || uid < 0) continue
                    // 9,<uid>,l,pwi,uid,<mAh>,...
                    if (cols.getOrNull(4) == "uid") {
                        val mah = cols.getOrNull(5)?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                        if (mah != null) {
                            mahByUid[uid] = (mahByUid[uid] ?: 0.0) + mah
                            sawCheckinHeader = true
                        }
                    }
                }
                "fg" -> {
                    if (uid == null || uid < 0) continue
                    // 9,<uid>,l,fg,<totalTimeMs>,<count> (or reversed in older schemas — pick larger if plausible)
                    val a = cols.getOrNull(4)?.toLongOrNull()?.takeIf { it >= 0L } ?: continue
                    val b = cols.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    fgMsByUid[uid] = (fgMsByUid[uid] ?: 0L) + a
                    if (b < 0L) continue
                    sawCheckinHeader = true
                }
                "st" -> {
                    if (uid == null || uid < 0) continue
                    // 9,<uid>,l,st,<top>,<fgs>,<fg>,<bg>,<cached>,...
                    val bg = cols.getOrNull(7)?.toLongOrNull()?.takeIf { it >= 0L }
                    if (bg != null) {
                        bgMsByUid[uid] = (bgMsByUid[uid] ?: 0L) + bg
                        sawCheckinHeader = true
                    }
                }
                "wl" -> {
                    if (uid == null || uid < 0) continue
                    // 9,<uid>,l,wl,<name>,<fullTime>,<fullMode>,<fullCount>,...,<partialTime>,<partialMode>,<partialCount>
                    val fullTime = cols.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    val partialTime = cols.getOrNull(10)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    val fullCount = cols.getOrNull(7)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
                    val partialCount = cols.getOrNull(12)?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
                    wlMsByUid[uid] = (wlMsByUid[uid] ?: 0L) + fullTime + partialTime
                    wlCountByUid[uid] = (wlCountByUid[uid] ?: 0) + fullCount + partialCount
                    sawCheckinHeader = true
                }
                "nt" -> {
                    if (uid == null || uid < 0) continue
                    // 9,<uid>,l,nt,<mobRxBytes>,<mobTxBytes>,<wifiRxBytes>,<wifiTxBytes>,...
                    val mobRx = cols.getOrNull(4)?.toLongOrNull()?.takeIf { it >= 0L } ?: continue
                    val mobTx = cols.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    val wifiRx = cols.getOrNull(6)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    val wifiTx = cols.getOrNull(7)?.toLongOrNull()?.takeIf { it >= 0L } ?: 0L
                    val arr = netByUid.getOrPut(uid) { LongArray(4) }
                    arr[0] += mobRx
                    arr[1] += mobTx
                    arr[2] += wifiRx
                    arr[3] += wifiTx
                    sawCheckinHeader = true
                }
            }
        }

        if (!sawCheckinHeader) {
            return BatteryStatsSnapshot(
                available = false,
                bootId = bootId,
                error = "unrecognized_format",
                timestampMs = timestampMs,
            )
        }

        val resetDetected = previous != null && previous.available && (
            (bootId.isNotEmpty() && previous.bootId.isNotEmpty() && bootId != previous.bootId) ||
                (startClockMs != null && previous.startClockTimeMs != null && startClockMs != previous.startClockTimeMs) ||
                (windowMs != null && previous.windowMs != null && windowMs < previous.windowMs)
            )

        val allUids = HashSet<Int>().apply {
            addAll(mahByUid.keys)
            addAll(fgMsByUid.keys)
            addAll(bgMsByUid.keys)
            addAll(wlMsByUid.keys)
            addAll(netByUid.keys)
        }

        val effectiveWindow = windowMs?.takeIf { it > 0L }
        val byUid = HashMap<Int, AppPowerStats>(allUids.size)
        for (uid in allUids) {
            val mah = mahByUid[uid]
            // Average estimated power (mW) = (mAh * V) / (windowMs / 3,600,000 ms/h)
            val avgMw = if (mah != null && effectiveWindow != null && effectiveWindow >= 60_000L) {
                (mah * safeVoltage * 3_600_000.0) / effectiveWindow.toDouble()
            } else {
                null
            }
            val net = netByUid[uid]
            byUid[uid] = AppPowerStats(
                uid = uid,
                consumedMah = mah,
                avgPowerMw = avgMw,
                foregroundMs = fgMsByUid[uid],
                backgroundMs = bgMsByUid[uid],
                wakeLockMs = wlMsByUid[uid],
                wakeLockCount = wlCountByUid[uid],
                mobileRxBytes = net?.get(0),
                mobileTxBytes = net?.get(1),
                wifiRxBytes = net?.get(2),
                wifiTxBytes = net?.get(3),
                statsWindowMs = effectiveWindow,
            )
        }

        return BatteryStatsSnapshot(
            available = true,
            windowMs = effectiveWindow,
            startClockTimeMs = startClockMs,
            bootId = bootId,
            resetDetected = resetDetected,
            nominalVoltageV = safeVoltage,
            byUid = byUid,
            timestampMs = timestampMs,
        )
    }

    /**
     * Aggregates per-process CPU, RAM (PSS preferred, explicit RSS fallback), and BatteryStats
     * into one entry per `(userId, packageName)` without double-counting shared memory or
     * misattributing processes across shared UIDs.
     */
    fun aggregateApps(
        installedApps: List<InstalledAppDescriptor>,
        processes: List<RawProcessEntry>,
        cpuByPid: Map<Int, Double>,
        cpuSource: CpuSource,
        pssBytesByPid: Map<Int, Long>,
        pssBytesByProcessName: Map<String, Long>,
        batteryStats: BatteryStatsSnapshot,
        launcherPackages: Set<String>,
        verifiedUsers: Set<Int>,
        supportsUserFlag: Boolean,
        selfPackage: String = TaskManagerSafetyPolicy.SELF_PACKAGE,
    ): List<AppTaskEntry> {
        val byKey = installedApps.associateBy { "${it.userId}:${it.packageName}" }
        val procsByKey = HashMap<String, MutableList<RawProcessEntry>>()
        for (proc in processes) {
            val key = "${proc.userId}:${proc.packageName}"
            if (byKey.containsKey(key)) {
                procsByKey.getOrPut(key) { mutableListOf() }.add(proc)
            }
        }

        val entries = ArrayList<AppTaskEntry>(installedApps.size)
        for (app in installedApps) {
            val key = "${app.userId}:${app.packageName}"
            val procs = procsByKey[key].orEmpty()
            val protection = TaskManagerSafetyPolicy.evaluateProtection(
                packageName = app.packageName,
                uid = app.uid,
                userId = app.userId,
                isPersistent = app.isPersistent,
                sharedUidPackages = app.sharedUidPackages,
                launcherPackages = launcherPackages,
                userVerified = app.userId == 0 || app.userId in verifiedUsers,
                supportsUserFlag = supportsUserFlag,
                selfPackage = selfPackage,
            )

            // Only sum CPU across distinct PIDs belonging to this exact package + userId.
            val cpuSamples = procs.mapNotNull { cpuByPid[it.pid] }
            val cpuSum = if (cpuSamples.isNotEmpty()) {
                cpuSamples.sum().coerceIn(0.0, 100.0)
            } else {
                null
            }

            // Prefer real PSS from dumpsys meminfo (non-double-counted shared memory);
            // fall back explicitly to RSS from ps -A and label metric type accordingly.
            var pssSum = 0L
            var hasPss = false
            val seenPids = HashSet<Int>()
            for (proc in procs) {
                if (!seenPids.add(proc.pid)) continue
                val pss = pssBytesByPid[proc.pid] ?: pssBytesByProcessName[proc.processName]
                if (pss != null && pss >= 0L) {
                    pssSum += pss
                    hasPss = true
                }
            }
            val (ramBytes, ramMetric) = if (hasPss) {
                pssSum to MemoryMetricType.PSS
            } else {
                val rssList = procs.distinctBy { it.pid }.mapNotNull { it.rssKb }
                if (rssList.isNotEmpty()) {
                    (rssList.sum() * 1024L) to MemoryMetricType.RSS
                } else {
                    null to MemoryMetricType.NONE
                }
            }

            val power = batteryStats.byUid[app.uid]

            // Include running apps, OR apps with battery stats, OR protected core apps with processes.
            if (procs.isEmpty() && power == null) continue

            entries.add(
                AppTaskEntry(
                    packageName = app.packageName,
                    label = app.label,
                    uid = app.uid,
                    userId = app.userId,
                    userBadge = app.userBadge,
                    userLabel = app.userLabel,
                    isSystemApp = app.isSystemApp,
                    isPersistent = app.isPersistent,
                    isSharedUid = app.sharedUidPackages.size > 1,
                    sharedUidPackages = app.sharedUidPackages,
                    protectionReason = protection,
                    cpuPercent = cpuSum,
                    cpuSource = if (cpuSum != null) cpuSource else CpuSource.NONE,
                    ramBytes = ramBytes,
                    ramMetricType = ramMetric,
                    processCount = procs.distinctBy { it.pid }.size,
                    processNames = procs.map { it.processName }.distinct().sorted(),
                    powerStats = power,
                ),
            )
        }
        return entries
    }

    fun filterAndSortApps(
        apps: List<AppTaskEntry>,
        query: String,
        sortField: TaskSortField,
    ): List<AppTaskEntry> {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) apps else apps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
        return when (sortField) {
            TaskSortField.NAME -> filtered.sortedWith(
                compareBy<AppTaskEntry> { it.label.lowercase() }.thenBy { it.packageName.lowercase() },
            )
            TaskSortField.CPU -> filtered.sortedWith(
                compareByDescending<AppTaskEntry> { it.cpuPercent ?: -1.0 }
                    .thenByDescending { it.ramBytes ?: -1L }
                    .thenBy { it.label.lowercase() },
            )
            TaskSortField.RAM -> filtered.sortedWith(
                compareByDescending<AppTaskEntry> { it.ramBytes ?: -1L }
                    .thenByDescending { it.cpuPercent ?: -1.0 }
                    .thenBy { it.label.lowercase() },
            )
            TaskSortField.BATTERY -> filtered.sortedWith(
                compareByDescending<AppTaskEntry> { it.powerStats?.avgPowerMw ?: -1.0 }
                    .thenByDescending { it.powerStats?.consumedMah ?: -1.0 }
                    .thenBy { it.label.lowercase() },
            )
        }
    }

    fun sortPowerApps(
        apps: List<AppTaskEntry>,
        sortField: PowerSortField,
    ): List<AppTaskEntry> {
        val withPower = apps.filter { it.powerStats != null }
        return when (sortField) {
            PowerSortField.AVG_POWER_MW -> withPower.sortedWith(
                compareByDescending<AppTaskEntry> { it.powerStats?.avgPowerMw ?: -1.0 }
                    .thenByDescending { it.powerStats?.consumedMah ?: -1.0 }
                    .thenBy { it.label.lowercase() },
            )
            PowerSortField.ENERGY_MAH -> withPower.sortedWith(
                compareByDescending<AppTaskEntry> { it.powerStats?.consumedMah ?: -1.0 }
                    .thenByDescending { it.powerStats?.avgPowerMw ?: -1.0 }
                    .thenBy { it.label.lowercase() },
            )
        }
    }
}

data class InstalledAppDescriptor(
    val packageName: String,
    val label: String,
    val uid: Int,
    val userId: Int,
    val userBadge: UserProfileBadge = UserProfileBadge.PRIMARY,
    val userLabel: String = "Owner",
    val isSystemApp: Boolean = false,
    val isPersistent: Boolean = false,
    val sharedUidPackages: List<String> = emptyList(),
)
