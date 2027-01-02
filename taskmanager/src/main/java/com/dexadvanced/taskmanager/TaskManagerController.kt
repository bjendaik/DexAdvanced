package com.dexadvanced.taskmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.os.BatteryManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates Task Manager telemetry polling, app icon caching, and safe force-stop actions.
 *
 * Resource & lifecycle invariants:
 * - No background Service or long-term usage history storage.
 * - Monitoring loop runs ONLY while the Task Manager UI is visible and resumed.
 * - Immediately cancels jobs on pause/stop/dispose/package update/removal.
 * - Uses throttled cadences (CPU/battery ~1.5s, RAM/ps ~3.5s, dumpsys meminfo PSS >=12s, batterystats >=45s).
 */
object TaskManagerController {
    const val MODULE_ID = "taskmanager"
    private const val FAST_TICK_MS = 1_500L
    private const val PROCESS_INTERVAL_MS = 3_000L
    private const val MEMINFO_DUMP_INTERVAL_MS = 12_000L
    private const val BATTERY_STATS_INTERVAL_MS = 45_000L
    private const val STALE_THRESHOLD_MS = 10_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshMutex = Mutex()
    private val operationMutex = Mutex()
    private val observedMicroamps = AtomicBoolean(false)

    private val _uiState = MutableStateFlow(TaskManagerUiState())
    val uiState: StateFlow<TaskManagerUiState> = _uiState.asStateFlow()

    @Volatile private var monitorJob: Job? = null
    @Volatile private var cachedPssByPid: Map<Int, Long> = emptyMap()
    @Volatile private var cachedPssByName: Map<String, Long> = emptyMap()
    @Volatile private var cachedBatteryStats: BatteryStatsSnapshot = BatteryStatsSnapshot()
    @Volatile private var lastProcessFetchMs: Long = 0L
    @Volatile private var lastMeminfoDumpMs: Long = 0L
    @Volatile private var lastBatteryStatsMs: Long = 0L
    @Volatile private var lastBootId: String = ""

    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    fun startMonitoring(context: Context) {
        val app = context.applicationContext ?: context
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            var tick = 0
            while (isActive) {
                val forceHeavy = tick == 0
                runSampleTick(app, forceRefreshAll = forceHeavy)
                tick++
                delay(FAST_TICK_MS)
            }
        }
    }

    fun stopMonitoring() {
        monitorJob?.cancel()
        monitorJob = null
    }

    fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        _uiState.update { it.copy(shizukuReady = status == ShizukuStatus.READY) }
        if (status != ShizukuStatus.READY) {
            scope.launch { TaskManagerClient.disconnect() }
        } else if (monitorJob?.isActive == true) {
            refreshNow(context, forceHeavy = true)
        }
    }

    fun refreshNow(context: Context, forceHeavy: Boolean = true) {
        val app = context.applicationContext ?: context
        scope.launch {
            runSampleTick(app, forceRefreshAll = forceHeavy)
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun updateSortField(field: TaskSortField) {
        _uiState.update { it.copy(sortField = field) }
    }

    fun updatePowerSortField(field: PowerSortField) {
        _uiState.update { it.copy(powerSortField = field) }
    }

    fun setMultiSelectEnabled(enabled: Boolean) {
        _uiState.update {
            it.copy(
                multiSelectEnabled = enabled,
                selectedKeys = if (enabled) it.selectedKeys else emptySet(),
            )
        }
    }

    fun toggleSelection(app: AppTaskEntry) {
        if (app.isProtected) return
        _uiState.update { state ->
            val key = app.stableKey
            val next = if (key in state.selectedKeys) state.selectedKeys - key else state.selectedKeys + key
            state.copy(selectedKeys = next)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedKeys = emptySet()) }
    }

    suspend fun loadAppIcon(context: Context, packageName: String, userId: Int): ImageBitmap? {
        val key = "$userId:$packageName"
        iconCache[key]?.let { return it }
        val app = context.applicationContext ?: context
        return withContext(Dispatchers.IO) {
            val local = if (userId == 0) {
                runCatching {
                    val d = app.packageManager.getApplicationIcon(packageName)
                    val size = 72
                    val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas = android.graphics.Canvas(bmp)
                    d.setBounds(0, 0, size, size)
                    d.draw(canvas)
                    bmp.asImageBitmap()
                }.getOrNull()
            } else {
                null
            }
            val resolved = local ?: TaskManagerClient.loadAppIconPng(app, packageName, userId, 72)?.let { bytes ->
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
            }
            if (resolved != null && iconCache.size < 256) {
                iconCache[key] = resolved
            }
            resolved
        }
    }

    suspend fun forceStopSingle(context: Context, appEntry: AppTaskEntry): ForceStopResult =
        operationMutex.withLock {
            val app = context.applicationContext ?: context
            if (appEntry.isProtected) {
                return@withLock ForceStopResult(
                    packageName = appEntry.packageName,
                    userId = appEntry.userId,
                    status = ForceStopStatus.PROTECTED_SKIPPED,
                    protectionReason = appEntry.protectionReason,
                    detail = "protected_ui",
                )
            }
            _uiState.update { it.copy(isOperating = true) }
            try {
                val res = TaskManagerClient.forceStopPackage(app, appEntry.packageName, appEntry.userId, appEntry.uid)
                runSampleTick(app, forceRefreshAll = false)
                res
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }
        }

    suspend fun forceStopBatch(context: Context, targets: List<AppTaskEntry>): BatchStopSummary =
        operationMutex.withLock {
            val app = context.applicationContext ?: context
            _uiState.update { it.copy(isOperating = true) }
            val results = ArrayList<BatchStopItemResult>(targets.size)
            try {
                for (entry in targets) {
                    if (entry.isProtected) {
                        results.add(
                            BatchStopItemResult(
                                app = entry,
                                result = ForceStopResult(
                                    packageName = entry.packageName,
                                    userId = entry.userId,
                                    status = ForceStopStatus.PROTECTED_SKIPPED,
                                    protectionReason = entry.protectionReason,
                                    detail = "protected",
                                ),
                            ),
                        )
                        continue
                    }
                    val res = TaskManagerClient.forceStopPackage(app, entry.packageName, entry.userId, entry.uid)
                    results.add(BatchStopItemResult(app = entry, result = res))
                }
                _uiState.update { it.copy(multiSelectEnabled = false, selectedKeys = emptySet()) }
                runSampleTick(app, forceRefreshAll = false)
                BatchStopSummary(results)
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }
        }

    suspend fun prepareForPackageChange(context: Context) {
        stopMonitoring()
        TaskManagerClient.disconnect()
        iconCache.clear()
    }

    suspend fun prepareForRemoval(context: Context) {
        prepareForPackageChange(context)
    }

    fun collectDiagnostics(context: Context): List<String> {
        val s = _uiState.value
        val c = s.capabilities
        val ageSec = if (s.lastUpdatedMs > 0L) ((System.currentTimeMillis() - s.lastUpdatedMs) / 1000L).coerceAtLeast(0L) else -1L
        return listOf(
            "shizuku_ready=${s.shizukuReady}",
            "shell_uid=${c.shellUid}",
            "sdk=${c.androidSdk}, oneui=${c.oneUiPlatform}, users=${c.userCount}",
            "cpu_src=${s.cpu.source.name}, proc_stat=${c.procStatReadable}, pid_stat=${c.procPidStatReadable}, dumpsys_cpu=${c.dumpsysCpuinfoReadable}",
            "ram_src=${s.ram.source.name}, proc_meminfo=${c.procMeminfoReadable}, dumpsys_mem=${c.dumpsysMeminfoReadable}",
            "ps_readable=${c.psReadable}, batterystats=${s.batteryStatsAvailable}, bs_window_ms=${s.batteryStatsWindowMs ?: -1}",
            "running_procs=${s.runningProcessCount ?: -1}, apps=${s.apps.size}, protected=${s.protectedAppCount}",
            "battery_flow=${s.battery.flowState.name}, unit_assumed_ma=${s.battery.currentUnitAssumedMa}",
            "last_update_age_s=$ageSec, stale=${s.isDataStale}",
            "bind_diag=${TaskManagerClient.lastBindDiagnostic()}",
        )
    }

    private suspend fun runSampleTick(app: Context, forceRefreshAll: Boolean) {
        if (!refreshMutex.tryLock()) return
        try {
            val nowMs = System.currentTimeMillis()
            val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
            _uiState.update { it.copy(shizukuReady = shizukuReady, isRefreshing = true) }

            // Always read live Battery Power and fallback RAM locally (works with or without Shizuku).
            val localBattery = readLocalBattery(app, nowMs)
            val localRam = readLocalRam(app, nowMs)

            if (!shizukuReady) {
                _uiState.update { state ->
                    state.copy(
                        shizukuReady = false,
                        isRefreshing = false,
                        battery = localBattery,
                        ram = localRam,
                        cpu = DeviceCpuSnapshot(timestampMs = nowMs),
                        cpuHistory = TaskPowerTelemetry.appendHistory(state.cpuHistory, TimeSeriesPoint(nowMs, null)),
                        ramHistory = TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, localRam.usagePercent)),
                        powerHistory = TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts)),
                        lastUpdatedMs = nowMs,
                        isDataStale = false,
                    )
                }
                return
            }

            // Probe capabilities once on first connection or boot change.
            var caps = _uiState.value.capabilities
            if (!caps.probed || forceRefreshAll && !caps.probed) {
                caps = TaskManagerClient.probeCapabilities(app)
            }

            val needMeminfoDump = forceRefreshAll || (nowMs - lastMeminfoDumpMs >= MEMINFO_DUMP_INTERVAL_MS)
            val needBatteryStats = forceRefreshAll || (nowMs - lastBatteryStatsMs >= BATTERY_STATS_INTERVAL_MS)
            val needProcessUpdate = forceRefreshAll || (nowMs - lastProcessFetchMs >= PROCESS_INTERVAL_MS) ||
                needMeminfoDump || needBatteryStats || _uiState.value.apps.isEmpty()

            val payload = TaskManagerClient.readTelemetry(
                context = app,
                includeMeminfoDump = needMeminfoDump,
                includeBatteryStats = needBatteryStats,
            )

            if (payload == null) {
                _uiState.update { state ->
                    val stale = state.lastUpdatedMs > 0L && (nowMs - state.lastUpdatedMs) > STALE_THRESHOLD_MS
                    state.copy(
                        isRefreshing = false,
                        capabilities = caps,
                        battery = localBattery,
                        ram = if (state.ram.source == RamSource.PROC_MEMINFO && !stale) state.ram else localRam,
                        powerHistory = TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts)),
                        isDataStale = stale,
                    )
                }
                return
            }

            val bootId = payload.optString("bootId", caps.bootId)
            if (bootId.isNotEmpty() && lastBootId.isNotEmpty() && bootId != lastBootId) {
                cachedPssByPid = emptyMap()
                cachedPssByName = emptyMap()
                cachedBatteryStats = BatteryStatsSnapshot(bootId = bootId, resetDetected = true)
                lastMeminfoDumpMs = 0L
                lastBatteryStatsMs = 0L
            }
            if (bootId.isNotEmpty()) lastBootId = bootId

            val cpuObj = payload.optJSONObject("cpu")
            val cpuPct = cpuObj?.optNullableDouble("usagePercent")
            val cpuSrc = CpuSource.entries.firstOrNull { it.name == cpuObj?.optString("source") } ?: CpuSource.NONE
            val cpuWin = cpuObj?.optNullableLong("windowMs")
            val perAppCpuSrc = CpuSource.entries.firstOrNull { it.name == cpuObj?.optString("perAppSource") } ?: CpuSource.NONE
            val coreCount = payload.optInt("coreCount", Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            val cpuSnapshot = DeviceCpuSnapshot(
                usagePercent = cpuPct,
                source = cpuSrc,
                isIntervalAverage = true,
                windowMs = cpuWin,
                coreCount = coreCount,
                timestampMs = nowMs,
            )

            val ramObj = payload.optJSONObject("ram")
            val ramSnapshot = if (ramObj != null && ramObj.optNullableLong("totalBytes") != null) {
                DeviceRamSnapshot(
                    totalBytes = ramObj.optNullableLong("totalBytes"),
                    usedBytes = ramObj.optNullableLong("usedBytes"),
                    availableBytes = ramObj.optNullableLong("availableBytes"),
                    usagePercent = ramObj.optNullableDouble("usagePercent"),
                    source = RamSource.PROC_MEMINFO,
                    timestampMs = nowMs,
                )
            } else {
                localRam
            }

            if (needMeminfoDump) {
                val pssObj = payload.optJSONObject("pss")
                if (pssObj != null && pssObj.optBoolean("ok", false)) {
                    val byPid = HashMap<Int, Long>()
                    pssObj.optJSONObject("byPid")?.let { obj ->
                        obj.keys().forEach { k ->
                            val pid = k.toIntOrNull()
                            val bytes = obj.optLong(k, -1L)
                            if (pid != null && bytes >= 0L) byPid[pid] = bytes
                        }
                    }
                    val byName = HashMap<String, Long>()
                    pssObj.optJSONObject("byName")?.let { obj ->
                        obj.keys().forEach { k ->
                            val bytes = obj.optLong(k, -1L)
                            if (bytes >= 0L) byName[k] = bytes
                        }
                    }
                    cachedPssByPid = byPid
                    cachedPssByName = byName
                    lastMeminfoDumpMs = nowMs
                }
            }

            var resetNotice = _uiState.value.batteryStatsResetNotice
            if (needBatteryStats && payload.has("batteryStatsCheckin")) {
                val rawBs = payload.optString("batteryStatsCheckin", "")
                val nominalV = localBattery.voltageMv?.let { it / 1000.0 }
                    ?.takeIf { it in 3.0..4.6 } ?: BatteryStatsSnapshot.DEFAULT_NOMINAL_VOLTAGE_V
                val parsedBs = TaskManagerParsers.parseBatteryStatsCheckin(
                    raw = rawBs,
                    bootId = bootId,
                    nominalVoltageV = nominalV,
                    previous = cachedBatteryStats.takeIf { it.available },
                    timestampMs = nowMs,
                )
                cachedBatteryStats = parsedBs
                resetNotice = parsedBs.resetDetected
                lastBatteryStatsMs = nowMs
            }

            val procCount = payload.optNullableLong("runningProcessCount")?.toInt()
            val updatedApps = if (needProcessUpdate) {
                lastProcessFetchMs = nowMs
                parseAndAggregateApps(payload, perAppCpuSrc)
            } else {
                _uiState.value.apps
            }

            _uiState.update { state ->
                state.copy(
                    shizukuReady = true,
                    isRefreshing = false,
                    capabilities = caps,
                    cpu = cpuSnapshot,
                    ram = ramSnapshot,
                    battery = localBattery,
                    batteryStatsWindowMs = cachedBatteryStats.windowMs,
                    batteryStatsAvailable = cachedBatteryStats.available,
                    batteryStatsResetNotice = resetNotice,
                    runningProcessCount = procCount ?: state.runningProcessCount,
                    apps = updatedApps,
                    cpuHistory = TaskPowerTelemetry.appendHistory(state.cpuHistory, TimeSeriesPoint(nowMs, cpuSnapshot.usagePercent)),
                    ramHistory = TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, ramSnapshot.usagePercent)),
                    powerHistory = TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts)),
                    lastUpdatedMs = nowMs,
                    lastMeminfoDumpMs = lastMeminfoDumpMs,
                    lastBatteryStatsMs = lastBatteryStatsMs,
                    isDataStale = false,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            _uiState.update { it.copy(isRefreshing = false, isDataStale = true) }
        } finally {
            refreshMutex.unlock()
        }
    }

    private fun parseAndAggregateApps(payload: JSONObject, perAppCpuSrc: CpuSource): List<AppTaskEntry> {
        val procsArr = payload.optJSONArray("processes") ?: JSONArray()
        val processes = ArrayList<RawProcessEntry>(procsArr.length())
        val cpuByPid = HashMap<Int, Double>(procsArr.length())

        for (i in 0 until procsArr.length()) {
            val o = procsArr.optJSONObject(i) ?: continue
            val pid = o.optInt("pid", -1)
            if (pid <= 0) continue
            processes.add(
                RawProcessEntry(
                    pid = pid,
                    ppid = o.optInt("ppid", 0),
                    uid = o.optInt("uid", -1),
                    userId = o.optInt("userId", 0),
                    processName = o.optString("processName", ""),
                    packageName = o.optString("packageName", ""),
                    rssKb = o.optNullableLong("rssKb"),
                    vszKb = o.optNullableLong("vszKb"),
                    state = o.optString("state", ""),
                ),
            )
            o.optNullableDouble("cpu")?.let { cpuByPid[pid] = it }
        }

        val appsArr = payload.optJSONArray("apps") ?: JSONArray()
        val installed = ArrayList<InstalledAppDescriptor>(appsArr.length())
        for (i in 0 until appsArr.length()) {
            val o = appsArr.optJSONObject(i) ?: continue
            val pkg = o.optString("packageName", "")
            if (pkg.isEmpty()) continue
            val badge = UserProfileBadge.entries.firstOrNull { it.name == o.optString("userBadge") }
                ?: UserProfileBadge.PRIMARY
            val shared = buildList {
                val arr = o.optJSONArray("sharedUidPackages") ?: JSONArray()
                for (j in 0 until arr.length()) {
                    arr.optString(j).takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            installed.add(
                InstalledAppDescriptor(
                    packageName = pkg,
                    label = o.optString("label", pkg),
                    uid = o.optInt("uid", -1),
                    userId = o.optInt("userId", 0),
                    userBadge = badge,
                    userLabel = o.optString("userLabel", "Owner"),
                    isSystemApp = o.optBoolean("isSystemApp", false),
                    isPersistent = o.optBoolean("isPersistent", false),
                    sharedUidPackages = shared,
                ),
            )
        }

        val verifiedUsers = HashSet<Int>().apply {
            val arr = payload.optJSONArray("verifiedUsers") ?: JSONArray()
            for (i in 0 until arr.length()) add(arr.optInt(i, 0))
        }
        val launchers = HashSet<String>().apply {
            val arr = payload.optJSONArray("launchers") ?: JSONArray()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { add(it) }
        }

        return TaskManagerParsers.aggregateApps(
            installedApps = installed,
            processes = processes,
            cpuByPid = cpuByPid,
            cpuSource = perAppCpuSrc,
            pssBytesByPid = cachedPssByPid,
            pssBytesByProcessName = cachedPssByName,
            batteryStats = cachedBatteryStats,
            launcherPackages = launchers,
            verifiedUsers = verifiedUsers,
            supportsUserFlag = payload.optBoolean("supportsUserFlag", false),
        )
    }

    private fun readLocalRam(context: Context, nowMs: Long): DeviceRamSnapshot = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching DeviceRamSnapshot(timestampMs = nowMs)
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val total = info.totalMem.takeIf { it > 0L } ?: return@runCatching DeviceRamSnapshot(timestampMs = nowMs)
        val avail = info.availMem.coerceIn(0L, total)
        val used = (total - avail).coerceAtLeast(0L)
        DeviceRamSnapshot(
            totalBytes = total,
            usedBytes = used,
            availableBytes = avail,
            usagePercent = ((used.toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0),
            source = RamSource.ACTIVITY_MANAGER,
            timestampMs = nowMs,
        )
    }.getOrElse { DeviceRamSnapshot(timestampMs = nowMs) }

    private fun readLocalBattery(context: Context, nowMs: Long): DeviceBatterySnapshot = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = context.getSystemService(BatteryManager::class.java)
        val present = intent?.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) ?: true
        if (!present) return@runCatching DeviceBatterySnapshot(timestampMs = nowMs)

        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val percent = if (scale > 0 && level in 0..scale) {
            ((level.toLong() * 100L + scale / 2L) / scale.toLong()).toInt()
        } else {
            runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } }.getOrNull()
        }

        val voltage = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val pluggedExtra = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, Int.MIN_VALUE)?.takeUnless { it == Int.MIN_VALUE }
        val plugged = pluggedExtra?.let { it != 0 }
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
            ?: BatteryManager.BATTERY_STATUS_UNKNOWN
        val rawCurrent = runCatching {
            bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                ?.takeIf { it > Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }
        }.getOrNull()
        if (TaskPowerTelemetry.isMicroampMagnitude(rawCurrent)) {
            observedMicroamps.set(true)
        }

        TaskPowerTelemetry.computeBatterySnapshot(
            percent = percent,
            rawVoltage = voltage,
            rawCurrent = rawCurrent,
            temperatureTenthsC = tempTenths,
            plugged = plugged,
            statusCharging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            statusDischarging = status == BatteryManager.BATTERY_STATUS_DISCHARGING,
            statusFull = status == BatteryManager.BATTERY_STATUS_FULL,
            observedMicroamps = observedMicroamps.get(),
            timestampMs = nowMs,
        )
    }.getOrElse { DeviceBatterySnapshot(timestampMs = nowMs) }

    private fun JSONObject.optNullableDouble(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val v = optDouble(key, Double.NaN)
        return v.takeIf { it.isFinite() }
    }

    private fun JSONObject.optNullableLong(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return optLong(key)
    }
}
