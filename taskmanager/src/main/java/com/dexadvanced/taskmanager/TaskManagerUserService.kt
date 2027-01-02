package com.dexadvanced.taskmanager

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Dedicated Shizuku ADB shell (UID 2000) UserService v4 for Task Manager.
 *
 * Key DEV4 upgrades:
 * - Pre-aggregates ALL processes into compact per-app groups inside UserService (eliminates silent take(550) truncation).
 * - Synchronizes per-PID CPU delta with a matching process-interval total CPU tick delta (never mixes 1.5s vs 3.5s windows).
 * - Adds read-only per-UID network stats (`dumpsys netstats` / `xt_qtaguid`), verified `curProcState` run state,
 *   and strictly classified CPU/GPU/Storage thermal zone scanning (never falls back to battery temp).
 * - Adds `resetDeltaBaselines()` so Pause/Resume never produces delta spikes or counts paused traffic.
 */
class TaskManagerUserService @JvmOverloads constructor(
    private val context: Context? = null,
) : ITaskManagerService.Stub() {

    private val ownerUid: Int = context?.applicationInfo?.uid ?: -1
    private val cpuLock = Any()
    private val inventoryLock = Any()
    private val batteryStatsLock = Any()
    private val resourceLock = Any()
    private val appNetLock = Any()
    private val thermalLock = Any()

    private var prevFastTotalStat: ProcStatTicks? = null
    private var prevCoreStats: Map<Int, ProcStatTicks> = emptyMap()
    private var prevFastTotalStatTimeMs: Long = 0L
    private var prevProcTotalStat: ProcStatTicks? = null
    private var prevProcTotalStatTimeMs: Long = 0L
    private var prevPidStats: Map<Int, ProcessStatSample> = emptyMap()
    private var prevBatteryStats: BatteryStatsSnapshot? = null
    private var prevDiskCounters: List<SystemResourceParsers.DiskIoCounter> = emptyList()
    private var prevDiskElapsedMs: Long = 0L
    private var prevNetCounters: List<SystemResourceParsers.NetDevCounter> = emptyList()
    private var prevNetElapsedMs: Long = 0L
    private var prevAppNetBytes: Map<Int, AppNetworkParsers.UidNetworkBytes>? = null
    private var prevAppNetElapsedMs: Long = 0L
    private var appNetSessionByUid: Map<Int, Pair<Long, Long>> = emptyMap()
    private var appNetSourceLabel: String = ""
    private var cachedProcStates: Map<Pair<Int, String>, AppRunState> = emptyMap()
    private var lastProcStatesMs: Long = 0L
    private var cachedInstalledApps: List<InstalledAppDescriptor> = emptyList()
    private var cachedUsers: List<AndroidUserInfo> = emptyList()
    private var cachedLaunchers: Set<String> = emptySet()
    private var lastInventoryTimeMs: Long = 0L
    private var supportsUserFlagCache: Boolean? = null
    private var cachedGpuModel: String? = null
    private var cachedGpuMaxMhz: Double? = null
    private var cachedCpuMaxMhz: Double? = null
    private var thermalScanned = false
    private var cachedCpuThermalPath: String? = null
    private var cachedGpuThermalPath: String? = null
    private var cachedStorageThermalPath: String? = null

    private fun enforceCaller() {
        val myUid = Process.myUid()
        val callerUid = Binder.getCallingUid()
        if (myUid != 2000) {
            throw SecurityException("TaskManagerUserService requires Shizuku shell UID 2000 (actual=$myUid)")
        }
        if (ownerUid > 0 && callerUid != ownerUid && callerUid != 2000) {
            throw SecurityException("Unauthorized caller UID $callerUid")
        }
    }

    private inline fun <T> withShellIdentity(block: () -> T): T {
        enforceCaller()
        val token = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    private fun shellContext(): Context? {
        val base = context ?: return null
        return runCatching { base.createPackageContext("com.android.shell", 0) }.getOrDefault(base)
    }

    @Volatile private var lastInternalError: String = ""

    private fun recordInternalError(stage: String, t: Throwable) {
        lastInternalError = "$stage:${t.javaClass.simpleName}".take(120)
    }

    override fun handshake(): String = withShellIdentity {
        JSONObject().apply {
            put("ok", true)
            put("protocolVersion", TaskManagerProtocol.SERVICE_VERSION)
            put("moduleId", TaskManagerProtocol.MODULE_ID)
            put("pid", Process.myPid())
            put("shellUid", Process.myUid())
            put("androidSdk", Build.VERSION.SDK_INT)
            put("oneUiPlatform", readSemPlatformInt())
            put("bootId", readBootId())
            put("coreCount", Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            put("lastError", lastInternalError)
        }.toString()
    }

    override fun probeCapabilities(): String = withShellIdentity {
        val startNs = System.nanoTime()
        val procStatReadable = runCatching {
            readProcFile("/proc/stat")?.let { TaskManagerParsers.parseProcStatTotal(it) != null } ?: false
        }.onFailure { recordInternalError("probe_stat", it) }.getOrDefault(false)
        val procMeminfoReadable = runCatching {
            readProcFile("/proc/meminfo")?.let { TaskManagerParsers.parseProcMeminfo(it) != null } ?: false
        }.onFailure { recordInternalError("probe_meminfo", it) }.getOrDefault(false)
        val selfPidStatReadable = runCatching {
            readProcFile("/proc/${Process.myPid()}/stat")
                ?.let { TaskManagerParsers.parseProcPidStat(Process.myPid(), it) != null } ?: false
        }.onFailure { recordInternalError("probe_pidstat", it) }.getOrDefault(false)
        val zramReadable = runCatching { findZramDirs().isNotEmpty() }.getOrDefault(false)
        val gpuReadable = runCatching { probeGpuReadable() }.getOrDefault(false)
        val diskstatsReadable = runCatching {
            readProcFile("/proc/diskstats")?.let { SystemResourceParsers.parseDiskStats(it).isNotEmpty() } ?: false
        }.getOrDefault(false)
        val netDevReadable = runCatching {
            readProcFile("/proc/net/dev")?.let { SystemResourceParsers.parseProcNetDev(it).isNotEmpty() } ?: false
        }.getOrDefault(false)
        runCatching { ensureThermalZonesScanned() }.onFailure { recordInternalError("probe_thermal", it) }
        val cpuTempReadable = cachedCpuThermalPath != null
        val storageTempReadable = cachedStorageThermalPath != null
        // Avoid running heavy `dumpsys netstats --uid` during initial probe; app netstats is detected lazily.
        val appNetstatsReadable = runCatching { File("/proc/net/xt_qtaguid/stats").canRead() }.getOrDefault(false)
        val users = runCatching { readUsers() }.getOrDefault(listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY)))
        val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

        JSONObject().apply {
            put("ok", true)
            put("elapsedMs", elapsedMs)
            put("shellUid", Process.myUid())
            put("androidSdk", Build.VERSION.SDK_INT)
            put("oneUiPlatform", readSemPlatformInt())
            put("bootId", readBootId())
            put("coreCount", coreCount)
            put("procStatReadable", procStatReadable)
            put("procMeminfoReadable", procMeminfoReadable)
            put("procPidStatReadable", selfPidStatReadable)
            put("zramReadable", zramReadable)
            put("gpuReadable", gpuReadable)
            put("diskstatsReadable", diskstatsReadable)
            put("netDevReadable", netDevReadable)
            put("appNetstatsReadable", appNetstatsReadable)
            put("cpuTempReadable", cpuTempReadable)
            put("storageTempReadable", storageTempReadable)
            put("userCount", users.size.coerceAtLeast(1))
            put("supportsUserFlag", runCatching { detectUserFlagSupport() }.getOrDefault(false))
        }.toString()
    }

    override fun readInstalledApps(offset: Int, limit: Int): String = withShellIdentity {
        val startNs = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        val safeOffset = offset.coerceAtLeast(0)
        val safeLimit = limit.coerceIn(20, 200)

        val (apps, users, launchers) = synchronized(inventoryLock) {
            if (safeOffset == 0 && (cachedInstalledApps.isEmpty() || nowMs - lastInventoryTimeMs > 60_000L)) {
                val freshUsers = readUsers()
                val freshLaunchers = queryDefaultLaunchers()
                val freshApps = readInstalledAppsInternal(freshUsers)
                cachedUsers = freshUsers
                cachedLaunchers = freshLaunchers
                cachedInstalledApps = freshApps
                lastInventoryTimeMs = nowMs
            }
            Triple(cachedInstalledApps, cachedUsers, cachedLaunchers)
        }

        val slice = if (safeOffset >= apps.size) emptyList() else apps.subList(safeOffset, minOf(safeOffset + safeLimit, apps.size))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

        JSONObject().apply {
            put("ok", true)
            put("elapsedMs", elapsedMs)
            put("total", apps.size)
            put("offset", safeOffset)
            put("hasMore", safeOffset + slice.size < apps.size)
            put("supportsUserFlag", detectUserFlagSupport())
            put("verifiedUsers", JSONArray().apply {
                users.map { it.userId }.ifEmpty { listOf(0) }.forEach { put(it) }
            })
            put("launchers", JSONArray().apply { launchers.forEach { put(it) } })
            put("apps", JSONArray().apply {
                for (a in slice) {
                    put(
                        JSONObject()
                            .put("packageName", a.packageName)
                            .put("label", a.label)
                            .put("uid", a.uid)
                            .put("userId", a.userId)
                            .put("userBadge", a.userBadge.name)
                            .put("userLabel", a.userLabel)
                            .put("isSystemApp", a.isSystemApp)
                            .put("isPersistent", a.isPersistent)
                            .put("sharedUidPackages", JSONArray().apply { a.sharedUidPackages.forEach { put(it) } }),
                    )
                }
            })
        }.toString()
    }

    override fun readCpuAndProcesses(includeProcesses: Boolean): String = withShellIdentity {
        val startNs = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        val coreCount = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val bootId = readBootId()

        val procStatRaw = readProcFile("/proc/stat")
        val currentTotalStat = procStatRaw?.let { TaskManagerParsers.parseProcStatTotal(it) }
        val currentCoreStats = procStatRaw?.let { SystemResourceParsers.parseProcStatCores(it) }.orEmpty()
        var cpuUsagePercent: Double? = null
        var cpuSource = CpuSource.NONE
        var cpuWindowMs: Long? = null
        var perCoreList: List<CpuCoreUsage> = emptyList()

        if (currentTotalStat != null) {
            synchronized(cpuLock) {
                val prev = prevFastTotalStat
                val prevTime = prevFastTotalStatTimeMs
                if (prev != null && prevTime > 0L) {
                    val delta = currentTotalStat.grandTotal - prev.grandTotal
                    val pct = TaskManagerParsers.computeCpuPercentDelta(prev, currentTotalStat)
                    if (pct != null && delta > 0L) {
                        cpuUsagePercent = pct
                        cpuSource = CpuSource.PROC_STAT_DELTA
                        cpuWindowMs = (nowMs - prevTime).coerceAtLeast(1L)
                        perCoreList = SystemResourceParsers.computePerCoreUsage(prevCoreStats, currentCoreStats)
                    }
                }
                prevFastTotalStat = currentTotalStat
                prevCoreStats = currentCoreStats
                prevFastTotalStatTimeMs = nowMs
            }
        }

        val (curCpuFreqMhz, maxCpuFreqMhz) = readCpuFrequencies(coreCount)
        val cpuTempC = readThermalTempC(AppNetworkParsers.ThermalSensorKind.CPU)

        var psOk = false
        var psRawLines = 0
        var psParsedCount = 0
        var psTruncated = false
        var psError = ""
        val processes = ArrayList<RawProcessEntry>()

        if (includeProcesses) {
            val psRes = runPsWithFallback()
            psTruncated = psRes.truncated
            if (psRes.exitCode == 0 || psRes.parsed.parsedCount > 0) {
                psRawLines = psRes.parsed.rawLineCount
                psParsedCount = psRes.parsed.parsedCount
                psOk = psRes.parsed.parsedCount > 0
                processes.addAll(psRes.parsed.processes)
                if (!psOk) psError = "ps_empty_parsed"
            } else {
                psError = if (psRes.timedOut) "ps_timeout" else "ps_exit_${psRes.exitCode}"
            }
        }

        val cpuByPid = HashMap<Int, Double>()
        var perAppCpuSource = CpuSource.NONE
        var procCpuWindowMs: Long? = null
        var dumpsysCpuReadable: Boolean? = null

        if (includeProcesses && currentTotalStat != null && processes.isNotEmpty()) {
            // Use dedicated prevProcTotalStat so per-PID delta and total CPU tick delta span the EXACT same interval.
            val (prevProcTotal, prevProcTime, prevMap) = synchronized(cpuLock) {
                Triple(prevProcTotalStat, prevProcTotalStatTimeMs, prevPidStats)
            }
            val procTotalDelta = if (prevProcTotal != null) currentTotalStat.grandTotal - prevProcTotal.grandTotal else 0L
            val currentPidMap = HashMap<Int, ProcessStatSample>(processes.size)
            for (proc in processes) {
                val line = readProcFile("/proc/${proc.pid}/stat") ?: continue
                val sample = TaskManagerParsers.parseProcPidStat(proc.pid, line) ?: continue
                currentPidMap[proc.pid] = sample
                if (procTotalDelta > 0L) {
                    val pct = TaskManagerParsers.computeProcessCpuPercent(prevMap[proc.pid], sample, procTotalDelta)
                    if (pct != null) cpuByPid[proc.pid] = pct
                }
            }
            if (currentPidMap.isNotEmpty()) {
                synchronized(cpuLock) {
                    prevProcTotalStat = currentTotalStat
                    prevProcTotalStatTimeMs = nowMs
                    prevPidStats = currentPidMap
                }
                if (cpuByPid.isNotEmpty() && procTotalDelta > 0L) {
                    perAppCpuSource = CpuSource.PROC_STAT_DELTA
                    procCpuWindowMs = if (prevProcTime > 0L) (nowMs - prevProcTime).coerceAtLeast(1L) else null
                }
            }
        }

        if (cpuUsagePercent == null || (includeProcesses && perAppCpuSource == CpuSource.NONE)) {
            val cpuinfoRes = BoundedShellRunner.run(3_000L, 192 * 1024, "/system/bin/dumpsys", "cpuinfo")
            if (cpuinfoRes.exitCode == 0 && !cpuinfoRes.timedOut) {
                val parsed = TaskManagerParsers.parseDumpsysCpuinfo(cpuinfoRes.output, coreCount)
                dumpsysCpuReadable = parsed.totalPercent != null || parsed.perPidPercent.isNotEmpty()
                if (cpuUsagePercent == null && parsed.totalPercent != null) {
                    cpuUsagePercent = parsed.totalPercent
                    cpuSource = CpuSource.DUMPSYS_CPUINFO
                    cpuWindowMs = parsed.windowMs
                }
                if (includeProcesses && perAppCpuSource == CpuSource.NONE && parsed.perPidPercent.isNotEmpty()) {
                    cpuByPid.putAll(parsed.perPidPercent)
                    perAppCpuSource = CpuSource.DUMPSYS_CPUINFO
                    procCpuWindowMs = parsed.windowMs
                }
            } else {
                dumpsysCpuReadable = false
            }
        }

        val procStates = if (includeProcesses) readVerifiedProcStatesCached(nowMs) else emptyMap()
        val memExt = readProcFile("/proc/meminfo")?.let { SystemResourceParsers.parseMemInfoExtended(it) }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)

        JSONObject().apply {
            put("ok", true)
            put("elapsedMs", elapsedMs)
            put("timestampMs", nowMs)
            put("bootId", bootId)
            put("coreCount", coreCount)
            if (dumpsysCpuReadable != null) put("dumpsysCpuinfoReadable", dumpsysCpuReadable)
            put("cpu", JSONObject().apply {
                put("usagePercent", cpuUsagePercent ?: JSONObject.NULL)
                put("source", cpuSource.name)
                put("windowMs", cpuWindowMs ?: JSONObject.NULL)
                put("perAppSource", perAppCpuSource.name)
                put("perAppWindowMs", procCpuWindowMs ?: JSONObject.NULL)
                put("curFreqMhz", curCpuFreqMhz ?: JSONObject.NULL)
                put("maxFreqMhz", maxCpuFreqMhz ?: JSONObject.NULL)
                put("temperatureC", cpuTempC ?: JSONObject.NULL)
                put("cores", JSONArray().apply {
                    for (c in perCoreList) {
                        put(JSONObject().put("i", c.coreIndex).put("p", c.usagePercent))
                    }
                })
            })
            put("ram", memExt?.takeIf { it.totalBytes != null }?.let {
                JSONObject()
                    .put("totalBytes", it.totalBytes ?: JSONObject.NULL)
                    .put("usedBytes", it.usedBytes ?: JSONObject.NULL)
                    .put("availableBytes", it.availableBytes ?: JSONObject.NULL)
                    .put("usagePercent", it.usagePercent ?: JSONObject.NULL)
                    .put("buffersBytes", it.buffersBytes ?: JSONObject.NULL)
                    .put("cachedBytes", it.cachedBytes ?: JSONObject.NULL)
                    .put("source", RamSource.PROC_MEMINFO.name)
            } ?: JSONObject.NULL)
            put("includeProcesses", includeProcesses)
            if (includeProcesses) {
                put("psOk", psOk)
                put("psRawLines", psRawLines)
                put("psParsedCount", psParsedCount)
                put("psTruncated", psTruncated)
                put("psError", psError)
                put("runningProcessCount", if (psOk) processes.size else JSONObject.NULL)

                // Pre-aggregate ALL processes by (userId, packageName, uid) with explicit PayloadGuard budget.
                val grouped = LinkedHashMap<Triple<Int, String, Int>, MutableList<RawProcessEntry>>()
                for (p in processes) {
                    grouped.getOrPut(Triple(p.userId, p.packageName, p.uid)) { mutableListOf() }.add(p)
                }
                val groupsArr = JSONArray()
                var usedBytes = 4_096 // Reserve envelope headroom for CPU/RAM/metadata.
                var groupTruncated = false
                for ((key, list) in grouped) {
                    val (userId, pkg, uid) = key
                    val uniquePids = list.distinctBy { it.pid }
                    val cpuSamples = uniquePids.mapNotNull { cpuByPid[it.pid] }
                    val cpuSum = if (cpuSamples.isNotEmpty()) cpuSamples.sum().coerceIn(0.0, 100.0) else null
                    val rssVals = uniquePids.mapNotNull { it.rssKb }
                    val rssBytes = if (rssVals.isNotEmpty()) rssVals.sum() * 1024L else null
                    val runState = procStates[uid to pkg] ?: AppRunState.UNKNOWN
                    val item = JSONObject()
                        .put("pkg", pkg)
                        .put("uid", uid)
                        .put("u", userId)
                        .put("cnt", uniquePids.size)
                        .put("names", JSONArray().apply { uniquePids.map { it.processName }.distinct().sorted().forEach { put(it) } })
                        .put("pids", JSONArray().apply { uniquePids.forEach { put(it.pid) } })
                        .put("cpu", cpuSum ?: JSONObject.NULL)
                        .put("rss", rssBytes ?: JSONObject.NULL)
                        .put("st", runState.name)
                    val itemBytes = PayloadGuard.utf8ByteSize(item.toString())
                    if (!PayloadGuard.canAppend(usedBytes, itemBytes)) {
                        groupTruncated = true
                        break
                    }
                    usedBytes += itemBytes + 1
                    groupsArr.put(item)
                }
                if (groupTruncated) {
                    psTruncated = true
                    put("psTruncated", true)
                }
                put("groups", groupsArr)
                put("payloadBudgetUsed", usedBytes)
            }
        }.toString()
    }

    /**
     * Read-only extended resources stage: ZRAM/Swap, GPU (KGSL/devfreq), Disk I/O, Storage temp, and Network counters.
     * Each block fails independently without aborting the others.
     */
    override fun readResourceStats(
        includeZram: Boolean,
        includeGpu: Boolean,
        includeDisk: Boolean,
        includeNet: Boolean,
    ): String = withShellIdentity {
        val startNs = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        val elapsedMonoMs = SystemClock.elapsedRealtime()

        val root = JSONObject().put("ok", true).put("timestampMs", nowMs)

        if (includeZram) {
            val memRaw = readProcFile("/proc/meminfo").orEmpty()
            val memExt = SystemResourceParsers.parseMemInfoExtended(memRaw)
            val swapsRaw = readProcFile("/proc/swaps")
            val swapZramCount = SystemResourceParsers.parseZramSwapsCount(swapsRaw)
            val zramDirs = findZramDirs()
            val devices = zramDirs.map { dir ->
                val diskSize = readProcFile("${dir.path}/disksize")?.trim()?.toLongOrNull()
                val mmStat = SystemResourceParsers.parseZramMmStat(readProcFile("${dir.path}/mm_stat"))
                diskSize to mmStat
            }
            val zram = SystemResourceParsers.buildZramSnapshot(memExt, devices, swapZramCount, nowMs)
            root.put("zram", JSONObject().apply {
                put("available", zram.available)
                put("configuredBytes", zram.configuredBytes ?: JSONObject.NULL)
                put("origDataBytes", zram.origDataBytes ?: JSONObject.NULL)
                put("comprDataBytes", zram.comprDataBytes ?: JSONObject.NULL)
                put("memUsedTotalBytes", zram.memUsedTotalBytes ?: JSONObject.NULL)
                put("compressionRatio", zram.compressionRatio ?: JSONObject.NULL)
                put("usagePercent", zram.usagePercent ?: JSONObject.NULL)
                put("swapTotalBytes", zram.swapTotalBytes ?: JSONObject.NULL)
                put("swapUsedBytes", zram.swapUsedBytes ?: JSONObject.NULL)
                put("swapFreeBytes", zram.swapFreeBytes ?: JSONObject.NULL)
                put("deviceCount", zram.deviceCount)
            })
        }

        if (includeGpu) {
            val gpu = readGpuSnapshot(nowMs)
            root.put("gpu", JSONObject().apply {
                put("available", gpu.available)
                put("modelName", gpu.modelName ?: JSONObject.NULL)
                put("usagePercent", gpu.usagePercent ?: JSONObject.NULL)
                put("currentFreqMhz", gpu.currentFreqMhz ?: JSONObject.NULL)
                put("maxFreqMhz", gpu.maxFreqMhz ?: JSONObject.NULL)
                put("temperatureC", gpu.temperatureC ?: JSONObject.NULL)
                put("sourceLabel", gpu.sourceLabel)
            })
        }

        if (includeDisk) {
            val rawDisk = readProcFile("/proc/diskstats")
            val counters = SystemResourceParsers.parseDiskStats(rawDisk)
            val rate = synchronized(resourceLock) {
                val r = if (prevDiskElapsedMs > 0L && elapsedMonoMs > prevDiskElapsedMs) {
                    SystemResourceParsers.computeDiskRate(prevDiskCounters, counters, elapsedMonoMs - prevDiskElapsedMs)
                } else {
                    SystemResourceParsers.DiskRateResult(null, null, null)
                }
                if (counters.isNotEmpty()) {
                    prevDiskCounters = counters
                    prevDiskElapsedMs = elapsedMonoMs
                }
                r
            }
            val label = counters.joinToString(", ") { it.deviceName }.ifEmpty { null }
            val storageTempC = readThermalTempC(AppNetworkParsers.ThermalSensorKind.STORAGE)
            root.put("disk", JSONObject().apply {
                put("ioAvailable", counters.isNotEmpty())
                put("deviceLabel", label ?: JSONObject.NULL)
                put("readBps", rate.readBytesPerSec ?: JSONObject.NULL)
                put("writeBps", rate.writeBytesPerSec ?: JSONObject.NULL)
                put("activePct", rate.activePercent ?: JSONObject.NULL)
                put("temperatureC", storageTempC ?: JSONObject.NULL)
            })
        }

        if (includeNet) {
            val rawNet = readProcFile("/proc/net/dev")
            val counters = SystemResourceParsers.parseProcNetDev(rawNet)
            val rate = synchronized(resourceLock) {
                val r = if (prevNetElapsedMs > 0L && elapsedMonoMs > prevNetElapsedMs) {
                    SystemResourceParsers.computeNetRateFromCounters(prevNetCounters, counters, elapsedMonoMs - prevNetElapsedMs)
                } else {
                    SystemResourceParsers.NetRateResult(null, null, 0L, 0L)
                }
                if (counters.isNotEmpty()) {
                    prevNetCounters = counters
                    prevNetElapsedMs = elapsedMonoMs
                }
                r
            }
            root.put("net", JSONObject().apply {
                put("available", counters.isNotEmpty())
                put("rxBps", rate.rxBytesPerSec ?: JSONObject.NULL)
                put("txBps", rate.txBytesPerSec ?: JSONObject.NULL)
                put("rxDelta", rate.totalRxDelta)
                put("txDelta", rate.totalTxDelta)
            })
        }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        root.put("elapsedMs", elapsedMs).toString()
    }

    /**
     * Reads per-UID network statistics inside UserService via `dumpsys netstats detail` / `--uid`
     * with `/proc/net/xt_qtaguid/stats` fallback. Keeps raw netstats inside UserService and returns
     * only compact delta rates + session bytes per UID.
     */
    override fun readAppNetworkStats(maxEntries: Int): String = withShellIdentity {
        val startNs = System.nanoTime()
        val elapsedMonoMs = SystemClock.elapsedRealtime()
        val limit = maxEntries.coerceIn(20, 250)

        var truncated = false
        var error = ""
        var parsed = AppNetworkParsers.AppNetParseResult()

        val detailRes = BoundedShellRunner.run(4_500L, 1_536 * 1024, "/system/bin/dumpsys", "netstats", "detail")
        if (!detailRes.timedOut && detailRes.exitCode == 0 && detailRes.output.isNotBlank()) {
            truncated = detailRes.truncated
            parsed = AppNetworkParsers.parseDumpsysNetstats(detailRes.output)
        } else {
            error = if (detailRes.timedOut) "netstats_timeout" else "netstats_exit_${detailRes.exitCode}"
        }

        if (!parsed.available) {
            val uidRes = BoundedShellRunner.run(3_500L, 1_024 * 1024, "/system/bin/dumpsys", "netstats", "--uid")
            if (!uidRes.timedOut && uidRes.exitCode == 0 && uidRes.output.isNotBlank()) {
                truncated = uidRes.truncated
                parsed = AppNetworkParsers.parseDumpsysNetstats(uidRes.output)
            }
        }

        if (!parsed.available) {
            val qtag = readProcFile("/proc/net/xt_qtaguid/stats")
            val qParsed = AppNetworkParsers.parseXtQtaguid(qtag)
            if (qParsed.available) {
                parsed = qParsed
                truncated = false
                error = ""
            }
        }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        if (!parsed.available) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("available", false)
                .put("format", parsed.formatLabel)
                .put("truncated", truncated)
                .put("error", error.ifEmpty { "app_netstats_unavailable" })
                .put("elapsedMs", elapsedMs)
                .toString()
        }

        val statsMap = synchronized(appNetLock) {
            val sourceChanged = appNetSourceLabel.isNotEmpty() && appNetSourceLabel != parsed.formatLabel
            val prevMap = if (sourceChanged) null else prevAppNetBytes
            val deltaElapsed = if (!sourceChanged && prevAppNetElapsedMs > 0L && elapsedMonoMs > prevAppNetElapsedMs) {
                elapsedMonoMs - prevAppNetElapsedMs
            } else 0L
            val (computed, nextSession) = AppNetworkParsers.computePerUidDelta(
                previous = prevMap,
                current = parsed.byUid,
                prevSession = appNetSessionByUid,
                elapsedMs = deltaElapsed,
                sourceLabel = parsed.formatLabel,
            )
            prevAppNetBytes = parsed.byUid
            prevAppNetElapsedMs = elapsedMonoMs
            appNetSessionByUid = nextSession
            appNetSourceLabel = parsed.formatLabel
            computed
        }

        val ordered = statsMap.values
            .sortedWith(
                compareByDescending<AppNetworkStats> { it.totalBytesPerSec ?: -1.0 }
                    .thenByDescending { it.sessionTotalBytes }
                    .thenByDescending { (it.totalWifiBytes ?: 0L) + (it.totalMobileBytes ?: 0L) },
            )
            .take(limit)

        JSONObject().apply {
            put("ok", true)
            put("available", true)
            put("format", parsed.formatLabel)
            put("truncated", truncated || statsMap.size > limit)
            put("error", "")
            put("elapsedMs", elapsedMs)
            put("entries", JSONArray().apply {
                for (e in ordered) {
                    put(
                        JSONObject()
                            .put("uid", e.uid)
                            .put("rxBps", e.rxBytesPerSec ?: JSONObject.NULL)
                            .put("txBps", e.txBytesPerSec ?: JSONObject.NULL)
                            .put("sRx", e.sessionRxBytes)
                            .put("sTx", e.sessionTxBytes)
                            .put("wRx", e.wifiRxBytes ?: JSONObject.NULL)
                            .put("wTx", e.wifiTxBytes ?: JSONObject.NULL)
                            .put("mRx", e.mobileRxBytes ?: JSONObject.NULL)
                            .put("mTx", e.mobileTxBytes ?: JSONObject.NULL),
                    )
                }
            })
        }.toString()
    }

    override fun resetDeltaBaselines() = withShellIdentity {
        synchronized(cpuLock) {
            prevFastTotalStat = null
            prevCoreStats = emptyMap()
            prevFastTotalStatTimeMs = 0L
            prevProcTotalStat = null
            prevProcTotalStatTimeMs = 0L
            prevPidStats = emptyMap()
        }
        synchronized(resourceLock) {
            prevDiskCounters = emptyList()
            prevDiskElapsedMs = 0L
            prevNetCounters = emptyList()
            prevNetElapsedMs = 0L
        }
        synchronized(appNetLock) {
            prevAppNetBytes = null
            prevAppNetElapsedMs = 0L
            appNetSourceLabel = ""
        }
    }

    override fun readMeminfoPss(maxEntries: Int): String = withShellIdentity {
        val startNs = System.nanoTime()
        val limit = maxEntries.coerceIn(50, 300)
        val memRes = BoundedShellRunner.run(4_500L, 768 * 1024, "/system/bin/dumpsys", "meminfo")
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        if (memRes.timedOut) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("error", "meminfo_timeout")
                .put("truncated", memRes.truncated)
                .put("elapsedMs", elapsedMs)
                .toString()
        }
        if (memRes.exitCode != 0) {
            return@withShellIdentity JSONObject()
                .put("ok", false)
                .put("error", "meminfo_exit_${memRes.exitCode}")
                .put("truncated", memRes.truncated)
                .put("elapsedMs", elapsedMs)
                .toString()
        }
        val parsed = TaskManagerParsers.parseDumpsysMeminfoPss(memRes.output)
        val topByPid = parsed.pssBytesByPid.entries.sortedByDescending { it.value }.take(limit)
        val topByName = parsed.pssBytesByProcessName.entries.sortedByDescending { it.value }.take(limit)
        val ok = topByPid.isNotEmpty() || topByName.isNotEmpty()

        JSONObject().apply {
            put("ok", ok)
            put("elapsedMs", elapsedMs)
            put("truncated", memRes.truncated || parsed.pssBytesByPid.size > limit)
            put("error", if (ok) "" else "meminfo_unrecognized")
            put("byPid", JSONObject().apply { for ((pid, bytes) in topByPid) put(pid.toString(), bytes) })
            put("byName", JSONObject().apply { for ((name, bytes) in topByName) put(name, bytes) })
        }.toString()
    }

    override fun readBatteryStatsSummary(maxEntries: Int): String = withShellIdentity {
        val startNs = System.nanoTime()
        val nowMs = System.currentTimeMillis()
        val limit = maxEntries.coerceIn(20, 200)
        val bootId = readBootId()

        val prev = synchronized(batteryStatsLock) { prevBatteryStats }
        val checkinRes = BoundedShellRunner.run(5_000L, 1_536 * 1024, "/system/bin/dumpsys", "batterystats", "--checkin")
        var snapshot = if (!checkinRes.timedOut && checkinRes.exitCode == 0 && checkinRes.output.isNotBlank()) {
            TaskManagerParsers.parseBatteryStatsCheckin(
                raw = checkinRes.output,
                bootId = bootId,
                nominalVoltageV = BatteryStatsSnapshot.DEFAULT_NOMINAL_VOLTAGE_V,
                previous = prev,
                timestampMs = nowMs,
                truncated = checkinRes.truncated,
            )
        } else {
            BatteryStatsSnapshot(
                available = false,
                formatLabel = if (checkinRes.timedOut) "checkin_timeout" else "checkin_exit_${checkinRes.exitCode}",
                bootId = bootId,
                truncated = checkinRes.truncated,
                error = if (checkinRes.timedOut) "checkin_timeout" else "checkin_exit_${checkinRes.exitCode}",
                timestampMs = nowMs,
            )
        }

        val hasPowerEntries = snapshot.byUid.values.any { it.consumedMah != null || it.avgPowerMw != null }
        if (!snapshot.available || !hasPowerEntries) {
            val textRes = BoundedShellRunner.run(5_000L, 1_024 * 1024, "/system/bin/dumpsys", "batterystats")
            if (!textRes.timedOut && textRes.exitCode == 0 && textRes.output.isNotBlank()) {
                val fallback = TaskManagerParsers.parseBatteryStatsTextFallback(
                    raw = textRes.output,
                    bootId = bootId,
                    nominalVoltageV = BatteryStatsSnapshot.DEFAULT_NOMINAL_VOLTAGE_V,
                    previous = prev,
                    timestampMs = nowMs,
                    truncated = textRes.truncated,
                )
                if (fallback.available && fallback.byUid.isNotEmpty()) snapshot = fallback
            }
        }

        if (snapshot.available) {
            synchronized(batteryStatsLock) { prevBatteryStats = snapshot }
        }

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        val sortedUids = snapshot.byUid.values
            .sortedWith(
                compareByDescending<AppPowerStats> { it.avgPowerMw ?: -1.0 }
                    .thenByDescending { it.consumedMah ?: -1.0 }
                    .thenByDescending { it.foregroundMs ?: -1L },
            )
            .take(limit)

        val dominantMode = when {
            sortedUids.any { it.estimateMode == PowerEstimateMode.DELTA_INTERVAL } -> PowerEstimateMode.DELTA_INTERVAL
            sortedUids.any { it.estimateMode == PowerEstimateMode.CUMULATIVE_AVG } -> PowerEstimateMode.CUMULATIVE_AVG
            else -> PowerEstimateMode.NONE
        }

        JSONObject().apply {
            put("ok", snapshot.available)
            put("elapsedMs", elapsedMs)
            put("format", snapshot.formatLabel)
            put("error", snapshot.error)
            put("truncated", snapshot.truncated || snapshot.byUid.size > limit)
            put("resetDetected", snapshot.resetDetected)
            put("windowMs", snapshot.windowMs ?: JSONObject.NULL)
            put("startClockTimeMs", snapshot.startClockTimeMs ?: JSONObject.NULL)
            put("estimateMode", dominantMode.name)
            put("entries", JSONArray().apply {
                for (p in sortedUids) {
                    put(
                        JSONObject()
                            .put("uid", p.uid)
                            .put("mah", p.consumedMah ?: JSONObject.NULL)
                            .put("mw", p.avgPowerMw ?: JSONObject.NULL)
                            .put("fgMs", p.foregroundMs ?: JSONObject.NULL)
                            .put("bgMs", p.backgroundMs ?: JSONObject.NULL)
                            .put("wlMs", p.wakeLockMs ?: JSONObject.NULL)
                            .put("wlCnt", p.wakeLockCount ?: JSONObject.NULL)
                            .put("mobRx", p.mobileRxBytes ?: JSONObject.NULL)
                            .put("mobTx", p.mobileTxBytes ?: JSONObject.NULL)
                            .put("wifiRx", p.wifiRxBytes ?: JSONObject.NULL)
                            .put("wifiTx", p.wifiTxBytes ?: JSONObject.NULL)
                            .put("winMs", p.statsWindowMs ?: JSONObject.NULL)
                            .put("dWinMs", p.deltaWindowMs ?: JSONObject.NULL)
                            .put("mode", p.estimateMode.name),
                    )
                }
            })
        }.toString()
    }

    override fun readAppSnapshot(packageName: String?, userId: Int): String = withShellIdentity {
        if (!TaskManagerSafetyPolicy.isValidPackageName(packageName) || userId < 0) {
            return@withShellIdentity JSONObject().put("ok", false).put("error", "invalid_args").toString()
        }
        val pkg = packageName!!.trim()
        val psRes = runPsWithFallback()
        if (psRes.exitCode != 0 || psRes.parsed.parsedCount == 0) {
            return@withShellIdentity JSONObject().put("ok", false).put("error", "ps_unavailable").toString()
        }
        val matching = psRes.parsed.processes.filter { it.packageName == pkg && it.userId == userId }
        JSONObject()
            .put("ok", true)
            .put("processCount", matching.size)
            .put("processNames", JSONArray().apply { matching.map { it.processName }.distinct().forEach { put(it) } })
            .toString()
    }

    override fun loadAppIconPng(packageName: String?, userId: Int, sizePx: Int): ByteArray? = withShellIdentity {
        if (!TaskManagerSafetyPolicy.isValidPackageName(packageName)) return@withShellIdentity null
        val pm = shellContext()?.packageManager ?: return@withShellIdentity null
        val clamped = sizePx.coerceIn(32, 96)
        val drawable: Drawable = runCatching { pm.getApplicationIcon(packageName!!.trim()) }.getOrNull()
            ?: return@withShellIdentity null
        val bitmap = drawableToBitmap(drawable, clamped)
        val out = ByteArrayOutputStream()
        val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
        if (ok) out.toByteArray() else null
    }

    override fun forceStopPackage(packageName: String?, userId: Int, expectedUid: Int): String = withShellIdentity {
        val pkg = packageName?.trim().orEmpty()
        if (!TaskManagerSafetyPolicy.isValidPackageName(pkg)) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, -1, 0, "invalid_package")
        }
        if (userId < 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, ProtectionReason.MULTI_USER_UNVERIFIED, -1, 0, "user_all_forbidden")
        }

        val users = readUsers()
        val userVerified = userId == 0 || users.any { it.userId == userId }
        val supportsUserFlag = detectUserFlagSupport()
        val launchers = queryDefaultLaunchers()

        val pm = shellContext()?.packageManager
        val userPkgUidsRes = BoundedShellRunner.run(4_000L, 512 * 1024, "/system/bin/pm", "list", "packages", "-U", "--user", userId.toString())
        if (userPkgUidsRes.timedOut || userPkgUidsRes.exitCode != 0 || userPkgUidsRes.truncated) {
            return@withShellIdentity stopReply(
                pkg,
                userId,
                ForceStopStatus.PROTECTED_SKIPPED,
                ProtectionReason.METADATA_UNVERIFIED,
                userPkgUidsRes.exitCode,
                -1,
                if (userPkgUidsRes.truncated) "pm_list_truncated" else "pm_list_failed",
            )
        }
        val userPkgUids = TaskManagerParsers.parsePackagesWithUids(userPkgUidsRes.output)
        if (userPkgUids.isEmpty()) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, ProtectionReason.METADATA_UNVERIFIED, 0, -1, "pm_list_empty")
        }

        val uidsForPkg = userPkgUids[pkg].orEmpty()
        val actualUid = if (uidsForPkg.size == 1) uidsForPkg.first() else -1
        if (actualUid < 0) {
            return@withShellIdentity stopReply(
                pkg,
                userId,
                ForceStopStatus.PROTECTED_SKIPPED,
                if (userId != 0 && !userVerified) ProtectionReason.MULTI_USER_UNVERIFIED else ProtectionReason.NOT_INSTALLED_FOR_USER,
                -1,
                0,
                "not_installed_for_user",
            )
        }
        if (expectedUid > 0 && actualUid != expectedUid) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, ProtectionReason.UID_MISMATCH, -1, 0, "uid_mismatch")
        }

        val sharedPackages = userPkgUids.entries
            .filter { actualUid in it.value }
            .map { it.key }
            .distinct()
            .sorted()

        val isPersistent = if (userId == 0 && pm != null) {
            runCatching {
                val ai = if (Build.VERSION.SDK_INT >= 33) {
                    pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getApplicationInfo(pkg, 0)
                }
                (ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
            }.getOrDefault(false)
        } else {
            false
        }

        val reason = TaskManagerSafetyPolicy.evaluateProtection(
            packageName = pkg,
            uid = actualUid,
            userId = userId,
            isPersistent = isPersistent,
            sharedUidPackages = sharedPackages,
            launcherPackages = launchers,
            userVerified = userVerified,
            supportsUserFlag = supportsUserFlag,
            selfPackage = context?.packageName ?: TaskManagerSafetyPolicy.SELF_PACKAGE,
        )
        if (reason != ProtectionReason.NONE) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.PROTECTED_SKIPPED, reason, -1, 0, "protected:${reason.name}")
        }

        val command = TaskManagerSafetyPolicy.buildForceStopCommand(pkg, userId)
            ?: return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, -1, 0, "invalid_command")

        val res = BoundedShellRunner.run(5_000L, 64 * 1024, *command.toTypedArray())
        if (res.timedOut) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.UNVERIFIED, ProtectionReason.NONE, res.exitCode, -1, "force_stop_timeout")
        }
        if (res.exitCode != 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.FAILED, ProtectionReason.NONE, res.exitCode, -1, res.output.trim().take(160))
        }

        runCatching { Thread.sleep(250L) }
        val verifyPs = runPsWithFallback()
        if (verifyPs.timedOut || verifyPs.exitCode != 0 || verifyPs.truncated || verifyPs.parsed.parsedCount == 0) {
            return@withShellIdentity stopReply(pkg, userId, ForceStopStatus.UNVERIFIED, ProtectionReason.NONE, 0, -1, "verify_ps_invalid")
        }
        val remaining = verifyPs.parsed.processes.count { it.packageName == pkg && it.userId == userId }
        val status = if (remaining == 0) ForceStopStatus.SUCCESS_VERIFIED else ForceStopStatus.STILL_RUNNING
        stopReply(pkg, userId, status, ProtectionReason.NONE, 0, remaining, if (remaining == 0) "verified" else "remaining=$remaining")
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun readCpuFrequencies(coreCount: Int): Pair<Double?, Double?> {
        var maxCurMhz: Double? = null
        var maxCapMhz = cachedCpuMaxMhz
        val needMax = maxCapMhz == null
        for (i in 0 until coreCount.coerceAtMost(16)) {
            val cur = SystemResourceParsers.parseCpuFreqKhzToMhz(
                readProcFile("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq"),
            )
            if (cur != null && (maxCurMhz == null || cur > maxCurMhz)) maxCurMhz = cur
            if (needMax) {
                val cap = SystemResourceParsers.parseCpuFreqKhzToMhz(
                    readProcFile("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq"),
                )
                if (cap != null && (maxCapMhz == null || cap > maxCapMhz)) maxCapMhz = cap
            }
        }
        if (needMax && maxCapMhz != null) cachedCpuMaxMhz = maxCapMhz
        return maxCurMhz to maxCapMhz
    }

    private fun findZramDirs(): List<File> = runCatching {
        val base = File("/sys/block")
        base.listFiles { f -> f.isDirectory && f.name.startsWith("zram") }
            ?.sortedBy { it.name }
            .orEmpty()
    }.getOrDefault(emptyList())

    private fun probeGpuReadable(): Boolean {
        val kgsl = File("/sys/class/kgsl/kgsl-3d0")
        if (kgsl.isDirectory && (
                File(kgsl, "gpu_busy_percentage").canRead() ||
                    File(kgsl, "gpubusy").canRead() ||
                    File(kgsl, "clock_mhz").canRead() ||
                    File(kgsl, "gpuclk").canRead()
                )
        ) {
            return true
        }
        return findGpuDevfreqDir() != null
    }

    private fun findGpuDevfreqDir(): File? = runCatching {
        File("/sys/class/devfreq").listFiles { f ->
            f.isDirectory && (f.name.contains("gpu", ignoreCase = true) || f.name.contains("kgsl", ignoreCase = true))
        }?.firstOrNull()
    }.getOrNull()

    private fun readGpuSnapshot(nowMs: Long): GpuSnapshot {
        val kgsl = File("/sys/class/kgsl/kgsl-3d0")
        if (kgsl.isDirectory) {
            val model = cachedGpuModel ?: readProcFile("${kgsl.path}/gpu_model")?.trim()?.takeIf { it.isNotEmpty() }
                ?.also { cachedGpuModel = it }
            val busy = SystemResourceParsers.parsePercentNumber(readProcFile("${kgsl.path}/gpu_busy_percentage"))
                ?: SystemResourceParsers.parseKgslBusyPair(readProcFile("${kgsl.path}/gpubusy"))
            val curMhz = SystemResourceParsers.parseFrequencyToMhz(readProcFile("${kgsl.path}/clock_mhz"))
                ?: SystemResourceParsers.parseFrequencyToMhz(readProcFile("${kgsl.path}/gpuclk"))
            val maxMhz = cachedGpuMaxMhz
                ?: SystemResourceParsers.parseFrequencyToMhz(readProcFile("${kgsl.path}/max_gpuclk"))
                    ?.also { cachedGpuMaxMhz = it }
            val tempC = readThermalTempC(AppNetworkParsers.ThermalSensorKind.GPU)
            if (model != null || busy != null || curMhz != null) {
                return GpuSnapshot(
                    available = true,
                    modelName = model,
                    usagePercent = busy,
                    currentFreqMhz = curMhz,
                    maxFreqMhz = maxMhz,
                    temperatureC = tempC,
                    sourceLabel = "KGSL",
                    timestampMs = nowMs,
                )
            }
        }
        val devfreq = findGpuDevfreqDir()
        if (devfreq != null) {
            val curMhz = SystemResourceParsers.parseFrequencyToMhz(readProcFile("${devfreq.path}/cur_freq"))
            val maxMhz = cachedGpuMaxMhz
                ?: SystemResourceParsers.parseFrequencyToMhz(readProcFile("${devfreq.path}/max_freq"))
                    ?.also { cachedGpuMaxMhz = it }
            val busy = SystemResourceParsers.parsePercentNumber(readProcFile("${devfreq.path}/load"))
            val tempC = readThermalTempC(AppNetworkParsers.ThermalSensorKind.GPU)
            if (curMhz != null || busy != null) {
                return GpuSnapshot(
                    available = true,
                    modelName = devfreq.name,
                    usagePercent = busy,
                    currentFreqMhz = curMhz,
                    maxFreqMhz = maxMhz,
                    temperatureC = tempC,
                    sourceLabel = "devfreq",
                    timestampMs = nowMs,
                )
            }
        }
        return GpuSnapshot(available = false, sourceLabel = "unavailable", timestampMs = nowMs)
    }

    private fun ensureThermalZonesScanned() {
        synchronized(thermalLock) {
            if (thermalScanned) return
            thermalScanned = true
            runCatching {
                File("/sys/class/thermal").listFiles { f -> f.isDirectory && f.name.startsWith("thermal_zone") }
                    ?.sortedBy { it.name }
                    ?.forEach { zone ->
                        val type = readProcFile("${zone.path}/type")?.trim().orEmpty()
                        val kind = AppNetworkParsers.classifyThermalZoneType(type)
                        if (kind == AppNetworkParsers.ThermalSensorKind.OTHER) return@forEach
                        val tempFile = "${zone.path}/temp"
                        if (SystemResourceParsers.parseThermalTempC(readProcFile(tempFile)) == null) return@forEach
                        when (kind) {
                            AppNetworkParsers.ThermalSensorKind.CPU -> if (cachedCpuThermalPath == null) cachedCpuThermalPath = tempFile
                            AppNetworkParsers.ThermalSensorKind.GPU -> if (cachedGpuThermalPath == null) cachedGpuThermalPath = tempFile
                            AppNetworkParsers.ThermalSensorKind.STORAGE -> if (cachedStorageThermalPath == null) cachedStorageThermalPath = tempFile
                            AppNetworkParsers.ThermalSensorKind.OTHER -> Unit
                        }
                    }
            }
        }
    }

    private fun readThermalTempC(kind: AppNetworkParsers.ThermalSensorKind): Double? {
        ensureThermalZonesScanned()
        val path = synchronized(thermalLock) {
            when (kind) {
                AppNetworkParsers.ThermalSensorKind.CPU -> cachedCpuThermalPath
                AppNetworkParsers.ThermalSensorKind.GPU -> cachedGpuThermalPath
                AppNetworkParsers.ThermalSensorKind.STORAGE -> cachedStorageThermalPath
                AppNetworkParsers.ThermalSensorKind.OTHER -> null
            }
        } ?: return null
        return SystemResourceParsers.parseThermalTempC(readProcFile(path))
    }

    private fun readVerifiedProcStatesCached(nowMs: Long): Map<Pair<Int, String>, AppRunState> {
        if (nowMs - lastProcStatesMs < 5_000L && cachedProcStates.isNotEmpty()) return cachedProcStates
        lastProcStatesMs = nowMs
        val res = BoundedShellRunner.run(2_500L, 512 * 1024, "/system/bin/dumpsys", "activity", "processes")
        if (!res.timedOut && res.exitCode == 0 && res.output.isNotBlank()) {
            val parsed = AppNetworkParsers.parseVerifiedProcessStates(res.output)
            if (parsed.isNotEmpty()) cachedProcStates = parsed
        }
        return cachedProcStates
    }

    private data class PsCallResult(
        val exitCode: Int,
        val timedOut: Boolean,
        val truncated: Boolean,
        val parsed: TaskManagerParsers.PsParseResult,
    )

    private fun runPsWithFallback(): PsCallResult {
        val primary = BoundedShellRunner.run(3_500L, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,VSZ,S,ARGS")
        val primaryParsed = if (primary.output.isNotBlank()) TaskManagerParsers.parsePsOutputDetailed(primary.output) else TaskManagerParsers.PsParseResult()
        if (primaryParsed.parsedCount > 0) {
            return PsCallResult(primary.exitCode, primary.timedOut, primary.truncated, primaryParsed)
        }
        val fallback = BoundedShellRunner.run(3_500L, 512 * 1024, "/system/bin/ps", "-A", "-o", "PID,PPID,UID,RSS,S,NAME")
        val fbParsed = if (fallback.output.isNotBlank()) TaskManagerParsers.parsePsOutputDetailed(fallback.output) else TaskManagerParsers.PsParseResult()
        return PsCallResult(fallback.exitCode, fallback.timedOut, fallback.truncated, fbParsed)
    }

    private fun stopReply(
        pkg: String,
        userId: Int,
        status: ForceStopStatus,
        reason: ProtectionReason,
        exitCode: Int,
        remaining: Int,
        detail: String,
    ): String = JSONObject()
        .put("packageName", pkg)
        .put("userId", userId)
        .put("status", status.name)
        .put("protectionReason", reason.name)
        .put("exitCode", exitCode)
        .put("remainingProcesses", remaining)
        .put("detail", detail)
        .toString()

    private fun readUsers(): List<AndroidUserInfo> {
        val res = BoundedShellRunner.run(3_000L, 64 * 1024, "/system/bin/cmd", "package", "list", "users")
        return if (!res.timedOut && res.exitCode == 0) {
            TaskManagerParsers.parseUsers(res.output).ifEmpty {
                listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY))
            }
        } else {
            listOf(AndroidUserInfo(0, "Owner", "0", UserProfileBadge.PRIMARY))
        }
    }

    private fun detectUserFlagSupport(): Boolean {
        supportsUserFlagCache?.let { return it }
        val res = BoundedShellRunner.run(2_500L, 48 * 1024, "/system/bin/cmd", "activity", "help")
        val supported = !res.timedOut &&
            res.output.contains("force-stop", ignoreCase = true) &&
            res.output.contains("--user", ignoreCase = true)
        supportsUserFlagCache = supported
        return supported
    }

    private fun queryDefaultLaunchers(): Set<String> {
        val pm = shellContext()?.packageManager ?: return emptySet()
        return runCatching {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun readInstalledAppsInternal(users: List<AndroidUserInfo>): List<InstalledAppDescriptor> {
        val pm = shellContext()?.packageManager ?: return emptyList()
        val userById = users.associateBy { it.userId }
        val result = ArrayList<InstalledAppDescriptor>()

        val pkgInfos = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrDefault(emptyList())

        val uidOwners0 = HashMap<Int, MutableList<String>>()
        for (pi in pkgInfos) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            uidOwners0.getOrPut(ai.uid) { mutableListOf() }.add(pkg)
        }
        val labelByPkg = HashMap<String, String>(pkgInfos.size)
        val systemByPkg = HashMap<String, Boolean>(pkgInfos.size)
        val persistentByPkg = HashMap<String, Boolean>(pkgInfos.size)

        for (pi in pkgInfos) {
            val ai = pi.applicationInfo ?: continue
            val pkg = pi.packageName ?: continue
            if (!TaskManagerSafetyPolicy.isValidPackageName(pkg) && pkg != "android") continue
            val label = runCatching { pm.getApplicationLabel(ai)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            val isSystem = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isPersistent = (ai.flags and ApplicationInfo.FLAG_PERSISTENT) != 0
            labelByPkg[pkg] = label
            systemByPkg[pkg] = isSystem
            persistentByPkg[pkg] = isPersistent

            if (TaskManagerSafetyPolicy.userIdOf(ai.uid) == 0) {
                val u0 = userById[0]
                result.add(
                    InstalledAppDescriptor(
                        packageName = pkg,
                        label = label,
                        uid = ai.uid,
                        userId = 0,
                        userBadge = UserProfileBadge.PRIMARY,
                        userLabel = u0?.name ?: "Owner",
                        isSystemApp = isSystem,
                        isPersistent = isPersistent,
                        sharedUidPackages = uidOwners0[ai.uid]?.distinct()?.sorted().orEmpty(),
                    ),
                )
            }
        }

        for (user in users) {
            if (user.userId == 0) continue
            val res = BoundedShellRunner.run(3_500L, 512 * 1024, "/system/bin/pm", "list", "packages", "-U", "--user", user.userId.toString())
            if (res.timedOut || res.exitCode != 0 || res.truncated) continue
            val pkgUids = TaskManagerParsers.parsePackagesWithUids(res.output)
            val uidOwners = HashMap<Int, MutableList<String>>()
            for ((pkg, uids) in pkgUids) {
                for (uid in uids) uidOwners.getOrPut(uid) { mutableListOf() }.add(pkg)
            }
            for ((pkg, uids) in pkgUids) {
                if (!TaskManagerSafetyPolicy.isValidPackageName(pkg)) continue
                val uid = uids.firstOrNull { TaskManagerSafetyPolicy.userIdOf(it) == user.userId } ?: continue
                result.add(
                    InstalledAppDescriptor(
                        packageName = pkg,
                        label = labelByPkg[pkg] ?: pkg,
                        uid = uid,
                        userId = user.userId,
                        userBadge = user.badge,
                        userLabel = user.name,
                        isSystemApp = systemByPkg[pkg] ?: false,
                        isPersistent = persistentByPkg[pkg] ?: false,
                        sharedUidPackages = uidOwners[uid]?.distinct()?.sorted().orEmpty(),
                    ),
                )
            }
        }
        return result
    }

    private fun readProcFile(path: String): String? = runCatching {
        val f = File(path)
        if (!f.canRead()) return@runCatching null
        f.readText(Charsets.UTF_8)
    }.getOrNull()

    private fun readBootId(): String {
        val fromProc = readProcFile("/proc/sys/kernel/random/boot_id")?.trim()?.takeIf { it.isNotEmpty() }
        if (fromProc != null) return fromProc
        return runCatching {
            val cr = shellContext()?.contentResolver ?: return@runCatching ""
            "boot_count_${Settings.Global.getInt(cr, Settings.Global.BOOT_COUNT, -1)}"
        }.getOrDefault("")
    }

    private fun readSemPlatformInt(): Int = runCatching {
        Build.VERSION::class.java.getField("SEM_PLATFORM_INT").getInt(null)
    }.getOrDefault(0)

    private fun drawableToBitmap(drawable: Drawable, sizePx: Int): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null &&
            drawable.bitmap.width == sizePx && drawable.bitmap.height == sizePx
        ) {
            return drawable.bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }
}
