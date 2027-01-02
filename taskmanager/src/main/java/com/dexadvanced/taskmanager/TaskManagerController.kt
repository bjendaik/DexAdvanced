package com.dexadvanced.taskmanager

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.chargingdisplay.data.DeviceChargingSource
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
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
 * Decoupled multi-lane Task Manager controller (DEV4).
 *
 * Single shared telemetry pipeline serving both the main UI and the floating performance overlay:
 * 1) Local loop (1.0s): Bypass-aligned battery power (`DeviceChargingSource`), RAM fallback,
 *    StatFs capacity, monotonic uptime, `TrafficStats` fallback (with clean source-switch reset),
 *    and sustained resource-alert evaluation.
 * 2) Fast Shizuku loop (1.5s): CPU total/per-core/freq/temp, /proc/meminfo, and pre-aggregated
 *    per-app process groups every 3.5s (no silent take(550) truncation).
 * 3) Resource Shizuku loop (1.5s active / 4s overlay / 5s hidden): GPU, Disk I/O + temp, /proc/net/dev, ZRAM (4s).
 * 4) App network loop (6s when Tasks tab active or sorting by Network; 45s backoff if unsupported).
 * 5) Slow PSS loop (12s, 30s backoff) and BatteryStats loop (45s, 90s backoff).
 */
object TaskManagerController {
    const val MODULE_ID = "taskmanager"
    private const val ALERT_CHANNEL_ID = "taskmanager_alerts"
    private const val ALERT_NOTIFICATION_BASE_ID = 42_100
    private const val LOCAL_TICK_MS = 1_000L
    private const val FAST_CPU_TICK_MS = 1_500L
    private const val PROCESS_INTERVAL_MS = 3_500L
    private const val RESOURCE_ACTIVE_MS = 1_500L
    private const val RESOURCE_OVERLAY_MS = 2_000L
    private const val RESOURCE_HIDDEN_MS = 5_000L
    private const val ZRAM_INTERVAL_MS = 4_000L
    private const val APP_NET_INTERVAL_MS = 6_000L
    private const val APP_NET_BACKOFF_MS = 45_000L
    private const val INVENTORY_INTERVAL_MS = 60_000L
    private const val STORAGE_CAP_INTERVAL_MS = 15_000L
    private const val MEMINFO_INTERVAL_MS = 12_000L
    private const val MEMINFO_RETRY_BACKOFF_MS = 30_000L
    private const val BATTERY_STATS_INTERVAL_MS = 45_000L
    private const val BATTERY_STATS_RETRY_BACKOFF_MS = 90_000L
    private const val STALE_THRESHOLD_MS = 12_000L
    private const val INVENTORY_PAGE_SIZE = 120

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val operationMutex = Mutex()
    private val observedMicroamps = AtomicBoolean(false)
    private val alertEngine = ResourceAlertEngine()
    private val netSessionLock = Any()

    private val _uiState = MutableStateFlow(TaskManagerUiState())
    val uiState: StateFlow<TaskManagerUiState> = _uiState.asStateFlow()

    @Volatile private var prefsLoaded = false
    @Volatile private var mainUiVisible = false
    @Volatile private var overlayVisible = false
    @Volatile private var chargingSource: DeviceChargingSource? = null
    @Volatile private var localJob: Job? = null
    @Volatile private var connStateJob: Job? = null
    @Volatile private var fastCpuJob: Job? = null
    @Volatile private var resourceJob: Job? = null
    @Volatile private var appNetJob: Job? = null
    @Volatile private var pssJob: Job? = null
    @Volatile private var batteryStatsJob: Job? = null
    @Volatile private var activeTab: TaskTab = TaskTab.TASKS
    @Volatile private var lastObservedConnState: BinderConnectionState = BinderConnectionState.DISCONNECTED
    @Volatile private var lastHandshakeGenId: Long = 0L
    private val pendingVerifyForceStops = ConcurrentHashMap<String, String>()

    // In-flight guards to prevent duplicate overlapping calls per stage.
    private val fastInFlight = AtomicBoolean(false)
    private val resourceInFlight = AtomicBoolean(false)
    private val appNetInFlight = AtomicBoolean(false)
    private val pssInFlight = AtomicBoolean(false)
    private val batteryStatsInFlight = AtomicBoolean(false)

    // Cached telemetry inputs for incremental aggregation.
    @Volatile private var cachedInstalledApps: List<InstalledAppDescriptor> = emptyList()
    @Volatile private var cachedVerifiedUsers: Set<Int> = setOf(0)
    @Volatile private var cachedLaunchers: Set<String> = emptySet()
    @Volatile private var cachedSupportsUserFlag: Boolean = false
    @Volatile private var cachedProcessGroups: List<AggregatedProcessGroup> = emptyList()
    @Volatile private var cachedPerAppCpuSource: CpuSource = CpuSource.NONE
    @Volatile private var cachedPssByPid: Map<Int, Long> = emptyMap()
    @Volatile private var cachedPssByName: Map<String, Long> = emptyMap()
    @Volatile private var cachedBatteryStats: BatteryStatsSnapshot = BatteryStatsSnapshot()
    @Volatile private var cachedAppNetStats: Map<Int, AppNetworkStats> = emptyMap()
    @Volatile private var lastInventoryMs: Long = 0L
    @Volatile private var lastProcessFetchMs: Long = 0L
    @Volatile private var lastZramFetchMs: Long = 0L
    @Volatile private var lastStorageCapMs: Long = 0L
    @Volatile private var lastBatteryReadMs: Long = 0L
    @Volatile private var lastBootId: String = ""
    @Volatile private var forceNextHeavy = false

    // Monotonic network delta state guarded by netSessionLock (never mutated inside StateFlow.update).
    private var prevTrafficRx: Long? = null
    private var prevTrafficTx: Long? = null
    private var prevTrafficMonoMs: Long = 0L
    private var sessionRxBytes: Long = 0L
    private var sessionTxBytes: Long = 0L
    @Volatile private var activeNetSource: String = ""
    @Volatile private var shizukuNetActive: Boolean = false

    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    private fun ensureConnectionObserver(app: Context) {
        if (connStateJob?.isActive == true) return
        connStateJob = scope.launch {
            TaskManagerClient.connectionState.collect { next ->
                val prev = lastObservedConnState
                lastObservedConnState = next
                _uiState.update { state ->
                    val stale = state.hasValidProcessSnapshot && next != BinderConnectionState.READY && !state.isPaused
                    state.copy(
                        connectionState = next,
                        isDataStale = stale || state.isDataStale,
                    )
                }
                if (next == BinderConnectionState.READY && prev != BinderConnectionState.READY) {
                    val snap = TaskManagerClient.diagnosticsSnapshot()
                    if (snap.generationId > 0L && snap.generationId != lastHandshakeGenId) {
                        lastHandshakeGenId = snap.generationId
                        // Reset monotonic baselines on every new Binder generation so no delta spike occurs.
                        synchronized(netSessionLock) {
                            prevTrafficRx = null
                            prevTrafficTx = null
                            prevTrafficMonoMs = 0L
                        }
                        shizukuNetActive = false
                    }
                }
            }
        }
    }

    fun setActiveTab(tab: TaskTab) {
        activeTab = tab
    }

    private fun ensurePrefsLoaded(app: Context) {
        if (prefsLoaded) return
        prefsLoaded = true
        val hist = TaskManagerPrefs.loadHistoryWindow(app)
        val overlay = TaskManagerPrefs.loadOverlayPrefs(app)
        val alerts = TaskManagerPrefs.loadAlertConfig(app)
        val overlayPerm = Settings.canDrawOverlays(app)
        _uiState.update {
            it.copy(
                historyWindow = hist,
                overlayPrefs = overlay,
                alertConfig = alerts,
                overlayPermissionGranted = overlayPerm,
            )
        }
    }

    fun refreshOverlayPermission(context: Context) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(overlayPermissionGranted = Settings.canDrawOverlays(app)) }
    }

    fun startMonitoring(context: Context) {
        val app = context.applicationContext ?: context
        mainUiVisible = true
        ensurePrefsLoaded(app)
        _uiState.update { it.copy(overlayPermissionGranted = Settings.canDrawOverlays(app)) }
        if (_uiState.value.isPaused) return
        startLoopsInternal(app)
    }

    fun onMainUiVisible(visible: Boolean) {
        mainUiVisible = visible
        if (!visible && !overlayVisible) {
            stopMonitoringInternal()
        }
    }

    fun setOverlayVisible(context: Context, visible: Boolean) {
        val app = context.applicationContext ?: context
        ensurePrefsLoaded(app)
        overlayVisible = visible
        _uiState.update { it.copy(overlayVisible = visible, overlayPermissionGranted = Settings.canDrawOverlays(app)) }
        if (visible) {
            if (!_uiState.value.isPaused) startLoopsInternal(app)
        } else if (!mainUiVisible) {
            stopMonitoringInternal()
        }
    }

    private fun startLoopsInternal(app: Context) {
        ensureConnectionObserver(app)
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

    fun stopMonitoring() {
        mainUiVisible = false
        if (!overlayVisible) {
            stopMonitoringInternal()
        }
    }

    private fun stopMonitoringInternal() {
        localJob?.cancel(); localJob = null
        fastCpuJob?.cancel(); fastCpuJob = null
        resourceJob?.cancel(); resourceJob = null
        appNetJob?.cancel(); appNetJob = null
        pssJob?.cancel(); pssJob = null
        batteryStatsJob?.cancel(); batteryStatsJob = null
        chargingSource?.resetTracking()
        alertEngine.reset()
    }

    fun togglePause(context: Context) {
        setPaused(context, !_uiState.value.isPaused)
    }

    fun setPaused(context: Context, paused: Boolean) {
        val app = context.applicationContext ?: context
        if (paused == _uiState.value.isPaused) return
        if (paused) {
            stopMonitoringInternal()
            _uiState.update {
                it.copy(
                    isPaused = true,
                    loadStage = TaskLoadStage.PAUSED,
                    isRefreshing = false,
                    activeAlerts = emptyList(),
                )
            }
            return
        }
        // Resume: reset delta baselines so no CPU/disk/network spike occurs across the paused gap.
        synchronized(netSessionLock) {
            prevTrafficRx = null
            prevTrafficTx = null
            prevTrafficMonoMs = 0L
        }
        lastBatteryReadMs = 0L
        chargingSource?.resetTracking()
        alertEngine.reset()
        _uiState.update { state ->
            state.copy(
                isPaused = false,
                loadStage = if (state.hasValidProcessSnapshot) TaskLoadStage.READY else if (state.shizukuReady) TaskLoadStage.LOADING else TaskLoadStage.IDLE,
            )
        }
        if (mainUiVisible || overlayVisible) {
            scope.launch {
                TaskManagerClient.resetDeltaBaselines(app)
                if (!_uiState.value.isPaused && (mainUiVisible || overlayVisible)) {
                    startLoopsInternal(app)
                }
            }
        }
    }

    private fun startShizukuLanesIfReady(app: Context) {
        if (_uiState.value.isPaused || ShizukuAccess.status() != ShizukuStatus.READY) return
        ensureConnectionObserver(app)
        if (fastCpuJob?.isActive != true) {
            fastCpuJob = scope.launch { runFastShizukuLoop(app) }
        }
        if (resourceJob?.isActive != true) {
            resourceJob = scope.launch { runResourceLoop(app) }
        }
        if (appNetJob?.isActive != true) {
            appNetJob = scope.launch { runAppNetworkLoop(app) }
        }
        if (pssJob?.isActive != true) {
            pssJob = scope.launch { runPssLoop(app) }
        }
        if (batteryStatsJob?.isActive != true) {
            batteryStatsJob = scope.launch { runBatteryStatsLoop(app) }
        }
    }

    fun onShizukuChanged(context: Context, status: ShizukuStatus) {
        val ready = status == ShizukuStatus.READY
        _uiState.update {
            it.copy(
                shizukuReady = ready,
                connectionState = if (!ready) BinderConnectionState.DISCONNECTED else it.connectionState,
                loadStage = when {
                    it.isPaused -> TaskLoadStage.PAUSED
                    !ready -> TaskLoadStage.IDLE
                    else -> it.loadStage
                },
            )
        }
        if (!ready) {
            lastHandshakeGenId = 0L
            switchNetSourceIfNeeded("")
            shizukuNetActive = false
            fastCpuJob?.cancel(); fastCpuJob = null
            resourceJob?.cancel(); resourceJob = null
            appNetJob?.cancel(); appNetJob = null
            pssJob?.cancel(); pssJob = null
            batteryStatsJob?.cancel(); batteryStatsJob = null
            scope.launch { TaskManagerClient.disconnect() }
        } else if (!_uiState.value.isPaused && (mainUiVisible || overlayVisible)) {
            TaskManagerClient.resetBackoffForManualRetry()
            startShizukuLanesIfReady(context.applicationContext ?: context)
        }
    }

    fun refreshNow(context: Context, forceHeavy: Boolean = true) {
        val app = context.applicationContext ?: context
        if (_uiState.value.isPaused) {
            setPaused(app, false)
            return
        }
        TaskManagerClient.resetBackoffForManualRetry()
        if (forceHeavy) {
            forceNextHeavy = true
            lastProcessFetchMs = 0L
            lastZramFetchMs = 0L
            lastStorageCapMs = 0L
        }
        scope.launch { sampleLocalLoopTick(app) }
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            startShizukuLanesIfReady(app)
            if (forceHeavy && TaskManagerClient.isReady()) {
                scope.launch { refreshAppNetworkOnce(app) }
                scope.launch { refreshPssOnce(app) }
                scope.launch { refreshBatteryStatsOnce(app) }
            }
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun updateAppFilter(filter: TaskAppFilter) {
        _uiState.update { it.copy(appFilter = filter) }
    }

    fun updateSortField(field: TaskSortField) {
        _uiState.update { it.copy(sortField = field) }
    }

    fun updatePowerSortField(field: PowerSortField) {
        _uiState.update { it.copy(powerSortField = field) }
    }

    fun updateHistoryWindow(context: Context, window: ChartHistoryWindow) {
        val app = context.applicationContext ?: context
        TaskManagerPrefs.saveHistoryWindow(app, window)
        _uiState.update { it.copy(historyWindow = window) }
    }

    fun updateOverlayPrefs(context: Context, prefs: OverlayPreferences) {
        val app = context.applicationContext ?: context
        TaskManagerPrefs.saveOverlayPrefs(app, prefs)
        _uiState.update { it.copy(overlayPrefs = prefs) }
        FloatingMonitorOverlay.onPrefsChanged(app, prefs)
    }

    fun updateAlertConfig(context: Context, config: AlertThresholdConfig) {
        val app = context.applicationContext ?: context
        TaskManagerPrefs.saveAlertConfig(app, config)
        if (!config.enabled) alertEngine.reset()
        _uiState.update {
            it.copy(
                alertConfig = config,
                activeAlerts = if (config.enabled) it.activeAlerts else emptyList(),
            )
        }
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
                if (res.status == ForceStopStatus.UNVERIFIED && res.detail == "binder_lost_after_send") {
                    pendingVerifyForceStops[appEntry.stableKey] = appEntry.label
                }
                if (!_uiState.value.isPaused && TaskManagerClient.isReady()) {
                    refreshFastStage(app, includeProcesses = true)
                }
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
                    if (res.status == ForceStopStatus.UNVERIFIED && res.detail == "binder_lost_after_send") {
                        pendingVerifyForceStops[entry.stableKey] = entry.label
                    }
                    results.add(BatchStopItemResult(app = entry, result = res))
                }
                _uiState.update { it.copy(multiSelectEnabled = false, selectedKeys = emptySet()) }
                if (!_uiState.value.isPaused && TaskManagerClient.isReady()) {
                    refreshFastStage(app, includeProcesses = true)
                }
                BatchStopSummary(results)
            } finally {
                _uiState.update { it.copy(isOperating = false) }
            }
        }

    suspend fun prepareForPackageChange(context: Context) {
        FloatingMonitorOverlay.close(context)
        mainUiVisible = false
        overlayVisible = false
        connStateJob?.cancel(); connStateJob = null
        stopMonitoringInternal()
        TaskManagerClient.disconnect()
        pendingVerifyForceStops.clear()
        iconCache.clear()
    }

    suspend fun prepareForRemoval(context: Context) {
        prepareForPackageChange(context)
    }

    fun collectDiagnostics(context: Context): List<String> {
        val s = _uiState.value
        val c = s.capabilities
        val d = s.diagnostics
        val f = s.freshness
        val conn = TaskManagerClient.diagnosticsSnapshot()
        val ageSec = if (s.lastUpdatedMs > 0L) ((System.currentTimeMillis() - s.lastUpdatedMs) / 1000L).coerceAtLeast(0L) else -1L
        val backoffRemainS = if (conn.backoffUntilMs > 0L) ((conn.backoffUntilMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L) else 0L
        return listOf(
            "shizuku_ready=${s.shizukuReady}, conn_state=${conn.state.name}, stage=${s.loadStage.name}, paused=${s.isPaused}, err=${s.loadError.orEmpty()}",
            "mod_ver=${conn.moduleVersionAtBind}, proto_ver=${conn.protocolVersion}, gen=${conn.generationId}, us_pid=${conn.remotePid}, shell_uid=${if (conn.shellUid > 0) conn.shellUid else c.shellUid}",
            "handshake=${conn.handshakeStatus}, bind=${TaskManagerClient.lastBindDiagnostic()}, bind_ms=${conn.bindMs}",
            "dead_cnt_session=${conn.deadCountSession}, dead_at_ms=${conn.lastDeadAtMs}, inv_reason=${conn.invalidationReason}, last_us_err=${conn.lastUserServiceError}",
            "reconn_try=${conn.reconnectAttempts}, reconn_ok=${conn.reconnectSucceeded}, reconn_fail=${conn.reconnectFailed}, backoff_s=$backoffRemainS",
            "active_op=${conn.activeOp}, ipc_active=${conn.activeIpcCount}, ipc_waiting=${conn.waitingIpcCount}, last_payload_b=${conn.lastPayloadBytes}, last_timeout_ms=${conn.lastTimeoutMs}",
            "overlay_vis=${s.overlayVisible}, overlay_perm=${s.overlayPermissionGranted}, hist_win=${s.historyWindow.labelShort}, alerts_en=${s.alertConfig.enabled}, active_alerts=${s.activeAlerts.size}, pending_verify_stop=${pendingVerifyForceStops.size}",
            "sdk=${c.androidSdk}, oneui=${c.oneUiPlatform}, users=${c.userCount}, uptime_s=${s.uptimeMs / 1000L}",
            "caps=cpu:${c.procStatReadable}/pid:${c.procPidStatReadable}/mem:${c.procMeminfoReadable}/zram:${c.zramReadable}/gpu:${c.gpuReadable}/disk:${c.diskstatsReadable}/net:${c.netDevReadable}/appnet:${c.appNetstatsReadable}/ctemp:${c.cpuTempReadable}/stemp:${c.storageTempReadable}",
            "fresh=cpu:${f.cpuStage.name}/proc:${f.processesStage.name}/zram:${f.zramStage.name}/gpu:${f.gpuStage.name}/disk:${f.storageStage.name}/net:${f.networkStage.name}/appnet:${f.appNetworkStage.name}",
            "inv_ms=${d.inventoryMs}, inv_bytes=${d.inventoryBytes}, inv_cnt=${d.inventoryCount}, inv_err=${d.inventoryError}",
            "fast_ms=${d.fastMs}, fast_bytes=${d.fastBytes}, fast_err=${d.fastError}, cpu_src=${s.cpu.source.name}, cores=${s.cpu.coreCount}, cpu_temp=${s.cpu.temperatureC?.let { "%.1f".format(it) } ?: "-"}",
            "ps_raw=${d.psRawLines}, ps_parsed=${d.psParsedCount}, ps_trunc=${d.psTruncated}, groups=${cachedProcessGroups.size}, valid_snap=${s.hasValidProcessSnapshot}",
            "res_ms=${d.resourceMs}, res_bytes=${d.resourceBytes}, res_err=${d.resourceError}, gpu_src=${s.gpu.sourceLabel}, stor_temp=${s.storage.temperatureC?.let { "%.1f".format(it) } ?: "-"}, net_src=${s.network.sourceLabel}, net_type=${s.network.transport.name}",
            "app_net_avail=${s.appNetworkAvailable}, app_net_fmt=${d.appNetFormat}, app_net_ms=${d.appNetMs}, app_net_bytes=${d.appNetBytes}, app_net_err=${d.appNetError}",
            "ram_src=${s.ram.source.name}, pss_ms=${d.pssMs}, pss_bytes=${d.pssBytes}, pss_cnt=${d.pssCount}, pss_trunc=${d.pssTruncated}, pss_err=${d.pssError}",
            "bs_stage=${s.batteryStatsStage.name}, bs_fmt=${d.batteryStatsFormat}, bs_mode=${s.batteryStatsEstimateMode.name}, bs_ms=${d.batteryStatsMs}, bs_bytes=${d.batteryStatsBytes}, bs_trunc=${d.batteryStatsTruncated}, bs_err=${d.batteryStatsError}",
            "apps=${s.apps.size}, running_apps=${s.runningAppCount ?: -1}, protected=${s.protectedAppCount}",
            "bat_flow=${s.battery.flowState.name}, bat_method=${s.battery.currentMethod.name}, unit_assumed_ma=${s.battery.currentUnitAssumedMa}, age_s=$ageSec, stale=${s.isDataStale}",
        )
    }

    private fun switchNetSourceIfNeeded(newSource: String) {
        synchronized(netSessionLock) {
            if (activeNetSource != newSource) {
                activeNetSource = newSource
                prevTrafficRx = null
                prevTrafficTx = null
                prevTrafficMonoMs = 0L
            }
        }
    }

    private fun sampleLocalLoopTick(app: Context) {
        if (_uiState.value.isPaused) return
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

        // Compute network deltas OUTSIDE StateFlow.update so CAS retries can never double-count session bytes.
        var localNetUpdate: Triple<Double?, Double?, Pair<Long, Long>>? = null
        if (!shizukuNetActive) {
            switchNetSourceIfNeeded("TrafficStats")
            val rate = readLocalTrafficStats(monoMs)
            if (rate != null) {
                val (sRx, sTx) = synchronized(netSessionLock) {
                    sessionRxBytes += rate.totalRxDelta
                    sessionTxBytes += rate.totalTxDelta
                    sessionRxBytes to sessionTxBytes
                }
                localNetUpdate = Triple(rate.rxBytesPerSec, rate.txBytesPerSec, sRx to sTx)
            }
        }

        _uiState.update { state ->
            val useProcRam = state.ram.source == RamSource.PROC_MEMINFO &&
                state.freshness.cpuStage != TaskLoadStage.STALE &&
                (nowMs - state.ram.timestampMs) < STALE_THRESHOLD_MS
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

            val nextNet = if (localNetUpdate != null) {
                state.network.copy(
                    transport = transport,
                    isVpnActive = vpnActive,
                    downloadBytesPerSec = localNetUpdate.first,
                    uploadBytesPerSec = localNetUpdate.second,
                    sessionDownloadBytes = localNetUpdate.third.first,
                    sessionUploadBytes = localNetUpdate.third.second,
                    sourceLabel = "TrafficStats",
                    timestampMs = nowMs,
                )
            } else {
                state.network.copy(transport = transport, isVpnActive = vpnActive)
            }

            state.copy(
                shizukuReady = shizukuReady,
                uptimeMs = monoMs,
                battery = localBattery,
                ram = if (useProcRam) state.ram else localRam,
                storage = nextStorage,
                network = nextNet,
                freshness = if (localNetUpdate != null) {
                    state.freshness.copy(networkStage = TaskLoadStage.READY)
                } else state.freshness,
                powerHistory = if (readBatteryNow) {
                    TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts))
                } else state.powerHistory,
                ramHistory = if (!shizukuReady) {
                    TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, localRam.usagePercent))
                } else state.ramHistory,
                networkHistory = if (localNetUpdate != null) {
                    TaskPowerTelemetry.appendDualHistory(
                        state.networkHistory,
                        DualSeriesPoint(nowMs, localNetUpdate.first, localNetUpdate.second),
                    )
                } else state.networkHistory,
                isDataStale = stale,
            )
        }

        // Evaluate resource alerts outside StateFlow.update.
        val currentSnapshot = _uiState.value
        val eval = alertEngine.evaluate(currentSnapshot.alertConfig, currentSnapshot, nowMs)
        if (eval.activeAlerts != currentSnapshot.activeAlerts) {
            _uiState.update { it.copy(activeAlerts = eval.activeAlerts) }
        }
        if (eval.newlyTriggered.isNotEmpty()) {
            eval.newlyTriggered.forEach { postAlertNotification(app, it) }
        }
    }

    private fun postAlertNotification(app: Context, alert: ActiveAlert) {
        if (Build.VERSION.SDK_INT >= 33 &&
            app.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        ALERT_CHANNEL_ID,
                        app.getString(R.string.tm_alert_channel_name),
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                )
            }
            val (label, valueText, threshText) = when (alert.metric) {
                AlertMetric.CPU_PERCENT -> Triple("CPU", TaskFormat.percent(alert.value), TaskFormat.percent(alert.threshold))
                AlertMetric.RAM_PERCENT -> Triple("RAM", TaskFormat.percent(alert.value), TaskFormat.percent(alert.threshold))
                AlertMetric.GPU_PERCENT -> Triple("GPU", TaskFormat.percent(alert.value), TaskFormat.percent(alert.threshold))
                AlertMetric.CPU_TEMP_C -> Triple(app.getString(R.string.tm_alert_cpu_temp), TaskFormat.temperatureC(alert.value), TaskFormat.temperatureC(alert.threshold))
                AlertMetric.GPU_TEMP_C -> Triple(app.getString(R.string.tm_alert_gpu_temp), TaskFormat.temperatureC(alert.value), TaskFormat.temperatureC(alert.threshold))
                AlertMetric.BATTERY_TEMP_C -> Triple(app.getString(R.string.tm_alert_bat_temp), TaskFormat.temperatureC(alert.value), TaskFormat.temperatureC(alert.threshold))
                AlertMetric.DISCHARGE_WATTS -> Triple(app.getString(R.string.tm_alert_discharge), TaskFormat.watts(alert.value), TaskFormat.watts(alert.threshold))
            }
            val notification = android.app.Notification.Builder(app, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_taskmanager)
                .setContentTitle(app.getString(R.string.tm_alert_notif_title, label))
                .setContentText(app.getString(R.string.tm_alert_notif_body, valueText, threshText))
                .setAutoCancel(true)
                .build()
            nm.notify(ALERT_NOTIFICATION_BASE_ID + alert.metric.ordinal, notification)
        }
    }

    private suspend fun runFastShizukuLoop(app: Context) {
        var lastProbedGenId = 0L
        while (true) {
            if (_uiState.value.isPaused) return
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                _uiState.update {
                    it.copy(
                        shizukuReady = false,
                        connectionState = BinderConnectionState.DISCONNECTED,
                        loadStage = TaskLoadStage.IDLE,
                        isRefreshing = false,
                    )
                }
                return
            }

            if (!TaskManagerClient.isReady()) {
                _uiState.update { state ->
                    state.copy(
                        isRefreshing = true,
                        loadStage = if (state.hasValidProcessSnapshot) TaskLoadStage.STALE else TaskLoadStage.CONNECTING,
                    )
                }
                val (hs, reason) = TaskManagerClient.ensureReady(app, isManualRetry = false)
                val snap = TaskManagerClient.diagnosticsSnapshot()
                if (hs == null) {
                    val waitMs = if (snap.backoffUntilMs > 0L) {
                        (snap.backoffUntilMs - System.currentTimeMillis()).coerceIn(800L, 15_000L)
                    } else 2_500L
                    _uiState.update { state ->
                        state.copy(
                            isRefreshing = false,
                            connectionState = snap.state,
                            loadStage = when {
                                state.hasValidProcessSnapshot -> TaskLoadStage.STALE
                                snap.state == BinderConnectionState.ERROR -> TaskLoadStage.ERROR
                                else -> TaskLoadStage.CONNECTING
                            },
                            loadError = reason,
                            diagnostics = state.diagnostics.copy(
                                bindStatus = TaskManagerClient.lastBindDiagnostic(),
                                bindMs = snap.bindMs,
                            ),
                        )
                    }
                    if (snap.state == BinderConnectionState.ERROR) {
                        delay(5_000L)
                        return
                    }
                    delay(waitMs)
                    continue
                }
            }

            val currentGen = TaskManagerClient.diagnosticsSnapshot().generationId
            if (!_uiState.value.capabilities.probed || currentGen != lastProbedGenId) {
                val (caps, probeRes) = TaskManagerClient.probeCapabilities(app)
                if (!caps.probed) {
                    val snap = TaskManagerClient.diagnosticsSnapshot()
                    _uiState.update { state ->
                        state.copy(
                            isRefreshing = false,
                            connectionState = snap.state,
                            loadStage = if (state.hasValidProcessSnapshot) TaskLoadStage.STALE else TaskLoadStage.CONNECTING,
                            loadError = probeRes.error.ifEmpty { "probe_failed" },
                        )
                    }
                    delay(1_500L)
                    continue
                }
                lastProbedGenId = currentGen
                if (caps.bootId.isNotEmpty() && lastBootId.isNotEmpty() && caps.bootId != lastBootId) {
                    resetCachesForNewBoot()
                }
                if (caps.bootId.isNotEmpty()) lastBootId = caps.bootId
                _uiState.update { state ->
                    state.copy(
                        capabilities = caps,
                        loadStage = if (state.hasValidProcessSnapshot) TaskLoadStage.READY else TaskLoadStage.LOADING,
                        loadError = null,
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
        delay(1_000L) // Stagger after initial handshake + fast process read.
        while (true) {
            if (_uiState.value.isPaused || ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!TaskManagerClient.isReady() || !_uiState.value.capabilities.probed) {
                delay(1_000L)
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
            val interval = when {
                activeTab == TaskTab.PERFORMANCE && mainUiVisible -> RESOURCE_ACTIVE_MS
                overlayVisible -> RESOURCE_OVERLAY_MS
                else -> RESOURCE_HIDDEN_MS
            }
            delay(interval)
        }
    }

    private fun applyResourceReply(res: TaskManagerClient.IpcCallResult, nowMs: Long, requestedZram: Boolean) {
        val j = res.json
        if (!res.ok || j == null) {
            shizukuNetActive = false
            _uiState.update { state ->
                state.copy(
                    freshness = state.freshness.copy(
                        gpuStage = if (state.gpu.available) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                        storageStage = if (state.storage.ioAvailable) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                        zramStage = if (state.zram.available) TaskLoadStage.STALE else state.freshness.zramStage,
                    ),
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

        // Compute Shizuku network session deltas OUTSIDE StateFlow.update to prevent CAS retry double-counting.
        val netObj = j.optJSONObject("net")
        var shizukuNetUpdate: Triple<Double?, Double?, Pair<Long, Long>>? = null
        if (netObj != null && netObj.optBoolean("available", false)) {
            switchNetSourceIfNeeded("/proc/net/dev")
            shizukuNetActive = true
            val rxBps = netObj.optNullableDouble("rxBps")
            val txBps = netObj.optNullableDouble("txBps")
            val rxDelta = netObj.optLong("rxDelta", 0L).coerceAtLeast(0L)
            val txDelta = netObj.optLong("txDelta", 0L).coerceAtLeast(0L)
            val (sRx, sTx) = synchronized(netSessionLock) {
                sessionRxBytes += rxDelta
                sessionTxBytes += txDelta
                sessionRxBytes to sessionTxBytes
            }
            shizukuNetUpdate = Triple(rxBps, txBps, sRx to sTx)
        } else if (netObj != null) {
            shizukuNetActive = false
        }

        _uiState.update { state ->
            var nextZram = state.zram
            var nextZramHistory = state.zramHistory
            var nextZramStage = state.freshness.zramStage
            j.optJSONObject("zram")?.let { z ->
                val avail = z.optBoolean("available", false)
                nextZram = ZramSnapshot(
                    available = avail,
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
                nextZramStage = if (avail) TaskLoadStage.READY else TaskLoadStage.UNSUPPORTED
                if (avail) {
                    nextZramHistory = TaskPowerTelemetry.appendHistory(nextZramHistory, TimeSeriesPoint(nowMs, nextZram.usagePercent))
                }
            }

            var nextGpu = state.gpu
            var nextGpuHistory = state.gpuHistory
            var nextGpuStage = state.freshness.gpuStage
            j.optJSONObject("gpu")?.let { g ->
                val avail = g.optBoolean("available", false)
                nextGpu = GpuSnapshot(
                    available = avail,
                    modelName = g.optString("modelName", "").takeIf { it.isNotEmpty() && it != "null" },
                    usagePercent = g.optNullableDouble("usagePercent"),
                    currentFreqMhz = g.optNullableDouble("currentFreqMhz"),
                    maxFreqMhz = g.optNullableDouble("maxFreqMhz"),
                    temperatureC = g.optNullableDouble("temperatureC"),
                    sourceLabel = g.optString("sourceLabel", "unavailable"),
                    timestampMs = nowMs,
                )
                nextGpuStage = if (avail) TaskLoadStage.READY else TaskLoadStage.UNSUPPORTED
                if (avail) {
                    nextGpuHistory = TaskPowerTelemetry.appendHistory(nextGpuHistory, TimeSeriesPoint(nowMs, nextGpu.usagePercent))
                }
            }

            var nextStorage = state.storage
            var nextStorageHistory = state.storageIoHistory
            var nextStorageStage = state.freshness.storageStage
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
                    temperatureC = d.optNullableDouble("temperatureC"),
                    timestampMs = nowMs,
                )
                nextStorageStage = if (ioAvail) TaskLoadStage.READY else TaskLoadStage.UNSUPPORTED
                if (ioAvail) {
                    nextStorageHistory = TaskPowerTelemetry.appendDualHistory(
                        nextStorageHistory,
                        DualSeriesPoint(nowMs, rBps, wBps),
                    )
                }
            }

            var nextNet = state.network
            var nextNetHistory = state.networkHistory
            var nextNetStage = state.freshness.networkStage
            if (shizukuNetUpdate != null) {
                nextNet = nextNet.copy(
                    downloadBytesPerSec = shizukuNetUpdate.first,
                    uploadBytesPerSec = shizukuNetUpdate.second,
                    sessionDownloadBytes = shizukuNetUpdate.third.first,
                    sessionUploadBytes = shizukuNetUpdate.third.second,
                    sourceLabel = "/proc/net/dev",
                    timestampMs = nowMs,
                )
                nextNetHistory = TaskPowerTelemetry.appendDualHistory(
                    nextNetHistory,
                    DualSeriesPoint(nowMs, shizukuNetUpdate.first, shizukuNetUpdate.second),
                )
                nextNetStage = TaskLoadStage.READY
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
                freshness = state.freshness.copy(
                    zramStage = nextZramStage,
                    gpuStage = nextGpuStage,
                    storageStage = nextStorageStage,
                    networkStage = nextNetStage,
                ),
                diagnostics = state.diagnostics.copy(
                    resourceMs = res.elapsedMs,
                    resourceBytes = res.payloadBytes,
                    resourceError = "",
                ),
            )
        }
    }

    private suspend fun runAppNetworkLoop(app: Context) {
        delay(6_000L) // Stagger heavy dumpsys netstats after startup & fast CPU/process read.
        while (true) {
            if (_uiState.value.isPaused || ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!TaskManagerClient.isReady() || !_uiState.value.capabilities.probed) {
                delay(1_500L)
                continue
            }
            val shouldPoll = mainUiVisible && (activeTab == TaskTab.TASKS || _uiState.value.sortField == TaskSortField.NETWORK)
            if (shouldPoll) {
                refreshAppNetworkOnce(app)
            }
            val stage = _uiState.value.freshness.appNetworkStage
            val delayMs = if (stage == TaskLoadStage.UNSUPPORTED || stage == TaskLoadStage.ERROR) {
                APP_NET_BACKOFF_MS
            } else {
                APP_NET_INTERVAL_MS
            }
            delay(delayMs)
        }
    }

    private suspend fun refreshAppNetworkOnce(app: Context) {
        if (!appNetInFlight.compareAndSet(false, true)) return
        try {
            val res = TaskManagerClient.readAppNetworkStats(app, maxEntries = 180)
            if (res.errorKind == IpcErrorKind.IPC_BUSY || res.errorKind == IpcErrorKind.DEAD_OBJECT || res.errorKind == IpcErrorKind.CANCELLED) {
                return // Transport busy/recovering — never flip to UNSUPPORTED.
            }
            val j = res.json
            if (j == null || !j.optBoolean("available", false)) {
                val err = j?.optString("error", res.error)?.ifEmpty { res.error } ?: res.error
                val fmt = j?.optString("format", "none") ?: "ipc_error"
                val unsupported = err == "app_netstats_unavailable" || fmt == "netstats_unrecognized"
                _uiState.update { state ->
                    state.copy(
                        appNetworkAvailable = false,
                        appNetworkSource = fmt,
                        freshness = state.freshness.copy(
                            appNetworkStage = if (unsupported) TaskLoadStage.UNSUPPORTED else TaskLoadStage.ERROR,
                        ),
                        diagnostics = state.diagnostics.copy(
                            appNetMs = res.elapsedMs,
                            appNetBytes = res.payloadBytes,
                            appNetFormat = fmt,
                            appNetError = err,
                        ),
                    )
                }
                return
            }

            val fmt = j.optString("format", "dumpsys_netstats")
            val arr = j.optJSONArray("entries") ?: JSONArray()
            val map = HashMap<Int, AppNetworkStats>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val uid = o.optInt("uid", -1)
                if (uid < 0) continue
                map[uid] = AppNetworkStats(
                    uid = uid,
                    rxBytesPerSec = o.optNullableDouble("rxBps"),
                    txBytesPerSec = o.optNullableDouble("txBps"),
                    sessionRxBytes = o.optLong("sRx", 0L).coerceAtLeast(0L),
                    sessionTxBytes = o.optLong("sTx", 0L).coerceAtLeast(0L),
                    wifiRxBytes = o.optNullableLong("wRx"),
                    wifiTxBytes = o.optNullableLong("wTx"),
                    mobileRxBytes = o.optNullableLong("mRx"),
                    mobileTxBytes = o.optNullableLong("mTx"),
                    isAverageRate = true,
                    sourceLabel = fmt,
                )
            }
            cachedAppNetStats = map
            val updatedApps = reaggregateApps()
            _uiState.update { state ->
                state.copy(
                    appNetworkAvailable = true,
                    appNetworkSource = fmt,
                    apps = updatedApps,
                    freshness = state.freshness.copy(appNetworkStage = TaskLoadStage.READY),
                    diagnostics = state.diagnostics.copy(
                        appNetMs = res.elapsedMs,
                        appNetBytes = res.payloadBytes,
                        appNetFormat = fmt,
                        appNetError = "",
                    ),
                )
            }
        } finally {
            appNetInFlight.set(false)
        }
    }

    private suspend fun runPssLoop(app: Context) {
        delay(3_000L) // Stagger heavy dumpsys meminfo after startup.
        while (true) {
            if (_uiState.value.isPaused || ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!TaskManagerClient.isReady() || !_uiState.value.hasValidProcessSnapshot) {
                delay(1_500L)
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
            if (res.errorKind == IpcErrorKind.IPC_BUSY || res.errorKind == IpcErrorKind.DEAD_OBJECT || res.errorKind == IpcErrorKind.CANCELLED) {
                return
            }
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
        delay(8_000L) // Stagger heavy dumpsys batterystats last.
        while (true) {
            if (_uiState.value.isPaused || ShizukuAccess.status() != ShizukuStatus.READY) return
            if (!TaskManagerClient.isReady() || !_uiState.value.capabilities.probed) {
                delay(1_500L)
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
            if (res.errorKind == IpcErrorKind.IPC_BUSY || res.errorKind == IpcErrorKind.DEAD_OBJECT || res.errorKind == IpcErrorKind.CANCELLED) {
                return
            }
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
                    batteryStatsStage = if (truncated) TaskLoadStage.STALE else TaskLoadStage.READY,
                    batteryStatsError = if (truncated) "truncated" else null,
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
                        batteryStatsError = if (truncated) "truncated" else "",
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
                        loadStage = if (state.isPaused) TaskLoadStage.PAUSED else if (hasSnap) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                        loadError = res.error.ifEmpty { "fast_read_failed" },
                        isDataStale = hasSnap,
                        freshness = state.freshness.copy(
                            cpuStage = if (state.cpu.usagePercent != null) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                            processesStage = if (hasSnap) TaskLoadStage.STALE else TaskLoadStage.ERROR,
                        ),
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
            val cpuTempC = cpuObj?.optNullableDouble("temperatureC")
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
                temperatureC = cpuTempC,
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
            var gotFreshPsSuccess = false

            if (j.optBoolean("includeProcesses", false)) {
                psRawLines = j.optInt("psRawLines", 0)
                psParsedCount = j.optInt("psParsedCount", 0)
                psTruncated = j.optBoolean("psTruncated", false)
                psError = j.optString("psError", "")
                val validNow = j.optBoolean("psOk", false) && psParsedCount > 0 && !psTruncated
                if (validNow) {
                    val groupsArr = j.optJSONArray("groups") ?: JSONArray()
                    val newGroups = ArrayList<AggregatedProcessGroup>(groupsArr.length())
                    for (i in 0 until groupsArr.length()) {
                        val o = groupsArr.optJSONObject(i) ?: continue
                        val pkg = o.optString("pkg", "")
                        if (pkg.isEmpty()) continue
                        val namesArr = o.optJSONArray("names") ?: JSONArray()
                        val names = List(namesArr.length()) { idx -> namesArr.optString(idx) }.filter { it.isNotEmpty() }
                        val pidsArr = o.optJSONArray("pids") ?: JSONArray()
                        val pids = List(pidsArr.length()) { idx -> pidsArr.optInt(idx, -1) }.filter { it > 0 }
                        val runState = AppRunState.entries.firstOrNull { it.name == o.optString("st") } ?: AppRunState.UNKNOWN
                        newGroups.add(
                            AggregatedProcessGroup(
                                packageName = pkg,
                                uid = o.optInt("uid", -1),
                                userId = o.optInt("u", 0),
                                processCount = o.optInt("cnt", pids.size),
                                processNames = names,
                                cpuPercent = o.optNullableDouble("cpu"),
                                rssBytes = o.optNullableLong("rss"),
                                runState = runState,
                                pids = pids,
                            ),
                        )
                    }
                    cachedProcessGroups = newGroups
                    cachedPerAppCpuSource = perAppCpuSrc
                    lastProcessFetchMs = nowMs
                    psOk = true
                    gotFreshPsSuccess = true
                    procCount = j.optNullableLong("runningProcessCount")?.toInt() ?: newGroups.sumOf { it.processCount }
                    updatedApps = reaggregateApps()
                    if (pendingVerifyForceStops.isNotEmpty()) {
                        val runningKeys = updatedApps.filter { it.processCount > 0 }.mapTo(HashSet()) { it.stableKey }
                        val resolvedNotes = pendingVerifyForceStops.entries.map { (key, label) ->
                            if (key in runningKeys) "$label: still running" else "$label: stopped"
                        }
                        pendingVerifyForceStops.clear()
                        _uiState.update { it.copy(statusMessage = resolvedNotes.joinToString(" · ")) }
                    }
                } else {
                    gotFreshPsFailure = true
                }
            }

            _uiState.update { state ->
                val nextRam = ramSnapshot ?: state.ram
                val nextProcStage = when {
                    gotFreshPsSuccess -> TaskLoadStage.READY
                    gotFreshPsFailure && psOk -> TaskLoadStage.STALE
                    gotFreshPsFailure -> TaskLoadStage.ERROR
                    else -> state.freshness.processesStage
                }
                val nextCpuStage = if (cpuPct != null) TaskLoadStage.READY else state.freshness.cpuStage
                val nextOverallStage = when {
                    state.isPaused -> TaskLoadStage.PAUSED
                    nextProcStage == TaskLoadStage.STALE -> TaskLoadStage.STALE
                    nextProcStage == TaskLoadStage.ERROR && !psOk -> TaskLoadStage.ERROR
                    psOk -> TaskLoadStage.READY
                    else -> TaskLoadStage.LOADING
                }
                state.copy(
                    shizukuReady = true,
                    isRefreshing = false,
                    loadStage = nextOverallStage,
                    loadError = if (nextOverallStage == TaskLoadStage.ERROR || nextOverallStage == TaskLoadStage.STALE) {
                        psError.ifEmpty { if (psTruncated) "ps_truncated" else "ps_failed" }
                    } else null,
                    hasValidProcessSnapshot = psOk,
                    cpu = cpuSnapshot,
                    ram = nextRam,
                    runningProcessCount = procCount,
                    apps = updatedApps,
                    cpuHistory = TaskPowerTelemetry.appendHistory(state.cpuHistory, TimeSeriesPoint(nowMs, cpuSnapshot.usagePercent)),
                    ramHistory = TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, nextRam.usagePercent)),
                    lastUpdatedMs = if (gotFreshPsSuccess || (cpuPct != null && !gotFreshPsFailure && nextProcStage != TaskLoadStage.STALE)) nowMs else state.lastUpdatedMs,
                    lastProcessUpdateMs = if (gotFreshPsSuccess) nowMs else state.lastProcessUpdateMs,
                    isDataStale = nextProcStage == TaskLoadStage.STALE,
                    freshness = state.freshness.copy(
                        cpuStage = nextCpuStage,
                        cpuUpdatedMs = if (cpuPct != null) nowMs else state.freshness.cpuUpdatedMs,
                        processesStage = nextProcStage,
                        processesUpdatedMs = if (gotFreshPsSuccess) nowMs else state.freshness.processesUpdatedMs,
                    ),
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

    private fun reaggregateApps(): List<AppTaskEntry> = TaskManagerParsers.aggregateFromGroups(
        installedApps = cachedInstalledApps,
        groups = cachedProcessGroups,
        cpuSource = cachedPerAppCpuSource,
        pssBytesByPid = cachedPssByPid,
        pssBytesByProcessName = cachedPssByName,
        batteryStats = cachedBatteryStats,
        appNetworkStats = cachedAppNetStats,
        launcherPackages = cachedLaunchers,
        verifiedUsers = cachedVerifiedUsers,
        supportsUserFlag = cachedSupportsUserFlag,
    )

    private fun resetCachesForNewBoot() {
        cachedPssByPid = emptyMap()
        cachedPssByName = emptyMap()
        cachedAppNetStats = emptyMap()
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
     * and `TaskPowerTelemetry.resolvePowerReading(...)`. Do NOT modify formula.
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
        return synchronized(netSessionLock) {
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
            if (rx != null && tx != null) result else null
        }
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
