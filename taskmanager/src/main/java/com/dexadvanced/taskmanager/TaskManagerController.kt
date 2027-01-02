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
 * Staged, non-blocking Task Manager controller (DEV2).
 *
 * Key invariants:
 * - Local Battery Power + ActivityManager RAM run on their own 1.5s loop, NEVER blocked by Shizuku IPC.
 * - Shizuku stages run independently in priority order:
 *   1) Lightweight probe -> 2) Paginated app inventory -> 3) Fast CPU + `ps` (shows UI immediately) ->
 *   4) Throttled `dumpsys meminfo` PSS (>=12s) -> 5) Throttled `dumpsys batterystats` summary (>=45s).
 * - Failure timestamps advance with backoff to eliminate infinite heavy retry storms.
 * - Monitoring cancels immediately when leaving the screen, pausing, stopping, updating, or removing.
 */
object TaskManagerController {
    const val MODULE_ID = "taskmanager"
    private const val BATTERY_TICK_MS = 1_500L
    private const val FAST_CPU_TICK_MS = 1_800L
    private const val PROCESS_INTERVAL_MS = 3_500L
    private const val INVENTORY_INTERVAL_MS = 60_000L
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

    @Volatile private var batteryJob: Job? = null
    @Volatile private var shizukuJob: Job? = null
    @Volatile private var consecutiveBindFailures = 0

    // Cached telemetry inputs for incremental aggregation without re-running heavy commands.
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
    @Volatile private var lastMeminfoAttemptMs: Long = 0L
    @Volatile private var lastBatteryStatsAttemptMs: Long = 0L
    @Volatile private var lastBootId: String = ""
    @Volatile private var forceNextHeavy = false

    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    fun startMonitoring(context: Context) {
        val app = context.applicationContext ?: context
        if (batteryJob?.isActive != true) {
            batteryJob = scope.launch {
                while (isActive) {
                    sampleLocalBatteryAndRam(app)
                    delay(BATTERY_TICK_MS)
                }
            }
        }
        if (shizukuJob?.isActive != true) {
            shizukuJob = scope.launch {
                runShizukuLoop(app)
            }
        }
    }

    fun stopMonitoring() {
        batteryJob?.cancel()
        batteryJob = null
        shizukuJob?.cancel()
        shizukuJob = null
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
            shizukuJob?.cancel()
            shizukuJob = null
            scope.launch { TaskManagerClient.disconnect() }
        } else if (batteryJob?.isActive == true && shizukuJob?.isActive != true) {
            consecutiveBindFailures = 0
            shizukuJob = scope.launch { runShizukuLoop(context.applicationContext ?: context) }
        }
    }

    fun refreshNow(context: Context, forceHeavy: Boolean = true) {
        val app = context.applicationContext ?: context
        consecutiveBindFailures = 0
        if (forceHeavy) {
            forceNextHeavy = true
            lastProcessFetchMs = 0L
            lastMeminfoAttemptMs = 0L
            lastBatteryStatsAttemptMs = 0L
        }
        scope.launch { sampleLocalBatteryAndRam(app) }
        if (ShizukuAccess.status() == ShizukuStatus.READY && shizukuJob?.isActive != true) {
            shizukuJob = scope.launch { runShizukuLoop(app) }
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
                refreshProcessSnapshotOnce(app)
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
                refreshProcessSnapshotOnce(app)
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
            "inv_ms=${d.inventoryMs}, inv_bytes=${d.inventoryBytes}, inv_cnt=${d.inventoryCount}, inv_err=${d.inventoryError}",
            "fast_ms=${d.fastMs}, fast_bytes=${d.fastBytes}, fast_err=${d.fastError}, cpu_src=${s.cpu.source.name}, proc_stat=${c.procStatReadable}, pid_stat=${c.procPidStatReadable}",
            "ps_raw=${d.psRawLines}, ps_parsed=${d.psParsedCount}, ps_trunc=${d.psTruncated}, valid_snap=${s.hasValidProcessSnapshot}",
            "ram_src=${s.ram.source.name}, pss_ms=${d.pssMs}, pss_bytes=${d.pssBytes}, pss_cnt=${d.pssCount}, pss_trunc=${d.pssTruncated}, pss_err=${d.pssError}",
            "bs_stage=${s.batteryStatsStage.name}, bs_fmt=${d.batteryStatsFormat}, bs_mode=${s.batteryStatsEstimateMode.name}, bs_ms=${d.batteryStatsMs}, bs_bytes=${d.batteryStatsBytes}, bs_trunc=${d.batteryStatsTruncated}, bs_err=${d.batteryStatsError}, bs_win_ms=${s.batteryStatsWindowMs ?: -1}",
            "apps=${s.apps.size}, running_apps=${s.runningAppCount ?: -1}, protected=${s.protectedAppCount}",
            "battery_flow=${s.battery.flowState.name}, unit_assumed_ma=${s.battery.currentUnitAssumedMa}, age_s=$ageSec, stale=${s.isDataStale}",
        )
    }

    private fun sampleLocalBatteryAndRam(app: Context) {
        val nowMs = System.currentTimeMillis()
        val localBattery = readLocalBattery(app, nowMs)
        val localRam = readLocalRam(app, nowMs)
        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
        _uiState.update { state ->
            val useProcRam = state.ram.source == RamSource.PROC_MEMINFO && !state.isDataStale && (nowMs - state.ram.timestampMs) < STALE_THRESHOLD_MS
            val stale = state.lastUpdatedMs > 0L && (nowMs - state.lastUpdatedMs) > STALE_THRESHOLD_MS && state.hasValidProcessSnapshot
            state.copy(
                shizukuReady = shizukuReady,
                battery = localBattery,
                ram = if (useProcRam) state.ram else localRam,
                powerHistory = TaskPowerTelemetry.appendHistory(state.powerHistory, TimeSeriesPoint(nowMs, localBattery.signedPowerWatts)),
                ramHistory = if (!shizukuReady) {
                    TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, localRam.usagePercent))
                } else {
                    state.ramHistory
                },
                isDataStale = stale,
            )
        }
    }

    private suspend fun runShizukuLoop(app: Context) {
        while (true) {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                _uiState.update { it.copy(shizukuReady = false, loadStage = TaskLoadStage.IDLE, isRefreshing = false) }
                return
            }

            // Stage 1: Lightweight probe (connects UserService).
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
                    if (consecutiveBindFailures >= MAX_CONSECUTIVE_BIND_FAILURES) {
                        // Stop auto-retrying; wait for user Retry or Shizuku status change.
                        return
                    }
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

            // Stage 2: Paginated installed app inventory (cached 60s).
            if (forceHeavy || cachedInstalledApps.isEmpty() || nowMs - lastInventoryMs >= INVENTORY_INTERVAL_MS) {
                fetchInventoryPaged(app)
            }

            // Stage 3: Fast CPU + RAM + conditional `ps -A` (shows Tasks UI immediately!).
            val needProcesses = forceHeavy || !_uiState.value.hasValidProcessSnapshot || (nowMs - lastProcessFetchMs >= PROCESS_INTERVAL_MS)
            refreshFastStage(app, includeProcesses = needProcesses)

            // Stage 4: Throttled PSS (`dumpsys meminfo`) parsed inside UserService.
            val memBackoff = if (_uiState.value.diagnostics.pssError.isNotEmpty()) MEMINFO_RETRY_BACKOFF_MS else MEMINFO_INTERVAL_MS
            if (_uiState.value.hasValidProcessSnapshot && (forceHeavy || nowMs - lastMeminfoAttemptMs >= memBackoff)) {
                lastMeminfoAttemptMs = System.currentTimeMillis()
                refreshPssStage(app)
            }

            // Stage 5: Independent throttled BatteryStats summary (never raw text over Binder!).
            val bsBackoff = if (_uiState.value.batteryStatsStage == TaskLoadStage.ERROR ||
                _uiState.value.batteryStatsStage == TaskLoadStage.UNSUPPORTED
            ) {
                BATTERY_STATS_RETRY_BACKOFF_MS
            } else {
                BATTERY_STATS_INTERVAL_MS
            }
            if (forceHeavy || nowMs - lastBatteryStatsAttemptMs >= bsBackoff) {
                lastBatteryStatsAttemptMs = System.currentTimeMillis()
                refreshBatteryStatsStage(app)
            }

            delay(FAST_CPU_TICK_MS)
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
        val coreCount = j.optInt("coreCount", Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val cpuSnapshot = DeviceCpuSnapshot(
            usagePercent = cpuPct,
            source = cpuSrc,
            isIntervalAverage = true,
            windowMs = cpuWin,
            coreCount = coreCount,
            timestampMs = nowMs,
        )

        val ramObj = j.optJSONObject("ram")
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
            null
        }

        var psOk = _uiState.value.hasValidProcessSnapshot
        var psRawLines = _uiState.value.diagnostics.psRawLines
        var psParsedCount = _uiState.value.diagnostics.psParsedCount
        var psTruncated = _uiState.value.diagnostics.psTruncated
        var psError = ""
        var procCount = _uiState.value.runningProcessCount
        var updatedApps = _uiState.value.apps

        if (j.optBoolean("includeProcesses", false)) {
            psRawLines = j.optInt("psRawLines", 0)
            psParsedCount = j.optInt("psParsedCount", 0)
            psTruncated = j.optBoolean("psTruncated", false)
            psError = j.optString("psError", "")
            val validNow = j.optBoolean("psOk", false) && psParsedCount > 0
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
            }
        }

        _uiState.update { state ->
            val nextRam = ramSnapshot ?: state.ram
            val stage = when {
                psOk -> TaskLoadStage.READY
                psError.isNotEmpty() -> TaskLoadStage.ERROR
                else -> TaskLoadStage.LOADING
            }
            state.copy(
                shizukuReady = true,
                isRefreshing = false,
                loadStage = stage,
                loadError = if (stage == TaskLoadStage.ERROR) psError.ifEmpty { "ps_failed" } else null,
                hasValidProcessSnapshot = psOk,
                cpu = cpuSnapshot,
                ram = nextRam,
                runningProcessCount = procCount,
                apps = updatedApps,
                cpuHistory = TaskPowerTelemetry.appendHistory(state.cpuHistory, TimeSeriesPoint(nowMs, cpuSnapshot.usagePercent)),
                ramHistory = TaskPowerTelemetry.appendHistory(state.ramHistory, TimeSeriesPoint(nowMs, nextRam.usagePercent)),
                lastUpdatedMs = nowMs,
                lastProcessUpdateMs = if (includeProcesses && psOk) nowMs else state.lastProcessUpdateMs,
                isDataStale = false,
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
    }

    private suspend fun refreshProcessSnapshotOnce(app: Context) {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        refreshFastStage(app, includeProcesses = true)
    }

    private suspend fun refreshPssStage(app: Context) {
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
    }

    private suspend fun refreshBatteryStatsStage(app: Context) {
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
                    batteryStatsAvailable = state.batteryStatsAvailable,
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
        lastMeminfoAttemptMs = 0L
        lastBatteryStatsAttemptMs = 0L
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
            // Android standard uA contract; do NOT multiply low values by 1000x.
            allowMilliampFallback = false,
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
