package com.dexadvanced.taskmanager

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.chargingdisplay.data.DeviceChargingSource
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
 * Decoupled multi-lane Task Manager controller (DEV3).
 *
 * Independent loops (cancelled immediately when leaving module / pause / stop / update / removal):
 * 1) Local loop (1.0s): Battery power (exact Bypass algorithm via shared DeviceChargingSource),
 *    local RAM fallback, StatFs data partition capacity, and TrafficStats/ConnectivityManager network speed.
 * 2) Fast Shizuku loop (1.5s): CPU total/per-core/freq, /proc/meminfo, and `ps -A` every 3.5s.
 * 3) Resource Shizuku loop (1.5s on Performance tab / 5s hidden): GPU, Disk I/O, /proc/net/dev, ZRAM (4s).
 * 4) Slow PSS loop (12s, backoff 30s on error): `dumpsys meminfo` parsed inside UserService.
 * 5) Slow BatteryStats loop (45s, backoff 90s on error): `dumpsys batterystats` summary + delta power.
 */
object TaskManagerController {
    const val MODULE_ID = "taskmanager"
    private const val LOCAL_TICK_MS = 1_000L
    private const val FAST_CPU_TICK_MS = 1_500L
    private const val PROCESS_INTERVAL_MS = 3_500L
    private const val RESOURCE_ACTIVE_MS = 1_500L
    private const val RESOURCE_HIDDEN_MS = 5_000L
    private const val ZRAM_INTERVAL_MS = 4_000L
    private const val INVENTORY_INTERVAL_MS = 60_000L
    private const val STORAGE_CAP_INTERVAL_MS = 15_000L
    private const val MEMINFO_INTERVAL_MS = 12_000L
    private const val MEMINFO_RETRY_BACKOFF_MS = 30_000L
    private const val BATTERY_STATS_INTERVAL_MS = 45_000L
    private const val BATTERY_STATS_RETRY_BACKOFF_MS = 90_000L
    private const val STALE_THRESHOLD_MS = 12_000L
    private const val INVENTORY_PAGE_SIZE = 120
    private const val MAX_CONSECUTIVE_BIND_FAILURES = 2

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val operationMutex = Mutex()
    private val observedMicroamps = AtomicBoolean(false)

    private val _uiState = MutableStateFlow(TaskManagerUiState())
    val uiState: StateFlow<TaskManagerUiState> = _uiState.asStateFlow()

    @Volatile private var chargingSource: DeviceChargingSource? = null
    @Volatile private var localJob: Job? = null
    @Volatile private var fastCpuJob: Job? = null
    @Volatile private var resourceJob: Job? = null
    @Volatile private var pssJob: Job? = null
    @Volatile private var batteryStatsJob: Job? = null
    @Volatile private var activeTab: TaskTab = TaskTab.TASKS
    @Volatile private var consecutiveBindFailures = 0

    // In-flight guards to prevent duplicate overlapping calls per stage.
    private val fastInFlight = AtomicBoolean(false)
    private val resourceInFlight = AtomicBoolean(false)
    private val pssInFlight = AtomicBoolean(false)
    private val batteryStatsInFlight = AtomicBoolean(false)

    // Cached telemetry inputs for incremental aggregation.
    @Volatile private var cachedInstalledApps: List<InstalledAppDescriptor> = emptyList()
    @Volatile private var cachedVerifiedUsers: Set<Int> = setOf(0)
    @Volatile private var cachedLaunchers: Set<String> = emptySet()
    @Volatile private var cachedSupportsUserFlag: Boolean = false
    @Volatile private var cachedProcesses: List<RawProcessEntry> = emptyList()
    @Volatile private var cachedCpuByPid: Map<Int, Double> = emptyMap()
    @Volatile private var cachedPerAppCpuSource: CpuSource = CpuSource.NONE
    @Volatile private var cachedPssByPid: Map<Int, Long> = emptyMap()
    @Volatile private var cachedPssByName: Map<String, Long> = emptyMap()
    @Volatile private var cachedBatteryStats: BatteryStatsSnapshot = BatteryStatsSnapshot()
    @Volatile private var lastInventoryMs: Long = 0L
    @Volatile private var lastProcessFetchMs: Long = 0L
    @Volatile private var lastZramFetchMs: Long = 0L
    @Volatile private var lastStorageCapMs: Long = 0L
    @Volatile private var lastBatteryReadMs: Long = 0L
    @Volatile private var lastBootId: String = ""
    @Volatile private var forceNextHeavy = false

    // Monotonic local network delta state.
    @Volatile private var prevTrafficRx: Long? = null
    @Volatile private var prevTrafficTx: Long? = null
    @Volatile private var prevTrafficMonoMs: Long = 0L
    @Volatile private var sessionRxBytes: Long = 0L
    @Volatile private var sessionTxBytes: Long = 0L
    @Volatile private var shizukuNetActive: Boolean = false

    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    fun setActiveTab(tab: TaskTab) {
        activeTab = tab
    }

    fun startMonitoring(context: Context) {
        val app = context.applicationContext ?: context
        if (chargingSource == null) {
            chargingSource = DeviceChargingSource(app)
        }
        if (localJob?.isActive != true) {
            localJob = scope.launch {
                while (isActive) {
                    sampleLocalLoopTick(app)
                    delay(LOCAL_TICK_MS)
                }
            }
        }
        startShizukuLanesIfReady(app)
    }

    private fun startShizukuLanesIfReady(app: Context) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        if (fastCpuJob?.isActive != true) {
            fastCpuJob = scope.launch { runFastShizukuLoop(app) }
        }
        if (resourceJob?.isActive != true) {
            resourceJob = scope.launch { runResourceLoop(app) }
        }
        if (pssJob?.isActive != true) {
            pssJob = scope.launch { runPssLoop(app) }
        }
        if (batteryStatsJob?.isActive != true) {
            batteryStatsJob = scope.launch { runBatteryStatsLoop(app) }
        }
    }

    fun stopMonitoring() {
        localJob?.cancel(); localJob = null
        fastCpuJob?.cancel(); fastCpuJob = null
        resourceJob?.cancel(); resourceJob = null
        pssJob?.cancel(); pssJob = null
        batteryStatsJob?.cancel(); batteryStatsJob = null
        chargingSource?.resetTracking()
    }

    fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        val ready = status == ShizukuStatus.READY
        _uiState.update {
            it.copy(
                shizukuReady = ready,
                loadStage = if (!ready) TaskLoadStage.IDLE else it.loadStage,
            )
        }
        if (!ready) {
            consecutiveBindFailures = 0
            shizukuNetActive = false
            fastCpuJob?.cancel(); fastCpuJob = null
            resourceJob?.cancel(); resourceJob = null
            pssJob?.cancel(); pssJob = null
            batteryStatsJob?.cancel(); batteryStatsJob = null
            scope.launch { TaskManagerClient.disconnect() }
        } else if (localJob?.isActive == true) {
            consecutiveBindFailures = 0
            startShizukuLanesIfReady(context.applicationContext ?: context)
        }
    }

    fun refreshNow(context: Context, forceHeavy: Boolean = true) {
        val app = context.applicationContext ?: context
        consecutiveBindFailures = 0
        if (forceHeavy) {
            forceNextHeavy = true
            lastProcessFetchMs = 0L
            lastZramFetchMs = 0L
            lastStorageCapMs = 0L
        }
        scope.launch { sampleLocalLoopTick(app) }
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            startShizukuLanesIfReady(app)
            if (forceHeavy) {
                scope.launch { refreshPssOnce(app) }
                scope.launch { refreshBatteryStatsOnce(app) }
            }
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
            } else null
            val resolved = local ?: TaskManagerClient.loadAppIconPng(app, packageName, userId, 72)?.let { bytes ->
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
            }
            if (resolved != null && iconCache.size < 256) iconCache[key] = resolved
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
                refreshFastStage(app, includeProcesses = true)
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
                refreshFastStage(app, includeProcesses = true)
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
        val d = s.diagnostics
        val ageSec = if (s.lastUpdatedMs > 0L) ((System.currentTimeMillis() - s.lastUpdatedMs) / 1000L).coerceAtLeast(0L) else -1L
        return listOf(
            "shizuku_ready=${s.shizukuReady}, stage=${s.loadStage.name}, err=${s.loadError.orEmpty()}",
            "bind=${TaskManagerClient.lastBindDiagnostic()}, bind_ms=${TaskManagerClient.lastBindElapsedMs()}",
            "shell_uid=${c.shellUid}, sdk=${c.androidSdk}, oneui=${c.oneUiPlatform}, users=${c.userCount}",
            "caps=cpu:${c.procStatReadable}/pid:${c.procPidStatReadable}/mem:${c.procMeminfoReadable}/zram:${c.zramReadable}/gpu:${c.gpuReadable}/disk:${c.diskstatsReadable}/net:${c.netDevReadable}",
            "inv_ms=${d.inventoryMs}, inv_bytes=${d.inventoryBytes}, inv_cnt=${d.inventoryCount}, inv_err=${d.inventoryError}",
            "fast_ms=${d.fastMs}, fast_bytes=${d.fastBytes}, fast_err=${d.fastError}, cpu_src=${s.cpu.source.name}, cores=${s.cpu.coreCount}",
            "ps_raw=${d.psRawLines}, ps_parsed=${d.psParsedCount}, ps_trunc=${d.psTruncated}, valid_snap=${s.hasValidProcessSnapshot}",
            "res_ms=${d.resourceMs}, res_bytes=${d.resourceBytes}, res_err=${d.resourceError}, gpu_src=${s.gpu.sourceLabel}, net_src=${s.network.sourceLabel}, net_type=${s.network.transport.name}",
            "ram_src=${s.ram.source.name}, pss_ms=${d.pssMs}, pss_bytes=${d.pssBytes}, pss_cnt=${d.pssCount}, pss_trunc=${d.pssTruncated}, pss_err=${d.pssError}",
            "bs_stage=${s.batteryStatsStage.name}, bs_fmt=${d.batteryStatsFormat}, bs_mode=${s.batteryStatsEstimateMode.name}, bs_ms=${d.batteryStatsMs}, bs_bytes=${d.batteryStatsBytes}, bs_trunc=${d.batteryStatsTruncated}, bs_err=${d.batteryStatsError}",
            "apps=${s.apps.size}, running_apps=${s.runningAppCount ?: -1}, protected=${s.protectedAppCount}",
            "bat_flow=${s.battery.flowState.name}, bat_method=${s.battery.currentMethod.name}, unit_assumed_ma=${s.battery.currentUnitAssumedMa}, age_s=$ageSec, stale=${s.isDataStale}",
        )
    }

    private fun sampleLocalLoopTick(app: Context) {
        val nowMs = System.currentTimeMillis()
        val monoMs = SystemClock.elapsedRealtime()
        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY

        val readBatteryNow = (nowMs - lastBatteryReadMs >= 1_400L) || lastBatteryReadMs == 0L
        val localBattery = if (readBatteryNow) {
            lastBatteryReadMs = nowMs
            readLocalBatteryBypassAligned(app, nowMs)
        } else {
            _uiState.value.battery
        }

        val localRam = readLocalRam(app, nowMs)
        val storageCap = if (nowMs - lastStorageCapMs >= STORAGE_CAP_INTERVAL_MS || lastStorageCapMs == 0L) {
            lastStorageCapMs = nowMs
            readDataPartitionCapacity()
        } else null

        val (transport, vpnActive) = readActiveNetworkTransport(app)
        val localNetRate = if (!shizukuNetActive) {
            readLocalTrafficStats(monoMs)
        } else null

        _uiState.update { state ->
            val useProcRam = state.ram.source == RamSource.PROC_MEMINFO && !state.isDataStale && (nowMs - state.ram.timestampMs) < STALE_THRESHOLD_MS
            val stale = state.lastUpdatedMs > 0L && (nowMs - state.lastUpdatedMs) > STALE_THRESHOLD_MS && state.hasValidProcessSnapshot
            val nextStorage = if (storageCap != null) {
                state.storage.copy(
                    totalDataBytes = storageCap.first,
                    usedDataBytes = storageCap.second,
                    freeDataBytes = storageCap.third,
                    usagePercent = if (storageCap.first > 0L) {
                        ((storageCap.second.toDouble() / storageCap.first.toDouble()) * 100.0).coerceIn(0.0, 100.0)
                    } else null,
                )
            } else state.storage

            val nextNet = if (localNetRate != null) {
                sessionRxBytes += localNetRate.totalRxDelta
                sessionTxBytes += localNetRate.totalTxDelta
                state.network.copy(
                    transport = transport,
                    isVpnActive = vpnActive,
                    downloadBytesPerSec = localNetRate.rxBytesPerSec,
                    uploadBytesPerSec = localNetRate.txBytesPerSec,
                    sessionDownloadBytes = sessionRxBytes,
                    sessionUploadBytes = sessionTxBytes,
                    sourceLabel = "TrafficStats",
                    timestampMs = nowMs,
                )
            } else {
                state.network.copy(transport = transport, isVpnActive = vpnActive)
            }

            state.copy(
                shizukuReady = shizukuReady,
                battery = localBattery,
                ram = if (useProcRam) state.ram else localRam,
                storage = nextStorage,
                network = nextNet,
                powerHistory = if (readBatteryNow) {
                    TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts))
                } else state.powerHistory,
                ramHistory = if (!shizukuReady) {
                    TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, localRam.usagePercent))
                } else state.ramHistory,
                networkHistory = if (localNetRate != null) {
                    TaskPowerTelemetry.appendDualHistory(
                        state.networkHistory,
                        DualSeriesPoint(nowMs, localNetRate.rxBytesPerSec, localNetRate.txBytesPerSec),
                    )
                } else state.networkHistory,
                isDataStale = stale,
            )
        }
    }

    private suspend fun runFastShizukuLoop(app: Context) {
        while (true) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                _uiState.update { it.copy(shizukuReady = false, loadStage = TaskLoadStage.IDLE, isRefreshing = false) }
                return
            }

            if (!_uiState.value.capabilities.probed) {
                _uiState.update { it.copy(loadStage = TaskLoadStage.CONNECTING, loadError = null, isRefreshing = true) }
                val (caps, probeRes) = TaskManagerClient.probeCapabilities(app)
                if (!caps.probed) {
                    consecutiveBindFailures++
                    _uiState.update { state ->
                        state.copy(
                            isRefreshing = false,
                            loadStage = TaskLoadStage.ERROR,
                            loadError = probeRes.error.ifEmpty { "bind_failed" },
                            diagnostics = state.diagnostics.copy(
                                bindStatus = TaskManagerClient.lastBindDiagnostic(),
                                bindMs = TaskManagerClient.lastBindElapsedMs(),
                            ),
                        )
                    }
                    if (consecutiveBindFailures >= MAX_CONSECUTIVE_BIND_FAILURES) return
                    delay(1_500L)
                    continue
                }
                consecutiveBindFailures = 0
                if (caps.bootId.isNotEmpty() && lastBootId.isNotEmpty() && caps.bootId != lastBootId) {
                    resetCachesForNewBoot()
                }
                if (caps.bootId.isNotEmpty()) lastBootId = caps.bootId
                _uiState.update { state ->
                    state.copy(
                        capabilities = caps,
                        loadStage = TaskLoadStage.LOADING,
                        diagnostics = state.diagnostics.copy(
                            bindStatus = TaskManagerClient.lastBindDiagnostic(),
                            bindMs = TaskManagerClient.lastBindElapsedMs(),
                        ),
                    )
                }
            }

            val nowMs = System.currentTimeMillis()
            val forceHeavy = forceNextHeavy
            forceNextHeavy = false

            if (forceHeavy || cachedInstalledApps.isEmpty() || nowMs - lastInventoryMs >= INVENTORY_INTERVAL_MS) {
                fetchInventoryPaged(app)
            }

            val needProcesses = forceHeavy || !_uiState.value.hasValidProcessSnapshot || (nowMs - lastProcessFetchMs >= PROCESS_INTERVAL_MS)
            refreshFastStage(app, includeProcesses = needProcesses)

            delay(FAST_CPU_TICK_MS)
        }
    }

    private suspend fun runResourceLoop(app: Context) {
        while (true) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!_uiState.value.capabilities.probed) {
                delay(600L)
                continue
            }
            val nowMs = System.currentTimeMillis()
            val includeZram = (nowMs - lastZramFetchMs >= ZRAM_INTERVAL_MS) || lastZramFetchMs == 0L
            if (resourceInFlight.compareAndSet(false, true)) {
                try {
                    val res = TaskManagerClient.readResourceStats(
                        context = app,
                        includeZram = includeZram,
                        includeGpu = true,
                        includeDisk = true,
                        includeNet = true,
                    )
                    applyResourceReply(res, nowMs, includeZram)
                } finally {
                    resourceInFlight.set(false)
                }
            }
            val interval = if (activeTab == TaskTab.PERFORMANCE) RESOURCE_ACTIVE_MS else RESOURCE_HIDDEN_MS
            delay(interval)
        }
    }

    private fun applyResourceReply(res: TaskManagerClient.IpcCallResult, nowMs: Long, requestedZram: Boolean) {
        val j = res.json
        if (!res.ok || j == null) {
            _uiState.update { state ->
                state.copy(
                    diagnostics = state.diagnostics.copy(
                        resourceMs = res.elapsedMs,
                        resourceBytes = res.payloadBytes,
                        resourceError = res.error.ifEmpty { "resource_failed" },
                    ),
                )
            }
            return
        }
        if (requestedZram) lastZramFetchMs = nowMs

        _uiState.update { state ->
            var nextZram = state.zram
            var nextZramHistory = state.zramHistory
            j.optJSONObject("zram")?.let { z ->
                nextZram = ZramSnapshot(
                    available = z.optBoolean("available", false),
                    configuredBytes = z.optNullableLong("configuredBytes"),
                    origDataBytes = z.optNullableLong("origDataBytes"),
                    comprDataBytes = z.optNullableLong("comprDataBytes"),
                    memUsedTotalBytes = z.optNullableLong("memUsedTotalBytes"),
                    compressionRatio = z.optNullableDouble("compressionRatio"),
                    usagePercent = z.optNullableDouble("usagePercent"),
                    swapTotalBytes = z.optNullableLong("swapTotalBytes"),
                    swapUsedBytes = z.optNullableLong("swapUsedBytes"),
                    swapFreeBytes = z.optNullableLong("swapFreeBytes"),
                    deviceCount = z.optInt("deviceCount", 0),
                    timestampMs = nowMs,
                )
                nextZramHistory = TaskPowerTelemetry.appendHistory(nextZramHistory, TimeSeriesPoint(nowMs, nextZram.usagePercent))
            }

            var nextGpu = state.gpu
            var nextGpuHistory = state.gpuHistory
            j.optJSONObject("gpu")?.let { g ->
                nextGpu = GpuSnapshot(
                    available = g.optBoolean("available", false),
                    modelName = g.optString("modelName", "").takeIf { it.isNotEmpty() && it != "null" },
                    usagePercent = g.optNullableDouble("usagePercent"),
                    currentFreqMhz = g.optNullableDouble("currentFreqMhz"),
                    maxFreqMhz = g.optNullableDouble("maxFreqMhz"),
                    temperatureC = g.optNullableDouble("temperatureC"),
                    sourceLabel = g.optString("sourceLabel", "unavailable"),
                    timestampMs = nowMs,
                )
                if (nextGpu.available) {
                    nextGpuHistory = TaskPowerTelemetry.appendHistory(nextGpuHistory, TimeSeriesPoint(nowMs, nextGpu.usagePercent))
                }
            }

            var nextStorage = state.storage
            var nextStorageHistory = state.storageIoHistory
            j.optJSONObject("disk")?.let { d ->
                val ioAvail = d.optBoolean("ioAvailable", false)
                val rBps = d.optNullableDouble("readBps")
                val wBps = d.optNullableDouble("writeBps")
                nextStorage = nextStorage.copy(
                    ioAvailable = ioAvail,
                    diskDeviceLabel = d.optString("deviceLabel", "").takeIf { it.isNotEmpty() && it != "null" },
                    readBytesPerSec = rBps,
                    writeBytesPerSec = wBps,
                    activePercent = d.optNullableDouble("activePct"),
                    timestampMs = nowMs,
                )
                if (ioAvail) {
                    nextStorageHistory = TaskPowerTelemetry.appendDualHistory(
                        nextStorageHistory,
                        DualSeriesPoint(nowMs, rBps, wBps),
                    )
                }
            }

            var nextNet = state.network
            var nextNetHistory = state.networkHistory
            j.optJSONObject("net")?.let { n ->
                if (n.optBoolean("available", false)) {
                    shizukuNetActive = true
                    val rxBps = n.optNullableDouble("rxBps")
                    val txBps = n.optNullableDouble("txBps")
                    sessionRxBytes += n.optLong("rxDelta", 0L).coerceAtLeast(0L)
                    sessionTxBytes += n.optLong("txDelta", 0L).coerceAtLeast(0L)
                    nextNet = nextNet.copy(
                        downloadBytesPerSec = rxBps,
                        uploadBytesPerSec = txBps,
                        sessionDownloadBytes = sessionRxBytes,
                        sessionUploadBytes = sessionTxBytes,
                        sourceLabel = "/proc/net/dev",
                        timestampMs = nowMs,
                    )
                    nextNetHistory = TaskPowerTelemetry.appendDualHistory(
                        nextNetHistory,
                        DualSeriesPoint(nowMs, rxBps, txBps),
                    )
                }
            }

            state.copy(
                zram = nextZram,
                zramHistory = nextZramHistory,
                gpu = nextGpu,
                gpuHistory = nextGpuHistory,
                storage = nextStorage,
                storageIoHistory = nextStorageHistory,
                network = nextNet,
                networkHistory = nextNetHistory,
                diagnostics = state.diagnostics.copy(
                    resourceMs = res.elapsedMs,
                    resourceBytes = res.payloadBytes,
                    resourceError = "",
                ),
            )
        }
    }

    private suspend fun runPssLoop(app: Context) {
        while (true) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!_uiState.value.hasValidProcessSnapshot) {
                delay(1_000L)
                continue
            }
            refreshPssOnce(app)
            val delayMs = if (_uiState.value.diagnostics.pssError.isNotEmpty()) MEMINFO_RETRY_BACKOFF_MS else MEMINFO_INTERVAL_MS
            delay(delayMs)
        }
    }

    private suspend fun refreshPssOnce(app: Context) {
        if (!pssInFlight.compareAndSet(false, true)) return
        try {
            val res = TaskManagerClient.readMeminfoPss(app, maxEntries = 200)
            val j = res.json
            if (!res.ok || j == null) {
                _uiState.update { state ->
                    state.copy(
                        diagnostics = state.diagnostics.copy(
                            pssMs = res.elapsedMs,
                            pssBytes = res.payloadBytes,
                            pssError = res.error.ifEmpty { "pss_failed" },
                        ),
                    )
                }
                return
            }
            val byPid = HashMap<Int, Long>()
            j.optJSONObject("byPid")?.let { obj ->
                obj.keys().forEach { k ->
                    val pid = k.toIntOrNull()
                    val bytes = obj.optLong(k, -1L)
                    if (pid != null && bytes >= 0L) byPid[pid] = bytes
                }
            }
            val byName = HashMap<String, Long>()
            j.optJSONObject("byName")?.let { obj ->
                obj.keys().forEach { k ->
                    val bytes = obj.optLong(k, -1L)
                    if (bytes >= 0L) byName[k] = bytes
                }
            }
            cachedPssByPid = byPid
            cachedPssByName = byName
            val updatedApps = reaggregateApps()
            val nowMs = System.currentTimeMillis()
            _uiState.update { state ->
                state.copy(
                    apps = updatedApps,
                    lastMeminfoDumpMs = nowMs,
                    diagnostics = state.diagnostics.copy(
                        pssMs = res.elapsedMs,
                        pssBytes = res.payloadBytes,
                        pssCount = byPid.size + byName.size,
                        pssTruncated = j.optBoolean("truncated", false),
                        pssError = "",
                    ),
                )
            }
        } finally {
            pssInFlight.set(false)
        }
    }

    private suspend fun runBatteryStatsLoop(app: Context) {
        while (true) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!_uiState.value.capabilities.probed) {
                delay(1_000L)
                continue
            }
            refreshBatteryStatsOnce(app)
            val delayMs = if (_uiState.value.batteryStatsStage == TaskLoadStage.ERROR ||
                _uiState.value.batteryStatsStage == TaskLoadStage.UNSUPPORTED
            ) {
                BATTERY_STATS_RETRY_BACKOFF_MS
            } else {
                BATTERY_STATS_INTERVAL_MS
            }
            delay(delayMs)
        }
    }

    private suspend fun refreshBatteryStatsOnce(app: Context) {
        if (!batteryStatsInFlight.compareAndSet(false, true)) return
        try {
            if (_uiState.value.batteryStatsStage == TaskLoadStage.IDLE) {
                _uiState.update { it.copy(batteryStatsStage = TaskLoadStage.LOADING) }
            }
            val res = TaskManagerClient.readBatteryStatsSummary(app, maxEntries = 150)
            val j = res.json
            if (j == null || !j.optBoolean("ok", false)) {
                val fmt = j?.optString("format", "none") ?: "ipc_error"
                val err = j?.optString("error", res.error)?.ifEmpty { res.error } ?: res.error
                val unsupported = err == "unrecognized_format" || err.startsWith("checkin_exit_")
                _uiState.update { state ->
                    state.copy(
                        batteryStatsStage = if (unsupported) TaskLoadStage.UNSUPPORTED else TaskLoadStage.ERROR,
                        batteryStatsError = err,
                        diagnostics = state.diagnostics.copy(
                            batteryStatsMs = res.elapsedMs,
                            batteryStatsBytes = res.payloadBytes,
                            batteryStatsFormat = fmt,
                            batteryStatsTruncated = j?.optBoolean("truncated", false) ?: false,
                            batteryStatsError = err,
                        ),
                    )
                }
                return
            }

            val winMs = j.optNullableLong("windowMs")
            val startClockMs = j.optNullableLong("startClockTimeMs")
            val fmt = j.optString("format", "checkin")
            val resetDetected = j.optBoolean("resetDetected", false)
            val truncated = j.optBoolean("truncated", false)
            val mode = PowerEstimateMode.entries.firstOrNull { it.name == j.optString("estimateMode") }
                ?: PowerEstimateMode.NONE
            val arr = j.optJSONArray("entries") ?: JSONArray()
            val byUid = HashMap<Int, AppPowerStats>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uid = o.optInt("uid", -1)
                if (uid < 0) continue
                val entryMode = PowerEstimateMode.entries.firstOrNull { it.name == o.optString("mode") }
                    ?: PowerEstimateMode.NONE
                byUid[uid] = AppPowerStats(
                    uid = uid,
                    consumedMah = o.optNullableDouble("mah"),
                    avgPowerMw = o.optNullableDouble("mw"),
                    foregroundMs = o.optNullableLong("fgMs"),
                    backgroundMs = o.optNullableLong("bgMs"),
                    wakeLockMs = o.optNullableLong("wlMs"),
                    wakeLockCount = o.optNullableLong("wlCnt")?.toInt(),
                    mobileRxBytes = o.optNullableLong("mobRx"),
                    mobileTxBytes = o.optNullableLong("mobTx"),
                    wifiRxBytes = o.optNullableLong("wifiRx"),
                    wifiTxBytes = o.optNullableLong("wifiTx"),
                    statsWindowMs = o.optNullableLong("winMs") ?: winMs,
                    estimateMode = entryMode,
                    deltaWindowMs = o.optNullableLong("dWinMs"),
                )
            }
            val nowMs = System.currentTimeMillis()
            cachedBatteryStats = BatteryStatsSnapshot(
                available = true,
                formatLabel = fmt,
                windowMs = winMs,
                startClockTimeMs = startClockMs,
                bootId = lastBootId,
                resetDetected = resetDetected,
                truncated = truncated,
                byUid = byUid,
                timestampMs = nowMs,
            )
            val updatedApps = reaggregateApps()
            _uiState.update { state ->
                state.copy(
                    batteryStatsStage = TaskLoadStage.READY,
                    batteryStatsError = null,
                    batteryStatsAvailable = true,
                    batteryStatsWindowMs = winMs,
                    batteryStatsResetNotice = resetDetected,
                    batteryStatsEstimateMode = mode,
                    apps = updatedApps,
                    lastBatteryStatsMs = nowMs,
                    diagnostics = state.diagnostics.copy(
                        batteryStatsMs = res.elapsedMs,
                        batteryStatsBytes = res.payloadBytes,
                        batteryStatsFormat = fmt,
                        batteryStatsTruncated = truncated,
                        batteryStatsError = "",
                    ),
                )
            }
        } finally {
            batteryStatsInFlight.set(false)
        }
    }

    private suspend fun fetchInventoryPaged(app: Context) {
        val startMs = System.currentTimeMillis()
        var offset = 0
        var totalBytes = 0
        val collected = ArrayList<InstalledAppDescriptor>()
        var lastErr = ""
        var verifiedUsers = setOf(0)
        var launchers = emptySet<String>()
        var supportsUserFlag = false

        while (true) {
            val res = TaskManagerClient.readInstalledAppsPage(app, offset, INVENTORY_PAGE_SIZE)
            totalBytes += res.payloadBytes
            val j = res.json
            if (!res.ok || j == null) {
                lastErr = res.error.ifEmpty { "inventory_failed" }
                break
            }
            if (offset == 0) {
                supportsUserFlag = j.optBoolean("supportsUserFlag", false)
                verifiedUsers = buildSet {
                    val arr = j.optJSONArray("verifiedUsers") ?: JSONArray()
                    for (i in 0 until arr.length()) add(arr.optInt(i, 0))
                    if (isEmpty()) add(0)
                }
                launchers = buildSet {
                    val arr = j.optJSONArray("launchers") ?: JSONArray()
                    for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            val arr = j.optJSONArray("apps") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val pkg = o.optString("packageName", "")
                if (pkg.isEmpty()) continue
                val badge = UserProfileBadge.entries.firstOrNull { it.name == o.optString("userBadge") }
                    ?: UserProfileBadge.PRIMARY
                val shared = buildList {
                    val sArr = o.optJSONArray("sharedUidPackages") ?: JSONArray()
                    for (k in 0 until sArr.length()) sArr.optString(k).takeIf { it.isNotEmpty() }?.let { add(it) }
                }
                collected.add(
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
            if (!j.optBoolean("hasMore", false) || arr.length() == 0 || offset > 2_000) break
            offset += arr.length()
        }

        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)
        if (collected.isNotEmpty()) {
            cachedInstalledApps = collected
            cachedVerifiedUsers = verifiedUsers
            cachedLaunchers = launchers
            cachedSupportsUserFlag = supportsUserFlag
            lastInventoryMs = System.currentTimeMillis()
        }
        _uiState.update { state ->
            state.copy(
                diagnostics = state.diagnostics.copy(
                    inventoryMs = elapsed,
                    inventoryBytes = totalBytes,
                    inventoryCount = collected.size,
                    inventoryError = lastErr,
                ),
            )
        }
    }

    private suspend fun refreshFastStage(app: Context, includeProcesses: Boolean) {
        if (!fastInFlight.compareAndSet(false, true)) return
        try {
            val nowMs = System.currentTimeMillis()
            val res = TaskManagerClient.readCpuAndProcesses(app, includeProcesses = includeProcesses)
            val j = res.json
            if (!res.ok || j == null) {
                _uiState.update { state ->
                    val hasSnap = state.hasValidProcessSnapshot
                    state.copy(
                        isRefreshing = false,
                        loadStage = if (hasSnap) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                        loadError = res.error.ifEmpty { "fast_read_failed" },
                        isDataStale = hasSnap,
                        diagnostics = state.diagnostics.copy(
                            fastMs = res.elapsedMs,
                            fastBytes = res.payloadBytes,
                            fastError = res.error,
                        ),
                    )
                }
                return
            }

            val cpuObj = j.optJSONObject("cpu")
            val cpuPct = cpuObj?.optNullableDouble("usagePercent")
            val cpuSrc = CpuSource.entries.firstOrNull { it.name == cpuObj?.optString("source") } ?: CpuSource.NONE
            val cpuWin = cpuObj?.optNullableLong("windowMs")
            val perAppCpuSrc = CpuSource.entries.firstOrNull { it.name == cpuObj?.optString("perAppSource") } ?: CpuSource.NONE
            val curFreq = cpuObj?.optNullableDouble("curFreqMhz")
            val maxFreq = cpuObj?.optNullableDouble("maxFreqMhz")
            val coresArr = cpuObj?.optJSONArray("cores") ?: JSONArray()
            val coresList = ArrayList<CpuCoreUsage>(coresArr.length())
            for (i in 0 until coresArr.length()) {
                val co = coresArr.optJSONObject(i) ?: continue
                val idx = co.optInt("i", -1)
                val p = co.optDouble("p", Double.NaN)
                if (idx >= 0 && p.isFinite()) coresList.add(CpuCoreUsage(idx, p))
            }
            val coreCount = j.optInt("coreCount", Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            val cpuSnapshot = DeviceCpuSnapshot(
                usagePercent = cpuPct,
                source = cpuSrc,
                isIntervalAverage = true,
                windowMs = cpuWin,
                coreCount = coreCount,
                currentFreqMhz = curFreq,
                maxFreqMhz = maxFreq,
                perCoreUsage = coresList,
                timestampMs = nowMs,
            )

            val ramObj = j.optJSONObject("ram")
            val ramSnapshot = if (ramObj != null && ramObj.optNullableLong("totalBytes") != null) {
                DeviceRamSnapshot(
                    totalBytes = ramObj.optNullableLong("totalBytes"),
                    usedBytes = ramObj.optNullableLong("usedBytes"),
                    availableBytes = ramObj.optNullableLong("availableBytes"),
                    usagePercent = ramObj.optNullableDouble("usagePercent"),
                    buffersBytes = ramObj.optNullableLong("buffersBytes"),
                    cachedBytes = ramObj.optNullableLong("cachedBytes"),
                    source = RamSource.PROC_MEMINFO,
                    timestampMs = nowMs,
                )
            } else null

            var psOk = _uiState.value.hasValidProcessSnapshot
            var psRawLines = _uiState.value.diagnostics.psRawLines
            var psParsedCount = _uiState.value.diagnostics.psParsedCount
            var psTruncated = _uiState.value.diagnostics.psTruncated
            var psError = ""
            var procCount = _uiState.value.runningProcessCount
            var updatedApps = _uiState.value.apps
            var gotFreshPsFailure = false

            if (j.optBoolean("includeProcesses", false)) {
                psRawLines = j.optInt("psRawLines", 0)
                psParsedCount = j.optInt("psParsedCount", 0)
                psTruncated = j.optBoolean("psTruncated", false)
                psError = j.optString("psError", "")
                val validNow = j.optBoolean("psOk", false) && psParsedCount > 0 && !psTruncated
                if (validNow) {
                    val procsArr = j.optJSONArray("processes") ?: JSONArray()
                    val newProcs = ArrayList<RawProcessEntry>(procsArr.length())
                    val newCpuByPid = HashMap<Int, Double>(procsArr.length())
                    for (i in 0 until procsArr.length()) {
                        val o = procsArr.optJSONObject(i) ?: continue
                        val pid = o.optInt("pid", -1)
                        if (pid <= 0) continue
                        newProcs.add(
                            RawProcessEntry(
                                pid = pid,
                                ppid = 0,
                                uid = o.optInt("uid", -1),
                                userId = o.optInt("userId", 0),
                                processName = o.optString("processName", ""),
                                packageName = o.optString("packageName", ""),
                                rssKb = o.optNullableLong("rssKb"),
                                vszKb = null,
                                state = o.optString("state", ""),
                                startTimeTicks = o.optNullableLong("startTime"),
                            ),
                        )
                        o.optNullableDouble("cpu")?.let { newCpuByPid[pid] = it }
                    }
                    cachedProcesses = newProcs
                    cachedCpuByPid = newCpuByPid
                    cachedPerAppCpuSource = perAppCpuSrc
                    lastProcessFetchMs = nowMs
                    psOk = true
                    procCount = j.optNullableLong("runningProcessCount")?.toInt() ?: newProcs.size
                    updatedApps = reaggregateApps()
                } else {
                    gotFreshPsFailure = true
                }
            }

            _uiState.update { state ->
                val nextRam = ramSnapshot ?: state.ram
                val stage = when {
                    gotFreshPsFailure && psOk -> TaskLoadStage.STALE
                    psOk -> TaskLoadStage.READY
                    psError.isNotEmpty() || gotFreshPsFailure -> TaskLoadStage.ERROR
                    else -> TaskLoadStage.LOADING
                }
                state.copy(
                    shizukuReady = true,
                    isRefreshing = false,
                    loadStage = stage,
                    loadError = if (stage == TaskLoadStage.ERROR || stage == TaskLoadStage.STALE) {
                        psError.ifEmpty { if (psTruncated) "ps_truncated" else "ps_failed" }
                    } else null,
                    hasValidProcessSnapshot = psOk,
                    cpu = cpuSnapshot,
                    ram = nextRam,
                    runningProcessCount = procCount,
                    apps = updatedApps,
                    cpuHistory = TaskPowerTelemetry.appendHistory(state.cpuHistory, TimeSeriesPoint(nowMs, cpuSnapshot.usagePercent)),
                    ramHistory = TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, nextRam.usagePercent)),
                    lastUpdatedMs = if (!gotFreshPsFailure) nowMs else state.lastUpdatedMs,
                    lastProcessUpdateMs = if (includeProcesses && psOk && !gotFreshPsFailure) nowMs else state.lastProcessUpdateMs,
                    isDataStale = gotFreshPsFailure && psOk,
                    diagnostics = state.diagnostics.copy(
                        fastMs = res.elapsedMs,
                        fastBytes = res.payloadBytes,
                        fastError = psError,
                        psRawLines = psRawLines,
                        psParsedCount = psParsedCount,
                        psTruncated = psTruncated,
                    ),
                )
            }
        } finally {
            fastInFlight.set(false)
        }
    }

    private fun reaggregateApps(): List<AppTaskEntry> = TaskManagerParsers.aggregateApps(
        installedApps = cachedInstalledApps,
        processes = cachedProcesses,
        cpuByPid = cachedCpuByPid,
        cpuSource = cachedPerAppCpuSource,
        pssBytesByPid = cachedPssByPid,
        pssBytesByProcessName = cachedPssByName,
        batteryStats = cachedBatteryStats,
        launcherPackages = cachedLaunchers,
        verifiedUsers = cachedVerifiedUsers,
        supportsUserFlag = cachedSupportsUserFlag,
    )

    private fun resetCachesForNewBoot() {
        cachedPssByPid = emptyMap()
        cachedPssByName = emptyMap()
        cachedBatteryStats = BatteryStatsSnapshot(resetDetected = true)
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

    /**
     * Exact Bypass-aligned battery telemetry using shared `DeviceChargingSource(assumeMilliamps = true)`
     * and `TaskPowerTelemetry.resolvePowerReading(...)`.
     */
    private fun readLocalBatteryBypassAligned(context: Context, nowMs: Long): DeviceBatterySnapshot = runCatching {
        val sample = (chargingSource ?: DeviceChargingSource(context).also { chargingSource = it }).read(assumeMilliamps = true)
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val present = intent?.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true) ?: true
        if (intent == null || !present) return@runCatching DeviceBatterySnapshot(timestampMs = nowMs)

        val bm = context.getSystemService(BatteryManager::class.java)
        val electrical = sample.batteryElectrical
        val voltageMv = electrical?.voltageMv
            ?: intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, Int.MIN_VALUE).takeIf { it > 0 }
        val rawInstant = electrical?.instantUa ?: runCatching {
            bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                ?.takeIf { it > Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }
        }.getOrNull()
        val rawAverage = electrical?.averageUa ?: runCatching {
            bm?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE)
                ?.takeIf { it > Int.MIN_VALUE.toLong() && it <= Int.MAX_VALUE.toLong() }
        }.getOrNull()

        if (TaskPowerTelemetry.isMicroampMagnitude(rawInstant) || TaskPowerTelemetry.isMicroampMagnitude(rawAverage)) {
            observedMicroamps.set(true)
        }

        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
        val pluggedExtra = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }
        val plugged = pluggedExtra?.let { it != 0 }
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeUnless { it == Int.MIN_VALUE }
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val percent = sample.batteryPercent ?: if (scale > 0 && level in 0..scale) {
            ((level.toLong() * 100L + scale / 2L) / scale.toLong()).toInt()
        } else null

        TaskPowerTelemetry.resolvePowerReading(
            percent = percent,
            voltageMv = voltageMv,
            rawInstant = rawInstant,
            rawAverage = rawAverage,
            sourceCurrentUa = electrical?.currentUa,
            sourceCurrentMethod = electrical?.currentMethod,
            temperatureTenthsC = tempTenths,
            plugged = plugged,
            statusCharging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            statusDischarging = status == BatteryManager.BATTERY_STATUS_DISCHARGING,
            statusFull = status == BatteryManager.BATTERY_STATUS_FULL,
            statusNotCharging = status == BatteryManager.BATTERY_STATUS_NOT_CHARGING,
            observedMicroamps = observedMicroamps.get(),
            assumeMilliamps = true,
            timestampMs = nowMs,
        )
    }.getOrElse { DeviceBatterySnapshot(timestampMs = nowMs) }

    private fun readDataPartitionCapacity(): Triple<Long, Long, Long>? = runCatching {
        val stat = StatFs(Environment.getDataDirectory().path)
        val total = stat.totalBytes.takeIf { it > 0L } ?: return@runCatching null
        val free = stat.availableBytes.coerceIn(0L, total)
        val used = (total - free).coerceAtLeast(0L)
        Triple(total, used, free)
    }.getOrNull()

    private fun readActiveNetworkTransport(context: Context): Pair<NetworkTransportType, Boolean> = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching NetworkTransportType.NONE to false
        val active = cm.activeNetwork ?: return@runCatching NetworkTransportType.NONE to false
        val caps = cm.getNetworkCapabilities(active) ?: return@runCatching NetworkTransportType.NONE to false
        val vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkTransportType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkTransportType.CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTransportType.ETHERNET
            else -> NetworkTransportType.OTHER
        }
        transport to vpn
    }.getOrDefault(NetworkTransportType.NONE to false)

    private fun readLocalTrafficStats(monoMs: Long): SystemResourceParsers.NetRateResult? {
        val rx = TrafficStats.getTotalRxBytes().takeIf { it != TrafficStats.UNSUPPORTED.toLong() && it >= 0L }
        val tx = TrafficStats.getTotalTxBytes().takeIf { it != TrafficStats.UNSUPPORTED.toLong() && it >= 0L }
        val result = if (prevTrafficMonoMs > 0L && monoMs > prevTrafficMonoMs) {
            SystemResourceParsers.computeTrafficStatsDelta(prevTrafficRx, prevTrafficTx, rx, tx, monoMs - prevTrafficMonoMs)
        } else {
            SystemResourceParsers.NetRateResult(null, null, 0L, 0L)
        }
        if (rx != null && tx != null) {
            prevTrafficRx = rx
            prevTrafficTx = tx
            prevTrafficMonoMs = monoMs
        }
        return if (rx != null && tx != null) result else null
    }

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
