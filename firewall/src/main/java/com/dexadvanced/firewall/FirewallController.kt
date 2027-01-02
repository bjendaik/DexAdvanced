package com.dexadvanced.firewall

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.dexadvanced.firewall.FirewallRuleEngine.withEvent
import com.dexadvanced.sdk.CoreServices
import com.dexadvanced.sdk.RecoveryRegistry
import com.dexadvanced.shizuku.DiagnosticLog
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates Firewall state, unified rule sources (manual, temp block, profiles, Modes & Routines),
 * serialized Shizuku mutations with write-ahead journaling & strict pre/post verification,
 * CoreServices RecoveryRegistry integration, dynamic shortcuts, and compact 12-line diagnostics.
 */
object FirewallController {
    const val MODULE_ID = FirewallClient.MODULE_ID
    private const val EXPIRY_TICK_MS = 15_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val opMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    private val recoveryRegistered = AtomicBoolean(false)
    private val iconCache = ConcurrentHashMap<String, ImageBitmap>()

    private var tickerJob: Job? = null
    @Volatile private var lastRoutineKey: String = ""
    @Volatile private var lastRoutineAtMs: Long = 0L
    @Volatile private var pendingAuthorizedRoutine: FirewallRoutinePolicy.ValidationResult.Authorized? = null

    private val _uiState = MutableStateFlow(FirewallUiState())
    val uiState: StateFlow<FirewallUiState> = _uiState.asStateFlow()

    data class ToggleOutcome(val success: Boolean, val detail: String)
    data class DiffApplyOutcome(val success: Boolean, val added: Int, val removed: Int, val failed: Int, val detail: String)
    data class RestoreOutcome(val success: Boolean, val restoredCount: Int, val failedCount: Int, val message: String)
    private data class MutationOutcome(
        val ok: Boolean,
        val store: FirewallStoreState,
        val detail: String,
        val latestTc: TrafficControllerSnapshot,
    )

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext ?: context
        registerRecoveryProvider()
        if (initialized.compareAndSet(false, true)) {
            var loaded = FirewallStore.load(app)
            if (loaded.routineConfig.enabled && loaded.routineConfig.shortcutToken.isBlank()) {
                loaded = loaded.copy(routineConfig = loaded.routineConfig.copy(shortcutToken = newToken()))
                FirewallStore.save(app, loaded)
            }
            val shortcutAvail = FirewallShortcuts.isAvailable(app)
            val syncStatus = if (shortcutAvail) FirewallShortcuts.sync(app, loaded) else ShortcutSyncStatus()
            _uiState.update {
                it.copy(
                    store = loaded,
                    shortcutAvailable = shortcutAvail,
                    publishedShortcutCount = syncStatus.publishedCount,
                    shortcutStatus = syncStatus,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                )
            }
            scope.launch {
                refreshAll(app)
                executePendingRoutineIfAny(app)
            }
        }
        startExpiryTicker(app)
    }

    fun onHostResume(context: Context) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        startExpiryTicker(app)
        scope.launch {
            checkTempBlockExpiries(app)
            executePendingRoutineIfAny(app)
        }
    }

    fun onHostPause() {
        tickerJob?.cancel()
        tickerJob = null
    }

    private fun startExpiryTicker(app: Context) {
        if (tickerJob?.isActive == true) return
        tickerJob = scope.launch {
            while (isActive) {
                delay(EXPIRY_TICK_MS)
                val nowElapsed = SystemClock.elapsedRealtime()
                _uiState.update { it.copy(nowElapsedMs = nowElapsed) }
                if (_uiState.value.store.tempBlocks.isNotEmpty()) {
                    checkTempBlockExpiries(app)
                }
            }
        }
    }

    fun refreshAsync(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch { refreshAll(app) }
    }

    fun updateSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun updateFilter(filter: FirewallAppFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun cachedIcon(packageName: String): ImageBitmap? = iconCache[packageName]

    suspend fun loadIconIfNeeded(context: Context, packageName: String, userId: Int): ImageBitmap? {
        iconCache[packageName]?.let { return it }
        val app = context.applicationContext ?: context
        val bytes = withContext(Dispatchers.IO) {
            FirewallClient.loadAppIconPng(app, packageName, userId, 72)
        } ?: return null
        val bitmap = runCatching {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        }.getOrNull() ?: return null
        iconCache[packageName] = bitmap
        return bitmap
    }

    // -------------------------------------------------------------------------
    // Refresh & Live Probe
    // -------------------------------------------------------------------------

    suspend fun refreshAll(context: Context): FirewallProbeResult = opMutex.withLock {
        val app = context.applicationContext ?: context
        var store = FirewallStore.load(app)
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        _uiState.update { it.copy(isBusy = true, store = store, nowElapsedMs = nowElapsed) }
        try {
            val shizukuStatus = ShizukuAccess.status()
            if (shizukuStatus != ShizukuStatus.READY) {
                val mapped = mapShizukuState(shizukuStatus)
                // Evaluate expired temp rules locally even when Shizuku is disconnected so UI shows "Pending restore".
                val eval = FirewallRulePolicy.evaluateTempBlocks(store.tempBlocks, store.bootId, nowElapsed, nowWall)
                if (eval.expiredRules.isNotEmpty()) {
                    val updatedTemp = LinkedHashMap(store.tempBlocks)
                    for (rule in eval.expiredRules) {
                        updatedTemp[rule.uid] = rule.copy(pendingRestore = true)
                    }
                    store = store.copy(tempBlocks = updatedTemp)
                    FirewallStore.save(app, store)
                }
                val probe = FirewallProbeResult(
                    supportState = mapped,
                    detail = shizukuStatus.name,
                    probedAtMs = nowWall,
                )
                _uiState.update {
                    it.copy(
                        probe = probe,
                        store = store,
                        apps = it.apps.map { entry -> recomputeAppState(entry, probe, store, app.packageName, nowElapsed, nowWall) },
                        isBusy = false,
                        busyPackage = null,
                        lastRefreshMs = nowWall,
                        nowElapsedMs = nowElapsed,
                    )
                }
                return@withLock probe
            }

            val probe = runProbeLocked(app, store)
            val bootReset = FirewallRuleEngine.isPostRebootReset(
                store = store,
                currentBootId = probe.bootId,
                chain3Enabled = probe.chain3Enabled,
                bpfBlockedUids = probe.trafficController.blockedUids,
            )

            // Handle temp blocks whose bootId changed (Android already cleared chain3 on reboot).
            val eval = FirewallRulePolicy.evaluateTempBlocks(store.tempBlocks, probe.bootId, nowElapsed, nowWall)
            if (eval.rebootClearedRules.isNotEmpty()) {
                val nextTemp = LinkedHashMap(store.tempBlocks)
                for (r in eval.rebootClearedRules) {
                    nextTemp.remove(r.uid)
                    store = store.withEvent(
                        FirewallAuditEvent(nowWall, "TEMP_REBOOT_CLEARED", r.packageName, r.uid, "CLEARED_ON_REBOOT", "${r.durationMinutes}m"),
                    )
                }
                store = store.copy(tempBlocks = nextTemp)
                FirewallStore.save(app, store)
            }

            val appsJson = FirewallClient.listInstalledApps(app)
            val apps = if (appsJson != null) {
                parseApps(appsJson, probe, store, app.packageName, nowElapsed, nowWall)
            } else {
                _uiState.value.apps.map { old ->
                    recomputeAppState(old, probe, store, app.packageName, nowElapsed, nowWall)
                }
            }

            // Re-sync expired temp rules now that Shizuku is READY.
            var latestProbe = probe
            if (eval.expiredRules.isNotEmpty() && probe.supportState == FirewallSupportState.READY) {
                store = processExpiredTempRulesLocked(app, store, probe, apps, eval.expiredRules, nowElapsed, nowWall)
                latestProbe = runProbeLocked(app, store)
            }

            // Retry pending routine transition once Shizuku and Firewall are READY.
            if (store.routinePendingReconcile && latestProbe.supportState == FirewallSupportState.READY) {
                val out = reconcileActiveStateLocked(app, store, "ROUTINE_RETRY")
                if (out.success) {
                    store = FirewallStore.load(app).copy(routinePendingReconcile = false)
                    FirewallStore.save(app, store)
                }
                latestProbe = runProbeLocked(app, store)
            }

            // Refresh System Private DNS state & handle pending restore or external edits.
            val dnsSnapshot = refreshPrivateDnsLocked(app, store)
            store = FirewallStore.load(app)

            // Sync persistent Shizuku Auto-DNS daemon with the latest background DNS and rules.
            val autoMonitor = syncAutoDnsDaemonLocked(app, store, dnsSnapshot, forceClearExternal = false)

            val refreshedApps = apps.map { recomputeAppState(it, latestProbe, store, app.packageName, nowElapsed, nowWall) }
                .sortedWith(appComparator())
            val shortcutAvail = FirewallShortcuts.isAvailable(app)
            val syncStatus = if (shortcutAvail) FirewallShortcuts.sync(app, store) else ShortcutSyncStatus()

            _uiState.update {
                it.copy(
                    probe = latestProbe,
                    apps = refreshedApps,
                    store = store,
                    dnsState = dnsSnapshot,
                    autoDnsMonitor = autoMonitor,
                    bootResetDetected = bootReset,
                    shortcutAvailable = shortcutAvail,
                    publishedShortcutCount = syncStatus.publishedCount,
                    shortcutStatus = syncStatus,
                    isBusy = false,
                    busyPackage = null,
                    lastRefreshMs = nowWall,
                    nowElapsedMs = nowElapsed,
                )
            }
            probe
        } catch (t: Throwable) {
            DiagnosticLog.report(app, MODULE_ID, "refresh", t)
            val fallback = FirewallProbeResult(
                supportState = FirewallSupportState.SERVICE_BIND_FAILED,
                detail = t.javaClass.simpleName,
                probedAtMs = nowWall,
            )
            _uiState.update { it.copy(probe = fallback, isBusy = false, busyPackage = null, nowElapsedMs = nowElapsed) }
            fallback
        }
    }

    // -------------------------------------------------------------------------
    // Per-App Manual & Temporary Blocking
    // -------------------------------------------------------------------------

    suspend fun toggleApp(
        context: Context,
        packageName: String,
        wantBlocked: Boolean,
    ): ToggleOutcome {
        return if (wantBlocked) {
            applyBlockWithDuration(context, packageName, durationMinutes = null)
        } else {
            unblockAppAllSources(context, packageName)
        }
    }

    /**
     * Blocks [packageName] manually (`durationMinutes == null`) or temporarily (`durationMinutes > 0`).
     * Updates or extends an active temporary block without losing other rule sources.
     */
    suspend fun applyBlockWithDuration(
        context: Context,
        packageName: String,
        durationMinutes: Int?,
    ): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        val targetApp = _uiState.value.apps.firstOrNull { it.packageName == packageName }
            ?: return@withLock ToggleOutcome(false, "app_not_found")
        if (durationMinutes != null && !FirewallRulePolicy.isValidCustomDuration(durationMinutes)) {
            return@withLock ToggleOutcome(false, "invalid_duration")
        }

        _uiState.update { it.copy(isBusy = true, busyPackage = packageName) }
        try {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                return@withLock finishWithMessage(false, "shizuku_${ShizukuAccess.status().name.lowercase()}")
            }
            var store = FirewallStore.load(app)
            val preProbe = runProbeLocked(app, store)
            val nowElapsed = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            val preApp = recomputeAppState(targetApp, preProbe, store, app.packageName, nowElapsed, nowWall)
            val decision = FirewallRuleEngine.planBlockApp(preApp, preProbe, store, wantBlocked = true)
            if (!decision.allowed) {
                store = store.withEvent(
                    FirewallAuditEvent(nowWall, "BLOCK_REFUSED", packageName, targetApp.uid, "DENIED", decision.reason),
                )
                FirewallStore.save(app, store)
                _uiState.update { it.copy(probe = preProbe, store = store, nowElapsedMs = nowElapsed) }
                return@withLock finishWithMessage(false, decision.reason)
            }

            // If paused by routine, applying an explicit user block resumes the firewall cleanly first.
            if (store.pausedByRoutine) {
                store = store.copy(pausedByRoutine = false)
            }

            val wasAlreadyBlockedInBpf = preApp.uid in preProbe.trafficController.blockedUids && preProbe.chain3Enabled == true
            val applyResult = if (!wasAlreadyBlockedInBpf) {
                applySingleUidBlockLocked(app, preApp, preProbe, store, decision.needsEnableChain3)
            } else {
                MutationOutcome(true, store, "already_blocked", preProbe.trafficController)
            }

            store = applyResult.store
            val ok = applyResult.ok
            val detail = applyResult.detail
            if (!ok) {
                val postProbe = runProbeLocked(app, store)
                updateUiAfterMutation(app, postProbe, store, nowElapsed, nowWall, packageName, detail)
                return@withLock finishWithMessage(false, detail)
            }

            store = if (durationMinutes != null) {
                val tempRule = FirewallRulePolicy.createTempBlockRule(
                    app = preApp,
                    durationMinutes = durationMinutes,
                    bootId = preProbe.bootId,
                    nowElapsedMs = nowElapsed,
                    nowWallMs = nowWall,
                )
                store.copy(
                    tempBlocks = store.tempBlocks + (preApp.uid to tempRule),
                ).withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_BLOCK", packageName, preApp.uid, "VERIFIED", "${durationMinutes}m"),
                )
            } else {
                // Switching to manual block clears any temporary timer for the same UID.
                store.copy(
                    manualBlockedUids = store.manualBlockedUids + preApp.uid,
                    tempBlocks = store.tempBlocks - preApp.uid,
                )
            }

            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            updateUiAfterMutation(app, postProbe, store, nowElapsed, nowWall, packageName, "")
            finishWithMessage(true, detail)
        } catch (t: Throwable) {
            DiagnosticLog.report(app, MODULE_ID, "block:$packageName", t)
            finishWithMessage(false, t.javaClass.simpleName)
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    /**
     * Explicit user unblock: clears manual + temp block sources.
     * If the app is STILL in the active profile, keeps the profile block active and informs clearly!
     */
    private suspend fun unblockAppAllSources(context: Context, packageName: String): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        val targetApp = _uiState.value.apps.firstOrNull { it.packageName == packageName }
            ?: return@withLock ToggleOutcome(false, "app_not_found")
        _uiState.update { it.copy(isBusy = true, busyPackage = packageName) }
        try {
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                return@withLock finishWithMessage(false, "shizuku_${ShizukuAccess.status().name.lowercase()}")
            }
            var store = FirewallStore.load(app)
            val preProbe = runProbeLocked(app, store)
            val nowElapsed = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            val preApp = recomputeAppState(targetApp, preProbe, store, app.packageName, nowElapsed, nowWall)
            val decision = FirewallRuleEngine.planBlockApp(preApp, preProbe, store, wantBlocked = false)
            if (!decision.allowed) {
                store = store.withEvent(
                    FirewallAuditEvent(nowWall, "ALLOW_REFUSED", packageName, targetApp.uid, "DENIED", decision.reason),
                )
                FirewallStore.save(app, store)
                _uiState.update { it.copy(probe = preProbe, store = store, nowElapsedMs = nowElapsed) }
                return@withLock finishWithMessage(false, decision.reason)
            }

            // Clear manual and temp sources first in memory.
            val activeProfile = store.activeProfile
            val keptProfileName = activeProfile?.takeIf { packageName in it.blockedPackages && !store.pausedByRoutine }?.name
            store = store.copy(
                manualBlockedUids = store.manualBlockedUids - preApp.uid,
                tempBlocks = store.tempBlocks - preApp.uid,
            )

            if (keptProfileName != null) {
                store = store.withEvent(
                    FirewallAuditEvent(nowWall, "ALLOW_KEPT_BY_PROFILE", packageName, preApp.uid, "RETAINED", keptProfileName),
                )
                FirewallStore.save(app, store)
                val postProbe = runProbeLocked(app, store)
                updateUiAfterMutation(app, postProbe, store, nowElapsed, nowWall, packageName, "")
                return@withLock finishWithMessage(false, "kept_by_profile:$keptProfileName")
            }

            val unblockResult = applySingleUidUnblockLocked(app, preApp, preProbe, store)
            store = unblockResult.store
            val ok = unblockResult.ok
            val detail = unblockResult.detail
            if (ok && store.ownedRules.isEmpty()) {
                val midProbe = runProbeLocked(app, store)
                store = maybeDisableChain3IfEmptyLocked(app, store, midProbe.trafficController.blockedUids, nowWall)
            }
            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            updateUiAfterMutation(app, postProbe, store, nowElapsed, nowWall, packageName, if (ok) "" else detail)
            finishWithMessage(ok, detail)
        } catch (t: Throwable) {
            DiagnosticLog.report(app, MODULE_ID, "unblock:$packageName", t)
            finishWithMessage(false, t.javaClass.simpleName)
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    /** Checks temporary block expirations and restores network ONLY if no other rule source blocks the UID. */
    suspend fun checkTempBlockExpiries(context: Context) = opMutex.withLock {
        val app = context.applicationContext ?: context
        var store = FirewallStore.load(app)
        if (store.tempBlocks.isEmpty() || store.corrupted) return@withLock

        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        val currentBoot = _uiState.value.probe.bootId.ifBlank { store.bootId }
        val eval = FirewallRulePolicy.evaluateTempBlocks(store.tempBlocks, currentBoot, nowElapsed, nowWall)
        if (eval.rebootClearedRules.isNotEmpty()) {
            val nextTemp = LinkedHashMap(store.tempBlocks)
            for (r in eval.rebootClearedRules) {
                nextTemp.remove(r.uid)
                store = store.withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_REBOOT_CLEARED", r.packageName, r.uid, "CLEARED_ON_REBOOT", "${r.durationMinutes}m"),
                )
            }
            store = store.copy(tempBlocks = nextTemp)
            FirewallStore.save(app, store)
        }
        if (eval.expiredRules.isEmpty()) {
            _uiState.update {
                it.copy(
                    store = store,
                    nowElapsedMs = nowElapsed,
                    apps = if (eval.rebootClearedRules.isNotEmpty()) {
                        it.apps.map { entry -> recomputeAppState(entry, it.probe, store, app.packageName, nowElapsed, nowWall) }
                    } else {
                        it.apps
                    },
                )
            }
            return@withLock
        }

        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val nextTemp = LinkedHashMap(store.tempBlocks)
            var changed = false
            for (rule in eval.expiredRules) {
                if (!rule.pendingRestore) {
                    nextTemp[rule.uid] = rule.copy(pendingRestore = true)
                    changed = true
                }
            }
            if (changed) {
                store = store.copy(tempBlocks = nextTemp).withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_EXPIRE_PENDING", "", -1, "SHIZUKU_MISSING", "count=${eval.expiredRules.size}"),
                )
                FirewallStore.save(app, store)
            }
            _uiState.update {
                it.copy(
                    store = store,
                    nowElapsedMs = nowElapsed,
                    apps = it.apps.map { entry -> recomputeAppState(entry, it.probe, store, app.packageName, nowElapsed, nowWall) },
                )
            }
            return@withLock
        }

        val probe = runProbeLocked(app, store)
        if (probe.supportState != FirewallSupportState.READY) {
            val nextTemp = LinkedHashMap(store.tempBlocks)
            for (rule in eval.expiredRules) {
                nextTemp[rule.uid] = rule.copy(pendingRestore = true)
            }
            store = store.copy(tempBlocks = nextTemp)
            FirewallStore.save(app, store)
            _uiState.update { it.copy(probe = probe, store = store, nowElapsedMs = nowElapsed) }
            return@withLock
        }

        store = processExpiredTempRulesLocked(app, store, probe, _uiState.value.apps, eval.expiredRules, nowElapsed, nowWall)
        val postProbe = runProbeLocked(app, store)
        _uiState.update {
            it.copy(
                probe = postProbe,
                store = store,
                nowElapsedMs = nowElapsed,
                apps = it.apps.map { entry -> recomputeAppState(entry, postProbe, store, app.packageName, nowElapsed, nowWall) }
                    .sortedWith(appComparator()),
            )
        }
    }

    private suspend fun processExpiredTempRulesLocked(
        app: Context,
        initialStore: FirewallStoreState,
        probe: FirewallProbeResult,
        apps: List<FirewallAppEntry>,
        expiredRules: List<TempBlockRule>,
        nowElapsed: Long,
        nowWall: Long,
    ): FirewallStoreState {
        var store = initialStore
        val appsByUid = apps.associateBy { it.uid }
        var didUnblock = false
        var liveTc = probe.trafficController

        for (rule in expiredRules) {
            val canUnblock = FirewallRulePolicy.canUnblockAfterRemovingSource(
                uid = rule.uid,
                packageName = rule.packageName,
                store = store,
                removingSource = RuleSource.TEMPORARY,
            )
            if (!canUnblock || store.pausedByRoutine) {
                store = store.copy(tempBlocks = store.tempBlocks - rule.uid).withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_EXPIRED", rule.packageName, rule.uid, "RETAINED", "other_source_active"),
                )
                continue
            }

            val entry = appsByUid[rule.uid] ?: FirewallAppEntry(
                packageName = rule.packageName,
                label = rule.label,
                uid = rule.uid,
                userId = rule.userId,
                appId = FirewallSafetyPolicy.appIdOf(rule.uid),
            )
            val res = applySingleUidUnblockLocked(app, entry, probe, store, liveTc)
            store = res.store
            liveTc = res.latestTc
            if (res.ok) {
                didUnblock = true
                store = store.copy(tempBlocks = store.tempBlocks - rule.uid).withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_EXPIRED", rule.packageName, rule.uid, "VERIFIED", "auto_unblocked"),
                )
            } else {
                store = store.copy(tempBlocks = store.tempBlocks + (rule.uid to rule.copy(pendingRestore = true))).withEvent(
                    FirewallAuditEvent(nowWall, "TEMP_EXPIRED", rule.packageName, rule.uid, "PENDING_RESTORE", res.detail),
                )
            }
        }

        if (didUnblock) {
            val postProbe = runProbeLocked(app, store)
            store = maybeDisableChain3IfEmptyLocked(app, store, postProbe.trafficController.blockedUids, nowWall)
        }
        FirewallStore.save(app, store)
        return store
    }

    // -------------------------------------------------------------------------
    // Profile Management (Diff-Based Switching)
    // -------------------------------------------------------------------------

    fun createProfile(
        context: Context,
        rawName: String,
        blockedPackages: Set<String>,
        dnsConfig: PrivateDnsConfig? = null,
    ): Result<FirewallProfile> {
        val app = context.applicationContext ?: context
        val name = FirewallRulePolicy.sanitizeProfileName(rawName)
        if (name.isEmpty()) return Result.failure(IllegalArgumentException("empty_name"))
        val safeDns = dnsConfig?.takeIf { PrivateDnsPolicy.resolveConfig(it) != null }
        val current = FirewallStore.load(app)
        if (current.profiles.size >= FirewallStoreState.MAX_PROFILES) {
            return Result.failure(IllegalStateException("max_profiles"))
        }
        val now = System.currentTimeMillis()
        val safePkgs = blockedPackages.filterTo(LinkedHashSet()) { FirewallCommandParser.isValidPackageName(it) }
        val profile = FirewallProfile(
            id = UUID.randomUUID().toString(),
            name = name,
            blockedPackages = safePkgs,
            dnsConfig = safeDns,
            createdAtMs = now,
            updatedAtMs = now,
        )
        val updated = current.copy(profiles = current.profiles + profile).withEvent(
            FirewallAuditEvent(now, "PROFILE_CREATE", profile.name, -1, "OK", "apps=${safePkgs.size},dns=${safeDns?.preset?.key ?: "keep"}"),
        )
        FirewallStore.save(app, updated)
        val avail = FirewallShortcuts.isAvailable(app)
        val syncStatus = if (avail) FirewallShortcuts.sync(app, updated) else ShortcutSyncStatus()
        _uiState.update {
            it.copy(
                store = updated,
                shortcutAvailable = avail,
                publishedShortcutCount = syncStatus.publishedCount,
                shortcutStatus = syncStatus,
            )
        }
        return Result.success(profile)
    }

    fun renameProfile(context: Context, profileId: String, rawName: String): Result<Unit> {
        val app = context.applicationContext ?: context
        val name = FirewallRulePolicy.sanitizeProfileName(rawName)
        if (name.isEmpty()) return Result.failure(IllegalArgumentException("empty_name"))
        val current = FirewallStore.load(app)
        if (current.profiles.none { it.id == profileId }) {
            return Result.failure(NoSuchElementException("profile_not_found"))
        }
        val now = System.currentTimeMillis()
        val updated = current.copy(
            profiles = current.profiles.map { if (it.id == profileId) it.copy(name = name, updatedAtMs = now) else it },
        )
        FirewallStore.save(app, updated)
        val avail = FirewallShortcuts.isAvailable(app)
        val syncStatus = if (avail) FirewallShortcuts.sync(app, updated) else ShortcutSyncStatus()
        _uiState.update {
            it.copy(
                store = updated,
                shortcutAvailable = avail,
                publishedShortcutCount = syncStatus.publishedCount,
                shortcutStatus = syncStatus,
            )
        }
        return Result.success(Unit)
    }

    suspend fun updateProfileApps(context: Context, profileId: String, blockedPackages: Set<String>): DiffApplyOutcome =
        opMutex.withLock {
            val app = context.applicationContext ?: context
            var store = FirewallStore.load(app)
            if (store.profiles.none { it.id == profileId }) {
                return@withLock DiffApplyOutcome(false, 0, 0, 1, "profile_not_found")
            }
            val now = System.currentTimeMillis()
            val safePkgs = blockedPackages.filterTo(LinkedHashSet()) { FirewallCommandParser.isValidPackageName(it) }
            store = store.copy(
                profiles = store.profiles.map {
                    if (it.id == profileId) it.copy(blockedPackages = safePkgs, updatedAtMs = now) else it
                },
            )
            FirewallStore.save(app, store)
            if (store.activeProfileId == profileId && !store.pausedByRoutine) {
                reconcileActiveStateLocked(app, store, "PROFILE_EDIT")
            } else {
                _uiState.update { it.copy(store = store) }
                DiffApplyOutcome(true, 0, 0, 0, "saved_inactive")
            }
        }

    suspend fun updateProfileDns(context: Context, profileId: String, dnsConfig: PrivateDnsConfig?): ToggleOutcome =
        opMutex.withLock {
            val app = context.applicationContext ?: context
            if (dnsConfig != null && PrivateDnsPolicy.resolveConfig(dnsConfig) == null) {
                return@withLock ToggleOutcome(false, "invalid_dns_hostname")
            }
            var store = FirewallStore.load(app)
            val target = store.profiles.firstOrNull { it.id == profileId }
                ?: return@withLock ToggleOutcome(false, "profile_not_found")
            val now = System.currentTimeMillis()
            store = store.copy(
                profiles = store.profiles.map {
                    if (it.id == profileId) it.copy(dnsConfig = dnsConfig, updatedAtMs = now) else it
                },
            ).withEvent(
                FirewallAuditEvent(now, "PROFILE_DNS_SET", target.name, -1, "OK", dnsConfig?.preset?.key ?: "keep"),
            )
            FirewallStore.save(app, store)
            _uiState.update { it.copy(store = store) }
            if (store.activeProfileId == profileId && !store.pausedByRoutine) {
                val ownerKey = PrivateDnsPolicy.profileOwnerKey(profileId)
                if (dnsConfig != null) {
                    applyDnsLeaseLocked(app, ownerKey, dnsConfig)
                } else {
                    releaseDnsLeaseLocked(app, ownerKey)
                }
            } else {
                ToggleOutcome(true, "saved_inactive")
            }
        }

    fun duplicateProfile(context: Context, profileId: String): Result<FirewallProfile> {
        val app = context.applicationContext ?: context
        val current = FirewallStore.load(app)
        val source = current.profiles.firstOrNull { it.id == profileId }
            ?: return Result.failure(NoSuchElementException("profile_not_found"))
        if (current.profiles.size >= FirewallStoreState.MAX_PROFILES) {
            return Result.failure(IllegalStateException("max_profiles"))
        }
        val copyName = FirewallRulePolicy.sanitizeProfileName("${source.name} (2)")
        return createProfile(app, copyName, source.blockedPackages, source.dnsConfig)
    }

    suspend fun deleteProfile(context: Context, profileId: String): DiffApplyOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        var store = FirewallStore.load(app)
        val target = store.profiles.firstOrNull { it.id == profileId }
            ?: return@withLock DiffApplyOutcome(false, 0, 0, 1, "profile_not_found")
        val wasActive = store.activeProfileId == profileId
        val nextProfiles = store.profiles.filterNot { it.id == profileId }
        val nextRoutine = store.routineConfig.copy(
            disabledProfileIds = store.routineConfig.disabledProfileIds - profileId,
        )
        val nextStack = store.activeProfileRoutineStack.filterNot { it == profileId }
        store = store.copy(
            profiles = nextProfiles,
            activeProfileId = if (wasActive) null else store.activeProfileId,
            previousProfileId = if (store.previousProfileId == profileId) null else store.previousProfileId,
            activeProfileAppliedByRoutine = if (wasActive) false else store.activeProfileAppliedByRoutine,
            activeProfileRoutineStack = nextStack,
            preRoutineProfileId = if (store.preRoutineProfileId == profileId) null else store.preRoutineProfileId,
            routineConfig = nextRoutine,
        ).withEvent(
            FirewallAuditEvent(System.currentTimeMillis(), "PROFILE_DELETE", target.name, -1, "OK", "wasActive=$wasActive"),
        )
        FirewallShortcuts.removeProfileShortcut(app, profileId)
        val avail = FirewallShortcuts.isAvailable(app)
        val syncStatus = if (avail) FirewallShortcuts.sync(app, store) else ShortcutSyncStatus()
        FirewallStore.save(app, store)

        if (wasActive || store.dnsJournal.ownerStack.any { it.ownerKey == PrivateDnsPolicy.profileOwnerKey(profileId) }) {
            releaseDnsLeaseLocked(app, PrivateDnsPolicy.profileOwnerKey(profileId))
            store = FirewallStore.load(app)
        }

        return@withLock if (wasActive) {
            val outcome = reconcileActiveStateLocked(app, store, "PROFILE_DELETE")
            _uiState.update {
                it.copy(
                    shortcutAvailable = avail,
                    publishedShortcutCount = syncStatus.publishedCount,
                    shortcutStatus = syncStatus,
                )
            }
            outcome
        } else {
            _uiState.update {
                it.copy(
                    store = store,
                    shortcutAvailable = avail,
                    publishedShortcutCount = syncStatus.publishedCount,
                    shortcutStatus = syncStatus,
                )
            }
            DiffApplyOutcome(true, 0, 0, 0, "deleted")
        }
    }

    suspend fun applyProfile(
        context: Context,
        profileId: String?,
        byRoutine: Boolean = false,
    ): DiffApplyOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        applyProfileLocked(app, profileId, byRoutine)
    }

    private suspend fun applyProfileLocked(
        app: Context,
        profileId: String?,
        byRoutine: Boolean,
    ): DiffApplyOutcome {
        var store = FirewallStore.load(app)
        if (profileId != null && store.profiles.none { it.id == profileId }) {
            return DiffApplyOutcome(false, 0, 0, 1, "profile_not_found")
        }
        val oldActiveId = store.activeProfileId
        val prevId = if (oldActiveId != profileId) oldActiveId else store.previousProfileId
        store = store.copy(
            previousProfileId = prevId,
            activeProfileId = profileId,
            activeProfileAppliedByRoutine = byRoutine && profileId != null,
            activeProfileRoutineStack = if (!byRoutine) emptyList() else store.activeProfileRoutineStack,
            preRoutineProfileId = if (!byRoutine) null else store.preRoutineProfileId,
            pausedByRoutine = false,
            routinePendingReconcile = false,
        )
        FirewallStore.save(app, store)
        val label = if (byRoutine) "ROUTINE_PROFILE" else "PROFILE_APPLY"
        val outcome = reconcileActiveStateLocked(app, store, label)
        // Reconcile profile Private DNS lease independently so "No change" profiles never touch DNS.
        if (oldActiveId != profileId) {
            val newProfileDns = profileId?.let { id -> store.profiles.firstOrNull { it.id == id }?.dnsConfig }
            if (newProfileDns != null && profileId != null) {
                applyDnsLeaseLocked(app, PrivateDnsPolicy.profileOwnerKey(profileId), newProfileDns)
            }
            if (oldActiveId != null) {
                releaseDnsLeaseLocked(app, PrivateDnsPolicy.profileOwnerKey(oldActiveId))
            }
        }
        if (byRoutine) {
            recordLastRoutineSummary(app, "${profileId ?: "default"}:${if (outcome.success) "OK" else "PARTIAL"}")
        }
        return outcome
    }

    private suspend fun reconcileActiveStateLocked(
        app: Context,
        initialStore: FirewallStoreState,
        reason: String,
    ): DiffApplyOutcome {
        var store = initialStore
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        if (store.corrupted) return DiffApplyOutcome(false, 0, 0, 1, "journal_corrupted")
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return DiffApplyOutcome(false, 0, 0, 1, "shizuku_${ShizukuAccess.status().name.lowercase()}")
        }
        _uiState.update { it.copy(isBusy = true) }
        try {
            val probe = runProbeLocked(app, store)
            if (probe.supportState != FirewallSupportState.READY) {
                return DiffApplyOutcome(false, 0, 0, 1, "support_${probe.supportState.name.lowercase()}")
            }
            val appsJson = FirewallClient.listInstalledApps(app)
            val apps = if (appsJson != null) {
                parseApps(appsJson, probe, store, app.packageName, nowElapsed, nowWall)
            } else {
                _uiState.value.apps.map { recomputeAppState(it, probe, store, app.packageName, nowElapsed, nowWall) }
            }
            val appsByPkg = apps.associateBy { it.packageName }
            val appsByUid = apps.associateBy { it.uid }

            val foreign = FirewallSafetyPolicy.findForeignBlockedUids(probe.trafficController.blockedUids, store.ownedRules)
            val currentOwnedBlocked = probe.trafficController.blockedUids.intersect(store.ownedRules.keys)
            val desiredBlocked = FirewallRulePolicy.computeDesiredBlockedUids(store, appsByPkg)
            val diff = FirewallRulePolicy.computeDiff(currentOwnedBlocked, desiredBlocked, foreign)

            // If we need to add rules and chain3 is disabled, validate pre-activation gate.
            var chain3Active = probe.chain3Enabled == true
            if (diff.toBlock.isNotEmpty() && !chain3Active) {
                if (!FirewallSafetyPolicy.canActivateChain3(probe, store.ownedRules)) {
                    return DiffApplyOutcome(false, 0, 0, diff.toBlock.size, "foreign_rules_block_activation")
                }
            }

            var added = 0
            var removed = 0
            var failed = 0
            var liveTc = probe.trafficController

            for (uid in diff.toBlock) {
                val entry = appsByUid[uid] ?: continue
                if (entry.isProtected || entry.foreignRule) continue
                val needsEnable = !chain3Active
                val res = applySingleUidBlockLocked(app, entry, probe, store, needsEnable, liveTc)
                store = res.store
                liveTc = res.latestTc
                if (res.ok) {
                    added++
                    chain3Active = true
                } else {
                    failed++
                }
            }

            for (uid in diff.toUnblock) {
                val entry = appsByUid[uid] ?: store.ownedRules[uid]?.let {
                    FirewallAppEntry(
                        packageName = it.packageName,
                        label = it.label,
                        uid = it.uid,
                        userId = it.userId,
                        appId = FirewallSafetyPolicy.appIdOf(it.uid),
                    )
                } ?: continue
                val res = applySingleUidUnblockLocked(app, entry, probe, store, liveTc)
                store = res.store
                liveTc = res.latestTc
                if (res.ok) removed++ else failed++
            }

            val midProbe = runProbeLocked(app, store)
            store = maybeDisableChain3IfEmptyLocked(app, store, midProbe.trafficController.blockedUids, nowWall)
            val status = if (failed == 0) "OK" else "PARTIAL"
            store = store.withEvent(
                FirewallAuditEvent(
                    timestampMs = nowWall,
                    action = reason,
                    packageName = store.activeProfile?.name ?: "default",
                    uid = -1,
                    result = status,
                    detail = "+$added,-$removed,!$failed",
                ),
            )
            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            _uiState.update {
                it.copy(
                    probe = postProbe,
                    store = store,
                    nowElapsedMs = nowElapsed,
                    apps = apps.map { e -> recomputeAppState(e, postProbe, store, app.packageName, nowElapsed, nowWall) }
                        .sortedWith(appComparator()),
                )
            }
            return DiffApplyOutcome(failed == 0, added, removed, failed, "+$added,-$removed,!$failed")
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    // -------------------------------------------------------------------------
    // Samsung Modes & Routines Integration
    // -------------------------------------------------------------------------

    fun updateRoutineConfig(context: Context, updater: (RoutineIntegrationConfig) -> RoutineIntegrationConfig) {
        val app = context.applicationContext ?: context
        val current = FirewallStore.load(app)
        var nextCfg = updater(current.routineConfig)
        if (nextCfg.enabled && nextCfg.shortcutToken.isBlank()) {
            nextCfg = nextCfg.copy(shortcutToken = newToken())
        }
        val nextStore = current.copy(routineConfig = nextCfg)
        FirewallStore.save(app, nextStore)
        val avail = FirewallShortcuts.isAvailable(app)
        val syncStatus = if (avail) FirewallShortcuts.sync(app, nextStore) else ShortcutSyncStatus()
        _uiState.update {
            it.copy(
                store = nextStore,
                shortcutAvailable = avail,
                publishedShortcutCount = syncStatus.publishedCount,
                shortcutStatus = syncStatus,
            )
        }
    }

    fun upsertDnsShortcut(
        context: Context,
        preset: PrivateDnsPreset,
        customHostname: String,
        enabled: Boolean,
    ): Result<Unit> {
        val app = context.applicationContext ?: context
        val key = preset.key
        val candidate = PrivateDnsConfig(preset, customHostname.trim().lowercase())
        if (enabled && PrivateDnsPolicy.resolveConfig(candidate) == null) {
            return Result.failure(IllegalArgumentException("invalid_dns_hostname"))
        }
        updateRoutineConfig(app) { cfg ->
            val filtered = cfg.dnsShortcuts.filterNot { it.key == key }
            val nextList = if (!enabled && customHostname.isBlank() && !preset.requiresCustomHost) {
                filtered
            } else {
                (filtered + DnsShortcutEntry(key = key, config = candidate, enabled = enabled))
                    .take(PrivateDnsPolicy.MAX_DNS_SHORTCUT_ENTRIES)
            }
            cfg.copy(dnsShortcuts = nextList)
        }
        return Result.success(Unit)
    }

    /**
     * Validates an incoming Intent strictly inside `FirewallFeatureEntry.handlesIntent(intent)`.
     * Returns true ONLY for Firewall routine Intents so Base routes to the Firewall page.
     */
    fun handleIncomingIntent(context: Context, intent: Intent): Boolean {
        if (intent.action != FirewallRoutinePolicy.ACTION_ROUTINE) return false
        val actionKey = intent.getStringExtra(FirewallRoutinePolicy.EXTRA_ROUTINE_ACTION)
        val phaseKey = intent.getStringExtra(FirewallRoutinePolicy.EXTRA_ROUTINE_PHASE)
        val profileId = intent.getStringExtra(FirewallRoutinePolicy.EXTRA_PROFILE_ID)
        val dnsKey = intent.getStringExtra(FirewallRoutinePolicy.EXTRA_DNS_KEY)
        val token = intent.getStringExtra(FirewallRoutinePolicy.EXTRA_TOKEN)

        val now = System.currentTimeMillis()
        // Include phaseKey so an explicit STOP immediately after START is NOT suppressed as a duplicate.
        val dedupeKey = "${actionKey.orEmpty()}:${phaseKey.orEmpty()}:${profileId.orEmpty()}:${dnsKey.orEmpty()}"
        if (FirewallRoutinePolicy.isDuplicateTrigger(lastRoutineKey, lastRoutineAtMs, dedupeKey, now)) {
            return true
        }
        lastRoutineKey = dedupeKey
        lastRoutineAtMs = now

        val app = context.applicationContext ?: context
        val store = FirewallStore.load(app)
        when (
            val result = FirewallRoutinePolicy.validateRequest(
                intentAction = intent.action,
                routineActionKey = actionKey,
                phaseKey = phaseKey,
                profileId = profileId,
                token = token,
                store = store,
                dnsKey = dnsKey,
            )
        ) {
            is FirewallRoutinePolicy.ValidationResult.Authorized -> {
                pendingAuthorizedRoutine = result
                scope.launch { executePendingRoutineIfAny(app) }
            }
            is FirewallRoutinePolicy.ValidationResult.NeedsConfirmation -> {
                _uiState.update {
                    it.copy(
                        pendingRoutineConfirmation = PendingRoutineConfirmation(
                            actionType = result.action,
                            phase = result.phase,
                            profileId = result.profileId,
                            dnsKey = result.dnsKey,
                            reason = result.reason,
                        ),
                    )
                }
            }
            is FirewallRoutinePolicy.ValidationResult.Rejected -> {
                val updated = store.withEvent(
                    FirewallAuditEvent(now, "ROUTINE_REJECTED", profileId ?: dnsKey.orEmpty(), -1, "DENIED", result.reason),
                )
                FirewallStore.save(app, updated)
                _uiState.update { it.copy(store = updated, lastMessage = "routine_rejected:${result.reason}") }
            }
        }
        return true
    }

    suspend fun confirmPendingRoutine(context: Context): String {
        val pending = _uiState.value.pendingRoutineConfirmation ?: return "none"
        _uiState.update { it.copy(pendingRoutineConfirmation = null) }
        return executeRoutineAction(context, pending.actionType, pending.phase, pending.profileId, pending.dnsKey)
    }

    fun dismissPendingRoutine() {
        _uiState.update { it.copy(pendingRoutineConfirmation = null) }
    }

    private suspend fun executePendingRoutineIfAny(app: Context) {
        val pending = pendingAuthorizedRoutine ?: return
        pendingAuthorizedRoutine = null
        executeRoutineAction(app, pending.action, pending.phase, pending.profileId, pending.dnsKey)
    }

    private suspend fun executeRoutineAction(
        context: Context,
        action: RoutineActionType,
        phase: RoutineEventPhase,
        profileId: String?,
        dnsKey: String? = null,
    ): String = opMutex.withLock {
        val app = context.applicationContext ?: context
        val now = System.currentTimeMillis()
        val current = FirewallStore.load(app)

        if (action == RoutineActionType.DNS) {
            val key = dnsKey?.trim()?.lowercase().orEmpty()
            val entry = current.routineConfig.dnsShortcuts.firstOrNull { it.key == key }
            if (entry == null) {
                recordLastRoutineSummary(app, "dns_shortcut_not_found")
                return@withLock "dns_shortcut_not_found"
            }
            val ownerKey = PrivateDnsPolicy.routineOwnerKey(key)
            val outcome = if (phase == RoutineEventPhase.START) {
                applyDnsLeaseLocked(app, ownerKey, entry.config)
            } else {
                releaseDnsLeaseLocked(app, ownerKey)
            }
            val summary = "dns_${phase.key}:$key:${if (outcome.success) "OK" else outcome.detail}"
            recordLastRoutineSummary(app, summary)
            return@withLock outcome.detail
        }

        val transition = FirewallRoutinePolicy.applyRoutineEvent(current, action, phase, profileId)
        if (!transition.changed) {
            recordLastRoutineSummary(app, transition.summary)
            return@withLock transition.summary
        }

        if (!transition.needsReconcile) {
            val saved = transition.nextStore.withEvent(
                FirewallAuditEvent(now, "ROUTINE_${action.name}_${phase.name}", profileId.orEmpty(), -1, "OK", transition.summary),
            )
            FirewallStore.save(app, saved)
            recordLastRoutineSummary(app, transition.summary)
            return@withLock transition.summary
        }

        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val deferred = transition.nextStore.copy(routinePendingReconcile = true).withEvent(
                FirewallAuditEvent(now, "ROUTINE_PENDING_SHIZUKU", profileId.orEmpty(), -1, "PENDING", transition.summary),
            )
            FirewallStore.save(app, deferred)
            recordLastRoutineSummary(app, "${transition.summary}:pending_shizuku")
            return@withLock "${transition.summary}:pending_shizuku"
        }

        val reasonLabel = "ROUTINE_${action.name}_${phase.name}"
        FirewallStore.save(app, transition.nextStore.copy(routinePendingReconcile = true))
        val out = reconcileActiveStateLocked(app, transition.nextStore, reasonLabel)
        // Profile routine START/STOP manages its own Private DNS lease; Firewall ON/OFF never alters DNS.
        if (action == RoutineActionType.PROFILE && !profileId.isNullOrBlank()) {
            val ownerKey = PrivateDnsPolicy.profileOwnerKey(profileId)
            val profDns = transition.nextStore.profiles.firstOrNull { it.id == profileId }?.dnsConfig
            if (phase == RoutineEventPhase.START && profDns != null) {
                applyDnsLeaseLocked(app, ownerKey, profDns)
            } else if (phase == RoutineEventPhase.STOP) {
                releaseDnsLeaseLocked(app, ownerKey)
            }
        }
        val latest = FirewallStore.load(app)
        val finalStore = latest.copy(routinePendingReconcile = !out.success)
        FirewallStore.save(app, finalStore)
        val summary = "${transition.summary}:${if (out.success) "OK" else "PARTIAL"}"
        recordLastRoutineSummary(app, summary)
        out.detail
    }

    private fun recordLastRoutineSummary(app: Context, summary: String) {
        val now = System.currentTimeMillis()
        val current = FirewallStore.load(app)
        val updated = current.copy(
            routineConfig = current.routineConfig.copy(
                lastActionSummary = summary,
                lastActionAtMs = now,
            ),
        )
        FirewallStore.save(app, updated)
        _uiState.update { it.copy(store = updated) }
    }

    // -------------------------------------------------------------------------
    // Restore All & Lifecycle Hooks
    // -------------------------------------------------------------------------

    suspend fun restoreAllOwnedRules(context: Context): RestoreOutcome = opMutex.withLock {
        restoreAllOwnedRulesLocked(context.applicationContext ?: context, reason = "manual_restore")
    }

    private suspend fun restoreAllOwnedRulesLocked(app: Context, reason: String): RestoreOutcome {
        _uiState.update { it.copy(isBusy = true, busyPackage = null) }
        try {
            var store = FirewallStore.load(app)
            if (store.corrupted) return RestoreOutcome(false, 0, 1, "journal_corrupted")
            val hasAnything = store.ownedRules.isNotEmpty() || store.moduleActivatedChain3 ||
                store.manualBlockedUids.isNotEmpty() || store.tempBlocks.isNotEmpty() || store.activeProfileId != null
            if (!hasAnything) return RestoreOutcome(true, 0, 0, "no_owned_rules")

            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                return RestoreOutcome(false, 0, store.ownedRules.size, "shizuku_${ShizukuAccess.status().name.lowercase()}")
            }

            val probe = runProbeLocked(app, store)
            if (!probe.help.allRequiredCommandsPresent || !probe.trafficController.readable) {
                return RestoreOutcome(false, 0, store.ownedRules.size, "support_${probe.supportState.name.lowercase()}")
            }

            val nowElapsed = SystemClock.elapsedRealtime()
            val nowWall = System.currentTimeMillis()
            val postRebootCleared = FirewallRuleEngine.isPostRebootReset(
                store = store,
                currentBootId = probe.bootId,
                chain3Enabled = probe.chain3Enabled,
                bpfBlockedUids = probe.trafficController.blockedUids,
            )
            if (postRebootCleared) {
                val clearedCount = store.ownedRules.size + store.tempBlocks.size
                store = store.copy(
                    bootId = "",
                    initialChain3Enabled = null,
                    moduleActivatedChain3 = false,
                    ownedRules = emptyMap(),
                    manualBlockedUids = emptySet(),
                    tempBlocks = emptyMap(),
                    activeProfileId = null,
                    activeProfileAppliedByRoutine = false,
                    pausedByRoutine = false,
                    firewallRoutineActive = false,
                    activeProfileRoutineStack = emptyList(),
                    preRoutineProfileId = null,
                    preRoutinePaused = false,
                    routinePendingReconcile = false,
                ).withEvent(
                    FirewallAuditEvent(nowWall, "RESTORE_ALL", "", -1, "CLEARED_ON_REBOOT", "reason=$reason,count=$clearedCount"),
                )
                FirewallStore.save(app, store)
                _uiState.update {
                    it.copy(
                        probe = probe,
                        store = store,
                        bootResetDetected = false,
                        nowElapsedMs = nowElapsed,
                        apps = it.apps.map { e -> recomputeAppState(e, probe, store, app.packageName, nowElapsed, nowWall) },
                    )
                }
                return RestoreOutcome(true, clearedCount, 0, "cleared_on_reboot")
            }

            val plan = FirewallRuleEngine.planRestoreAll(
                store = store,
                bpfBlockedUids = probe.trafficController.blockedUids,
                supportsUserFlag = probe.help.supportsUserFlag,
            )
            var restored = 0
            var failed = 0
            for ((uid, skipReason) in plan.skippedUnsafeRules) {
                val skippedRule = store.ownedRules[uid]
                store = store.withEvent(
                    FirewallAuditEvent(
                        nowWall, "RESTORE_REFUSED", skippedRule?.packageName.orEmpty(), uid, "DENIED", skipReason,
                    ),
                )
                failed++
            }
            var liveTc = probe.trafficController
            for (rule in plan.rulesToRestore) {
                val ownedSet = rule.allOwnedUids
                val useUserFlag = probe.help.supportsUserFlag && rule.userId != 0
                val stillBlockedSet = ownedSet.intersect(liveTc.blockedUids)
                if (stillBlockedSet.isEmpty() && rule.initialEnabled) {
                    store = FirewallRuleEngine.recordRuleRemoved(
                        store, rule.uid, rule.packageName, nowWall, "RESTORE", "already_allowed,uids=${ownedSet.size}",
                    )
                    restored++
                    continue
                }
                val guardFailure = FirewallRuleEngine.checkPackageMutationGuard(
                    primaryUid = rule.uid,
                    appId = rule.effectiveAppId,
                    wantBlocked = !rule.initialEnabled,
                    useUserFlag = useUserFlag,
                    trafficController = liveTc,
                    ownedRules = store.ownedRules,
                )
                if (guardFailure != null) {
                    store = store.withEvent(
                        FirewallAuditEvent(nowWall, "RESTORE_REFUSED", rule.packageName, rule.uid, "DENIED", guardFailure),
                    )
                    failed++
                    continue
                }
                val reply = FirewallClient.setPackageNetworkingEnabled(
                    app, rule.packageName, rule.userId, rule.uid, rule.initialEnabled, useUserFlag,
                )
                if (reply == null) {
                    failed++
                    continue
                }
                if (reply.afterTc.readable) {
                    liveTc = reply.afterTc
                }
                val expectedDenied = !rule.initialEnabled
                val primaryActualDenied = rule.uid in reply.afterTc.blockedUids
                val remainingOwnedBlocked = ownedSet.intersect(reply.afterTc.blockedUids)
                val allMatch = if (rule.initialEnabled) remainingOwnedBlocked.isEmpty() else primaryActualDenied == expectedDenied
                if (reply.afterTc.readable && reply.afterPkgEnabled == rule.initialEnabled && allMatch) {
                    val allOwnedNow = FirewallSafetyPolicy.allOwnedUids(store.ownedRules)
                    val unexpectedRemoved = if (reply.beforeTc.readable) {
                        (reply.beforeTc.blockedUids - reply.afterTc.blockedUids).count { it !in allOwnedNow }
                    } else 0
                    val detail = "reason=$reason,uids=${ownedSet.size}"
                    store = FirewallRuleEngine.recordRuleRemoved(store, rule.uid, rule.packageName, nowWall, "RESTORE", detail)
                    if (unexpectedRemoved > 0) {
                        store = store.withEvent(
                            FirewallAuditEvent(
                                nowWall, "UNEXPECTED_BPF_REMOVE", rule.packageName, rule.uid, "UNVERIFIED",
                                "count=$unexpectedRemoved",
                            ),
                        )
                    }
                    restored++
                } else {
                    failed++
                    if (rule.initialEnabled && !primaryActualDenied && remainingOwnedBlocked.isNotEmpty()) {
                        store = FirewallRuleEngine.recordRulePartialRemaining(
                            store, rule, remainingOwnedBlocked, nowWall,
                            "restore_sibling_blocked:${remainingOwnedBlocked.size}",
                        )
                    } else {
                        store = store.withEvent(
                            FirewallAuditEvent(
                                nowWall, "RESTORE", rule.packageName, rule.uid, "FAILED",
                                "pkg=${reply.afterPkgEnabled},bpfDenied=$primaryActualDenied,rem=${remainingOwnedBlocked.size}",
                            ),
                        )
                    }
                }
            }

            if (failed == 0) {
                store = store.copy(
                    manualBlockedUids = emptySet(),
                    tempBlocks = emptyMap(),
                    activeProfileId = null,
                    activeProfileAppliedByRoutine = false,
                    pausedByRoutine = false,
                    firewallRoutineActive = false,
                    activeProfileRoutineStack = emptyList(),
                    preRoutineProfileId = null,
                    preRoutinePaused = false,
                    routinePendingReconcile = false,
                )
                val postProbeBeforeChain = runProbeLocked(app, store)
                store = maybeDisableChain3IfEmptyLocked(app, store, postProbeBeforeChain.trafficController.blockedUids, nowWall)
            }

            FirewallStore.save(app, store)
            val postProbe = runProbeLocked(app, store)
            _uiState.update {
                it.copy(
                    probe = postProbe,
                    store = store,
                    bootResetDetected = false,
                    nowElapsedMs = nowElapsed,
                    apps = it.apps.map { e -> recomputeAppState(e, postProbe, store, app.packageName, nowElapsed, nowWall) }
                        .sortedWith(appComparator()),
                )
            }
            val msg = if (failed == 0) "restored:$restored" else "partial:restored=$restored,failed=$failed"
            return RestoreOutcome(failed == 0, restored, failed, msg)
        } finally {
            _uiState.update { it.copy(isBusy = false, busyPackage = null) }
        }
    }

    suspend fun prepareForRemoval(context: Context) = opMutex.withLock {
        val app = context.applicationContext ?: context
        tickerJob?.cancel()
        runCatching { AutoDnsGuardClient.stopAndRestore(app, restoreBackground = true) }
        val outcome = restoreAllOwnedRulesLocked(app, reason = "module_removal")
        restoreOwnedDnsBeforeRemovalLocked(app)
        FirewallShortcuts.removeAllFirewallShortcuts(app)
        FirewallClient.disconnect()
        if (!outcome.success) {
            throw IllegalStateException("Firewall rules could not be restored before removal: ${outcome.message}")
        }
    }

    suspend fun prepareForPackageChange(context: Context) = opMutex.withLock {
        val app = context.applicationContext ?: context
        tickerJob?.cancel()
        runCatching { AutoDnsGuardClient.stopAndRestore(app, restoreBackground = true) }
        val outcome = restoreAllOwnedRulesLocked(app, reason = "module_update")
        // Keep user profiles, Modes & Routines shortcuts, Private DNS journal, and Auto-DNS rules across OTA updates.
        FirewallClient.disconnect()
        if (!outcome.success) {
            throw IllegalStateException("Firewall rules could not be restored before update: ${outcome.message}")
        }
    }

    fun exportBackup(context: Context): JSONObject {
        val app = context.applicationContext ?: context
        return FirewallStore.encode(FirewallStore.load(app))
    }

    fun applyBackup(context: Context, data: JSONObject) {
        val app = context.applicationContext ?: context
        val decoded = FirewallStore.decode(data.toString())
        if (!decoded.corrupted) {
            // Preserve profiles & routine preferences; never auto-block or overwrite active DNS on backup restore!
            val safe = decoded.copy(
                ownedRules = emptyMap(),
                manualBlockedUids = emptySet(),
                tempBlocks = emptyMap(),
                activeProfileId = null,
                moduleActivatedChain3 = false,
                activeProfileAppliedByRoutine = false,
                pausedByRoutine = false,
                firewallRoutineActive = false,
                activeProfileRoutineStack = emptyList(),
                preRoutineProfileId = null,
                preRoutinePaused = false,
                routinePendingReconcile = false,
                dnsJournal = PrivateDnsJournal(),
            )
            FirewallStore.save(app, safe)
            val avail = FirewallShortcuts.isAvailable(app)
            val syncStatus = if (avail) FirewallShortcuts.sync(app, safe) else ShortcutSyncStatus()
            _uiState.update {
                it.copy(
                    store = safe,
                    shortcutAvailable = avail,
                    publishedShortcutCount = syncStatus.publishedCount,
                    shortcutStatus = syncStatus,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // System Private DNS Management (Shizuku UID 2000, independent journal)
    // -------------------------------------------------------------------------

    suspend fun applyManualDns(context: Context, config: PrivateDnsConfig): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        applyDnsLeaseLocked(app, PrivateDnsPolicy.OWNER_MANUAL, config)
    }

    suspend fun restorePreviousDns(context: Context): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        releaseDnsLeaseLocked(app, PrivateDnsPolicy.OWNER_MANUAL)
    }

    private suspend fun refreshPrivateDnsLocked(app: Context, initialStore: FirewallStoreState): PrivateDnsStateSnapshot {
        var store = initialStore
        val live = FirewallClient.readPrivateDnsState(app)
        val now = System.currentTimeMillis()
        val dj = store.dnsJournal

        // Detect external modification before attempting any pending restore.
        if (dj.owned && live.mode != null && PrivateDnsPolicy.isExternallyModified(live.mode, live.specifier, dj)) {
            val cleared = PrivateDnsJournal(
                owned = false,
                previousMode = null,
                previousSpecifier = null,
                appliedMode = null,
                appliedSpecifier = null,
                ownerStack = emptyList(),
                pendingRestore = false,
                externalConflictDetected = true,
                updatedAtMs = now,
            )
            store = store.copy(dnsJournal = cleared).withEvent(
                FirewallAuditEvent(
                    now,
                    "DNS_EXTERNAL_EDIT",
                    PrivateDnsPolicy.redactForDiagnostics(live.mode, live.specifier),
                    -1,
                    "CLEARED_OWNERSHIP",
                    "kept_external",
                ),
            )
            FirewallStore.save(app, store)
            return live
        }

        // Retry pending restore once Shizuku is READY again and external state matches what we wrote.
        if (dj.pendingRestore && dj.owned && live.mode != null) {
            val restoreOutcome = releaseDnsLeaseLocked(app, PrivateDnsPolicy.OWNER_MANUAL)
            if (restoreOutcome.success) {
                return _uiState.value.dnsState
            }
        }
        return live
    }

    private suspend fun applyDnsLeaseLocked(
        app: Context,
        ownerKey: String,
        config: PrivateDnsConfig,
    ): ToggleOutcome {
        val spec = PrivateDnsPolicy.resolveConfig(config)
            ?: return ToggleOutcome(false, "invalid_dns_hostname")
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return ToggleOutcome(false, "shizuku_${ShizukuAccess.status().name.lowercase()}")
        }
        _uiState.update { it.copy(dnsBusy = true) }
        try {
            val now = System.currentTimeMillis()
            var store = FirewallStore.load(app)
            val before = FirewallClient.readPrivateDnsState(app)
            if (before.verificationState == PrivateDnsVerificationState.PERMISSION_DENIED) {
                _uiState.update { it.copy(dnsState = before) }
                return ToggleOutcome(false, "dns_permission_denied")
            }

            val plan = PrivateDnsPolicy.planAcquireLease(
                journal = store.dnsJournal,
                currentMode = before.mode,
                currentSpecifier = before.specifier,
                ownerKey = ownerKey,
                target = spec,
                nowMs = now,
            )
            if (plan !is PrivateDnsPolicy.LeaseAction.Apply) {
                return ToggleOutcome(true, "dns_noop")
            }

            // Write-ahead journal BEFORE mutating Private DNS global settings.
            val walStore = store.copy(dnsJournal = plan.nextJournal)
            if (FirewallStore.save(app, walStore).isFailure) {
                return ToggleOutcome(false, "journal_write_failed")
            }
            store = walStore

            val (writeOk, after) = FirewallClient.applyPrivateDns(app, plan.target)
            if (after.verificationState == PrivateDnsVerificationState.PERMISSION_DENIED) {
                // Roll back journal if settings command was denied.
                val reverted = store.copy(dnsJournal = PrivateDnsJournal(updatedAtMs = now))
                    .withEvent(FirewallAuditEvent(now, "DNS_APPLY", PrivateDnsPolicy.redactForDiagnostics(spec.mode, spec.specifier), -1, "PERMISSION_DENIED", ownerKey))
                FirewallStore.save(app, reverted)
                _uiState.update { it.copy(store = reverted, dnsState = after) }
                return ToggleOutcome(false, "dns_permission_denied")
            }

            // Auto-rollback if newly applied hostname breaks connectivity and rollback target is safe.
            if (writeOk && after.verificationState == PrivateDnsVerificationState.FAILED_CONNECTIVITY && spec.mode == PrivateDnsPolicy.MODE_HOSTNAME) {
                val rollbackTarget = PrivateDnsPolicy.safeRollbackTarget(plan.nextJournal, spec.mode)
                if (rollbackTarget != null) {
                    val (rbOk, rbAfter) = FirewallClient.applyPrivateDns(app, rollbackTarget)
                    val clearedJournal = if (rbOk) {
                        PrivateDnsJournal(updatedAtMs = System.currentTimeMillis())
                    } else {
                        plan.nextJournal.copy(pendingRestore = true, updatedAtMs = System.currentTimeMillis())
                    }
                    store = store.copy(dnsJournal = clearedJournal).withEvent(
                        FirewallAuditEvent(
                            now,
                            "DNS_AUTO_ROLLBACK",
                            PrivateDnsPolicy.redactForDiagnostics(spec.mode, spec.specifier),
                            -1,
                            if (rbOk) "ROLLED_BACK" else "ROLLBACK_FAILED",
                            "owner=$ownerKey",
                        ),
                    )
                    FirewallStore.save(app, store)
                    _uiState.update { it.copy(store = store, dnsState = rbAfter) }
                    return ToggleOutcome(false, if (rbOk) "dns_rolled_back" else "dns_connectivity_failed")
                }
            }

            val finalStore = if (!writeOk) {
                store.copy(dnsJournal = plan.nextJournal.copy(pendingRestore = false)).withEvent(
                    FirewallAuditEvent(now, "DNS_APPLY", PrivateDnsPolicy.redactForDiagnostics(spec.mode, spec.specifier), -1, "FAILED", after.rawDetail),
                )
            } else {
                store.withEvent(
                    FirewallAuditEvent(
                        now,
                        "DNS_APPLY",
                        PrivateDnsPolicy.redactForDiagnostics(spec.mode, spec.specifier),
                        -1,
                        after.verificationState.name,
                        "owner=$ownerKey",
                    ),
                )
            }
            FirewallStore.save(app, finalStore)
            val mon = if (finalStore.autoDnsConfig.enabled) {
                syncAutoDnsDaemonLocked(app, finalStore, after, forceClearExternal = false)
            } else {
                _uiState.value.autoDnsMonitor
            }
            _uiState.update { it.copy(store = finalStore, dnsState = after, autoDnsMonitor = mon) }
            return ToggleOutcome(writeOk && after.verificationState != PrivateDnsVerificationState.FAILED_CONNECTIVITY, after.verificationState.name)
        } finally {
            _uiState.update { it.copy(dnsBusy = false) }
        }
    }

    private suspend fun releaseDnsLeaseLocked(
        app: Context,
        ownerKey: String,
    ): ToggleOutcome {
        var store = FirewallStore.load(app)
        if (!store.dnsJournal.owned) return ToggleOutcome(true, "dns_not_owned")

        val now = System.currentTimeMillis()
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val pending = store.copy(dnsJournal = store.dnsJournal.copy(pendingRestore = true, updatedAtMs = now))
                .withEvent(FirewallAuditEvent(now, "DNS_RESTORE", "", -1, "PENDING_SHIZUKU", ownerKey))
            FirewallStore.save(app, pending)
            _uiState.update { it.copy(store = pending) }
            return ToggleOutcome(false, "shizuku_${ShizukuAccess.status().name.lowercase()}")
        }

        _uiState.update { it.copy(dnsBusy = true) }
        try {
            val live = FirewallClient.readPrivateDnsState(app)
            if (live.mode == null) {
                val pending = store.copy(dnsJournal = store.dnsJournal.copy(pendingRestore = true, updatedAtMs = now))
                FirewallStore.save(app, pending)
                _uiState.update { it.copy(store = pending, dnsState = live) }
                return ToggleOutcome(false, "dns_unreadable")
            }

            when (
                val plan = PrivateDnsPolicy.planReleaseLease(
                    journal = store.dnsJournal,
                    currentMode = live.mode,
                    currentSpecifier = live.specifier,
                    ownerKey = ownerKey,
                    nowMs = now,
                )
            ) {
                is PrivateDnsPolicy.LeaseAction.ExternalConflict -> {
                    val updated = store.copy(dnsJournal = plan.nextJournal).withEvent(
                        FirewallAuditEvent(now, "DNS_RESTORE", "", -1, "SKIPPED_EXTERNAL", plan.reason),
                    )
                    FirewallStore.save(app, updated)
                    _uiState.update { it.copy(store = updated, dnsState = live) }
                    return ToggleOutcome(false, plan.reason)
                }
                is PrivateDnsPolicy.LeaseAction.NoOp -> {
                    val updated = store.copy(dnsJournal = plan.nextJournal)
                    FirewallStore.save(app, updated)
                    _uiState.update { it.copy(store = updated, dnsState = live) }
                    return ToggleOutcome(true, plan.reason)
                }
                is PrivateDnsPolicy.LeaseAction.Apply -> {
                    val (ok, after) = FirewallClient.applyPrivateDns(app, plan.target)
                    val nextJournal = if (ok) {
                        plan.nextJournal
                    } else {
                        store.dnsJournal.copy(pendingRestore = true, updatedAtMs = now)
                    }
                    val updated = store.copy(dnsJournal = nextJournal).withEvent(
                        FirewallAuditEvent(
                            now,
                            "DNS_RESTORE",
                            PrivateDnsPolicy.redactForDiagnostics(plan.target.mode, plan.target.specifier),
                            -1,
                            if (ok) after.verificationState.name else "FAILED",
                            "owner=$ownerKey",
                        ),
                    )
                    FirewallStore.save(app, updated)
                    val mon = if (updated.autoDnsConfig.enabled) {
                        syncAutoDnsDaemonLocked(app, updated, after, forceClearExternal = false)
                    } else {
                        _uiState.value.autoDnsMonitor
                    }
                    _uiState.update { it.copy(store = updated, dnsState = after, autoDnsMonitor = mon) }
                    return ToggleOutcome(ok, if (ok) after.verificationState.name else "dns_restore_failed")
                }
            }
        } finally {
            _uiState.update { it.copy(dnsBusy = false) }
        }
    }

    private suspend fun restoreOwnedDnsBeforeRemovalLocked(app: Context) {
        val store = FirewallStore.load(app)
        if (store.dnsJournal.owned) {
            releaseDnsLeaseLocked(app, PrivateDnsPolicy.OWNER_MANUAL)
        }
    }

    // -------------------------------------------------------------------------
    // Automatic Foreground-App Private DNS (DEV11 — event-driven Shizuku daemon)
    // -------------------------------------------------------------------------

    suspend fun setAutoDnsEnabled(context: Context, enabled: Boolean): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        var store = FirewallStore.load(app)
        val nextCfg = store.autoDnsConfig.copy(enabled = enabled)
        store = store.copy(autoDnsConfig = nextCfg).withEvent(
            FirewallAuditEvent(System.currentTimeMillis(), "AUTO_DNS_TOGGLE", "", -1, "OK", "enabled=$enabled,rules=${nextCfg.rules.size}"),
        )
        FirewallStore.save(app, store)
        val mon = if (enabled) {
            syncAutoDnsDaemonLocked(app, store, _uiState.value.dnsState, forceClearExternal = true)
        } else {
            val stopped = AutoDnsGuardClient.stopAndRestore(app, restoreBackground = true)
            if (stopped.lastError == "shizuku_not_ready" && _uiState.value.autoDnsMonitor.activeRuleId != null) {
                store = store.copy(dnsJournal = store.dnsJournal.copy(pendingRestore = true))
                FirewallStore.save(app, store)
            }
            stopped
        }
        val liveDns = if (ShizukuAccess.status() == ShizukuStatus.READY) {
            FirewallClient.readPrivateDnsState(app)
        } else {
            _uiState.value.dnsState
        }
        _uiState.update { it.copy(store = store, dnsState = liveDns, autoDnsMonitor = mon) }
        val ok = !enabled || (mon.running && mon.listenerRegistered)
        ToggleOutcome(ok, if (ok) "ok" else mon.lastError.ifBlank { mon.backend })
    }

    suspend fun setAutoDnsDefault(context: Context, config: PrivateDnsConfig): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        if (PrivateDnsPolicy.resolveConfig(config) == null) {
            return@withLock ToggleOutcome(false, "invalid_dns_hostname")
        }
        var store = FirewallStore.load(app)
        store = store.copy(autoDnsConfig = store.autoDnsConfig.copy(defaultDnsConfig = config))
        FirewallStore.save(app, store)
        val applyOutcome = if (store.dnsJournal.ownerStack.none { it.ownerKey != AutoDnsPolicy.OWNER_AUTO_APP }) {
            applyDnsLeaseLocked(app, PrivateDnsPolicy.OWNER_MANUAL, config)
        } else {
            ToggleOutcome(true, "saved_default")
        }
        val mon = if (store.autoDnsConfig.enabled) {
            syncAutoDnsDaemonLocked(app, FirewallStore.load(app), _uiState.value.dnsState, forceClearExternal = false)
        } else {
            _uiState.value.autoDnsMonitor
        }
        _uiState.update { it.copy(store = FirewallStore.load(app), autoDnsMonitor = mon) }
        applyOutcome
    }

    suspend fun upsertAutoDnsRule(context: Context, rule: AutoDnsRule): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        if (PrivateDnsPolicy.resolveConfig(rule.dnsConfig) == null) {
            return@withLock ToggleOutcome(false, "invalid_dns_hostname")
        }
        var store = FirewallStore.load(app)
        val nextRules = AutoDnsPolicy.upsertRule(store.autoDnsConfig.rules, rule)
        store = store.copy(autoDnsConfig = store.autoDnsConfig.copy(rules = nextRules)).withEvent(
            FirewallAuditEvent(System.currentTimeMillis(), "AUTO_DNS_RULE_UPSERT", "", -1, "OK", "count=${nextRules.size}"),
        )
        FirewallStore.save(app, store)
        val mon = if (store.autoDnsConfig.enabled) {
            syncAutoDnsDaemonLocked(app, store, _uiState.value.dnsState, forceClearExternal = false)
        } else {
            _uiState.value.autoDnsMonitor
        }
        _uiState.update { it.copy(store = store, autoDnsMonitor = mon) }
        ToggleOutcome(true, "saved")
    }

    suspend fun removeAutoDnsRule(context: Context, ruleId: String): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        var store = FirewallStore.load(app)
        val nextRules = AutoDnsPolicy.removeRule(store.autoDnsConfig.rules, ruleId)
        store = store.copy(autoDnsConfig = store.autoDnsConfig.copy(rules = nextRules)).withEvent(
            FirewallAuditEvent(System.currentTimeMillis(), "AUTO_DNS_RULE_REMOVE", "", -1, "OK", "count=${nextRules.size}"),
        )
        FirewallStore.save(app, store)
        val mon = if (store.autoDnsConfig.enabled) {
            syncAutoDnsDaemonLocked(app, store, _uiState.value.dnsState, forceClearExternal = false)
        } else {
            _uiState.value.autoDnsMonitor
        }
        _uiState.update { it.copy(store = store, autoDnsMonitor = mon) }
        ToggleOutcome(true, "removed")
    }

    suspend fun resumeAutoDnsAfterExternalChange(context: Context): ToggleOutcome = opMutex.withLock {
        val app = context.applicationContext ?: context
        val store = FirewallStore.load(app)
        if (!store.autoDnsConfig.enabled) return@withLock ToggleOutcome(false, "disabled")
        val mon = syncAutoDnsDaemonLocked(app, store, _uiState.value.dnsState, forceClearExternal = true)
        val liveDns = if (ShizukuAccess.status() == ShizukuStatus.READY) {
            FirewallClient.readPrivateDnsState(app)
        } else {
            _uiState.value.dnsState
        }
        _uiState.update { it.copy(dnsState = liveDns, autoDnsMonitor = mon) }
        ToggleOutcome(mon.running && mon.listenerRegistered, if (mon.running) "resumed" else mon.lastError)
    }

    private suspend fun syncAutoDnsDaemonLocked(
        app: Context,
        store: FirewallStoreState,
        liveDns: PrivateDnsStateSnapshot,
        forceClearExternal: Boolean,
    ): AutoDnsMonitorState {
        if (!store.autoDnsConfig.enabled) {
            return AutoDnsMonitorState(running = false, backend = AutoDnsMonitorState.BACKEND_IDLE)
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return AutoDnsMonitorState(
                running = false,
                backend = AutoDnsMonitorState.BACKEND_SHIZUKU_MISSING,
                lastError = "shizuku_not_ready",
                updatedAtMs = System.currentTimeMillis(),
            )
        }
        if (!forceClearExternal) {
            val current = AutoDnsGuardClient.readStatus(app)
            if (current.pausedByExternalChange) {
                return current
            }
        }
        val bgSpec = AutoDnsPolicy.resolveBackgroundDns(
            autoConfig = store.autoDnsConfig,
            dnsJournal = store.dnsJournal,
            fallbackCurrentMode = liveDns.mode,
            fallbackCurrentSpecifier = liveDns.specifier,
        )
        return AutoDnsGuardClient.configureAndStart(
            context = app,
            config = store.autoDnsConfig,
            backgroundSpec = bgSpec,
            clearExternalPause = forceClearExternal,
        )
    }

    // -------------------------------------------------------------------------
    // Compact 12-Line Diagnostics (Base BugReport.kt limit)
    // -------------------------------------------------------------------------

    fun collectDiagnostics(context: Context): List<String> {
        val state = _uiState.value
        val p = state.probe
        val s = state.store
        val d = state.dnsState
        val dj = s.dnsJournal
        val secureFolderUsers = p.users.filter { it.badge == UserProfileBadge.SECURE_FOLDER }.map { it.userId }
        val nextExpiry = s.tempBlocks.values.minOfOrNull { it.expiresAtWallMs } ?: 0L
        val rc = s.routineConfig
        val ownedAllUids = FirewallSafetyPolicy.allOwnedUids(s.ownedRules)
        val nonOwnedSample = buildList {
            for (u in p.unverifiedBlockedUids.sorted().take(4)) add("unv:${u}@u${FirewallSafetyPolicy.userIdOf(u)}")
            for (u in p.foreignBlockedUids.sorted().take(4)) add("ext:${u}@u${FirewallSafetyPolicy.userIdOf(u)}")
        }.joinToString(",").ifBlank { "none" }
        val dnsRedacted = PrivateDnsPolicy.redactForDiagnostics(d.mode, d.specifier)
        val dnsEnabledShortcuts = rc.dnsShortcuts.count { it.enabled }
        val dnsSummary = "$dnsRedacted:${d.verificationState.name}:lp=${d.activeNetworkPrivateDns}:own=${dj.owned}:leases=${dj.ownerStack.size}:pend=${dj.pendingRestore}:ext=${dj.externalConflictDetected}:sc=$dnsEnabledShortcuts"
        val autoDnsSummary = AutoDnsPolicy.redactForDiagnostics(s.autoDnsConfig, state.autoDnsMonitor)
        val lastErr = s.events.firstOrNull {
            it.result != "VERIFIED" && it.result != "JOURNALED" && it.result != "CLEARED_ON_REBOOT" && it.result != "OK" && it.result != "VERIFIED_ACTIVE"
        }?.let { "${it.action}:${it.packageName}:${it.result}(${it.detail})" }
            ?: state.lastMessage.ifBlank { "none" }
        val recent = s.events.take(5).joinToString("; ") { "${it.action}:${it.packageName}:${it.result}" }.ifBlank { "none" }

        return listOf(
            "fw.supportState=${p.supportState.name}; sdk=${p.androidSdk}; oneUi=${p.oneUiPlatform}; detail=${p.detail}",
            "fw.shizuku=${ShizukuAccess.status().name}; shellUid=${p.shellUid}; bind=${FirewallClient.lastBindDiagnostic()}; cmApi=${p.hasConnectivityManagerSetUidFirewallRule}",
            "fw.chain3Enabled=${p.chain3Enabled}; initial=${s.initialChain3Enabled}; activated=${s.moduleActivatedChain3}; bootReset=${state.bootResetDetected}",
            "fw.chain3Raw=${p.rawChain3Output.replace("\n", " ").take(180)}; exitCode=${p.chain3ExitCode}",
            "fw.commands=${p.help.matchedCommands.joinToString(",")}; userFlag=${p.help.supportsUserFlag}",
            "fw.bpfReadable=${p.trafficController.readable}; fmt=${p.trafficController.formatLabel}; entries=${p.trafficController.totalOwnerEntries}; blocked=${p.trafficController.blockedUids.size}; ownedUids=${ownedAllUids.size}; unv=${p.unverifiedBlockedUids.size}; foreign=${p.foreignBlockedUids.size}; tcExit=${p.tcExitCode}",
            "fw.profile=${s.activeProfile?.name ?: "default"}; count=${s.profiles.size}; paused=${s.pausedByRoutine}; manual=${s.manualBlockedUids.size}; temp=${s.tempBlocks.size}; pendingRestore=${state.pendingTempRestoreCount}",
            "fw.timerActive=${tickerJob?.isActive == true}; nextExpiryWall=$nextExpiry; users=${p.users.joinToString(",") { "${it.userId}:${it.badge.name}" }.ifBlank { "none" }}; sf=${secureFolderUsers.joinToString(",").ifBlank { "none" }}",
            "fw.routines=enabled=${rc.enabled}; avail=${state.shortcutAvailable}; pub=${state.shortcutStatus.publishedCount}; trunc=${state.shortcutStatus.truncatedCount}; fwAllow=${rc.allowFirewallShortcut}; profOff=${rc.disabledProfileIds.size}; fwActive=${s.firewallRoutineActive}; stack=${s.activeProfileRoutineStack.size}; pend=${s.routinePendingReconcile}; last=${rc.lastActionSummary.ifBlank { "none" }}",
            "fw.ownedRules=${s.ownedRules.size}; journalV=${s.schemaVersion}; nonOwned=[$nonOwnedSample]; corrupt=${s.corrupted}; apps=${state.apps.size}; uiBlocked=${state.blockedCount}; uiUnv=${state.unverifiedCount}; dns=$dnsSummary; autoDns=$autoDnsSummary",
            "fw.lastError=${lastErr.replace("\n", " ").take(260)}",
            "fw.recentEvents=${recent.replace("\n", " ").take(260)}",
        )
    }

    fun recentActivityLogs(): List<String> =
        _uiState.value.store.events.take(20).map { ev ->
            val target = if (ev.packageName.isNotEmpty()) " ${ev.packageName}" else ""
            val detail = if (ev.detail.isNotEmpty()) " (${ev.detail})" else ""
            "[${ev.action}]$target -> ${ev.result}$detail"
        }

    // -------------------------------------------------------------------------
    // Internal Mutation Helpers (Write-Ahead Journal + Strict Verification)
    // -------------------------------------------------------------------------

    private suspend fun applySingleUidBlockLocked(
        app: Context,
        preApp: FirewallAppEntry,
        preProbe: FirewallProbeResult,
        initialStore: FirewallStoreState,
        needsEnableChain3: Boolean,
        liveTc: TrafficControllerSnapshot = preProbe.trafficController,
    ): MutationOutcome {
        var store = initialStore
        val useUserFlag = preProbe.help.supportsUserFlag && preApp.userId != 0
        val guardFailure = FirewallRuleEngine.checkPackageMutationGuard(
            primaryUid = preApp.uid,
            appId = preApp.appId,
            wantBlocked = true,
            useUserFlag = useUserFlag,
            trafficController = liveTc,
            ownedRules = store.ownedRules,
        )
        if (guardFailure != null) {
            store = store.withEvent(
                FirewallAuditEvent(System.currentTimeMillis(), "BLOCK_REFUSED", preApp.packageName, preApp.uid, "DENIED", guardFailure),
            )
            FirewallStore.save(app, store)
            return MutationOutcome(false, store, guardFailure, liveTc)
        }
        val initialPkgState = FirewallClient.readPackageFirewallState(
            app, preApp.packageName, preApp.userId, preApp.uid, useUserFlag,
        )
        val initialPkgEnabled = initialPkgState?.afterPkgEnabled ?: true
        val initialChain3 = preProbe.chain3Enabled ?: false
        val journalBeforeAction = store
        val nowMs = System.currentTimeMillis()

        // Write-ahead recovery journal BEFORE mutating any system rule.
        val existingRule = store.ownedRules[preApp.uid]
        val pendingRule = OwnedRule(
            uid = preApp.uid,
            userId = preApp.userId,
            packageName = preApp.packageName,
            label = preApp.label,
            initialEnabled = existingRule?.initialEnabled ?: initialPkgEnabled,
            appliedAtMs = nowMs,
            verified = false,
            affectedUids = existingRule?.allOwnedUids ?: setOf(preApp.uid),
            sourceAppId = preApp.appId,
        )
        val walStore = store.copy(
            bootId = preProbe.bootId.ifBlank { store.bootId },
            initialChain3Enabled = store.initialChain3Enabled ?: initialChain3,
            moduleActivatedChain3 = store.moduleActivatedChain3 || needsEnableChain3,
            ownedRules = store.ownedRules + (preApp.uid to pendingRule),
        ).withEvent(
            FirewallAuditEvent(nowMs, "BLOCK_PENDING", preApp.packageName, preApp.uid, "JOURNALED", "enable_chain3=$needsEnableChain3"),
        )
        if (FirewallStore.save(app, walStore).isFailure) {
            return MutationOutcome(false, store, "journal_write_failed", liveTc)
        }
        store = walStore

        var activatedChain3Now = false
        if (needsEnableChain3) {
            val enableReply = FirewallClient.setChain3Enabled(app, true)
            if (enableReply == null || enableReply.exitCode != 0 || enableReply.afterChain3 != true) {
                val detail = "chain3_enable_failed:${enableReply?.output ?: "no_reply"}"
                store = if (enableReply?.afterChain3 == false && preApp.uid !in journalBeforeAction.ownedRules) {
                    journalBeforeAction
                } else {
                    store
                }.withEvent(FirewallAuditEvent(System.currentTimeMillis(), "ENABLE_CHAIN3", preApp.packageName, preApp.uid, "FAILED", detail))
                FirewallStore.save(app, store)
                val nextTc = enableReply?.afterTc?.takeIf { it.readable } ?: liveTc
                return MutationOutcome(false, store, detail, nextTc)
            }
            activatedChain3Now = true
        }

        val reply = FirewallClient.setPackageNetworkingEnabled(
            app, preApp.packageName, preApp.userId, preApp.uid, enabled = false, useUserFlag = useUserFlag,
        )
        if (reply == null) {
            if (activatedChain3Now && journalBeforeAction.ownedRules.isEmpty()) {
                val rb = FirewallClient.setChain3Enabled(app, false)
                if (rb != null && rb.afterChain3 == false) {
                    store = journalBeforeAction
                    FirewallStore.save(app, store)
                }
            }
            return MutationOutcome(false, store, "service_unavailable", liveTc)
        }
        val latestTc = if (reply.afterTc.readable) reply.afterTc else liveTc

        val verify = FirewallRuleEngine.verifyEffectiveState(
            uid = preApp.uid,
            chain3Enabled = reply.afterChain3,
            packageNetworkingEnabled = reply.afterPkgEnabled,
            trafficController = reply.afterTc,
        )
        if (!verify.verified || verify.state != NetworkAccessState.BLOCKED) {
            var rollbackClean = false
            var rollbackTc = latestTc
            if (activatedChain3Now && journalBeforeAction.ownedRules.isEmpty()) {
                val rb = FirewallClient.setChain3Enabled(app, false)
                rollbackClean = rb != null && rb.afterChain3 == false && preApp.uid !in rb.afterTc.blockedUids
                if (rb != null && rb.afterTc.readable) rollbackTc = rb.afterTc
            }
            val base = if (rollbackClean && preApp.uid !in journalBeforeAction.ownedRules) journalBeforeAction else store
            store = base.withEvent(
                FirewallAuditEvent(System.currentTimeMillis(), "BLOCK", preApp.packageName, preApp.uid, "UNVERIFIED", verify.detail),
            )
            FirewallStore.save(app, store)
            return MutationOutcome(false, store, "verification_failed:${verify.detail}", rollbackTc)
        }

        // Compare readable before/after BPF maps to capture ONLY newly added sibling UIDs with the exact same appId.
        val diffOwnership = FirewallSafetyPolicy.extractProvenAffectedUids(
            primaryUid = preApp.uid,
            primaryAppId = preApp.appId,
            beforeTc = reply.beforeTc,
            afterTc = reply.afterTc,
        )
        val mergedAffected = (existingRule?.allOwnedUids.orEmpty() + diffOwnership.provenUids + preApp.uid)
            .filterTo(LinkedHashSet()) { it in reply.afterTc.blockedUids && FirewallSafetyPolicy.appIdOf(it) == preApp.appId }
        val extraAudit = buildString {
            if (mergedAffected.size > 1) {
                val users = mergedAffected.map { FirewallSafetyPolicy.userIdOf(it) }.sorted().joinToString("+")
                append("users=").append(users)
            }
            if (diffOwnership.unexpectedOtherAppIdUids.isNotEmpty()) {
                if (isNotEmpty()) append(',')
                append("unexpected_uids=").append(diffOwnership.unexpectedOtherAppIdUids.size)
            }
        }
        store = FirewallRuleEngine.recordRuleApplied(
            store = store,
            bootId = preProbe.bootId,
            initialChain3BeforeAction = initialChain3,
            moduleJustActivatedChain3 = activatedChain3Now,
            app = preApp,
            initialPackageEnabled = initialPkgEnabled,
            nowMs = System.currentTimeMillis(),
            affectedUids = mergedAffected,
            extraDetail = extraAudit,
        )
        if (diffOwnership.unexpectedOtherAppIdUids.isNotEmpty()) {
            store = store.withEvent(
                FirewallAuditEvent(
                    System.currentTimeMillis(),
                    "UNEXPECTED_BPF_ADD",
                    preApp.packageName,
                    preApp.uid,
                    "UNVERIFIED",
                    "count=${diffOwnership.unexpectedOtherAppIdUids.size}",
                ),
            )
        }
        FirewallStore.save(app, store)
        return MutationOutcome(true, store, verify.detail, latestTc)
    }

    private suspend fun applySingleUidUnblockLocked(
        app: Context,
        preApp: FirewallAppEntry,
        preProbe: FirewallProbeResult,
        initialStore: FirewallStoreState,
        liveTc: TrafficControllerSnapshot = preProbe.trafficController,
    ): MutationOutcome {
        var store = initialStore
        val existingRule = store.ownedRules[preApp.uid]
        val ownedSet = existingRule?.allOwnedUids ?: setOf(preApp.uid)
        val useUserFlag = preProbe.help.supportsUserFlag && preApp.userId != 0
        val guardFailure = FirewallRuleEngine.checkPackageMutationGuard(
            primaryUid = preApp.uid,
            appId = preApp.appId,
            wantBlocked = false,
            useUserFlag = useUserFlag,
            trafficController = liveTc,
            ownedRules = store.ownedRules,
        )
        if (guardFailure != null) {
            store = store.withEvent(
                FirewallAuditEvent(System.currentTimeMillis(), "ALLOW_REFUSED", preApp.packageName, preApp.uid, "DENIED", guardFailure),
            )
            FirewallStore.save(app, store)
            return MutationOutcome(false, store, guardFailure, liveTc)
        }
        val reply = FirewallClient.setPackageNetworkingEnabled(
            app, preApp.packageName, preApp.userId, preApp.uid, enabled = true, useUserFlag = useUserFlag,
        ) ?: return MutationOutcome(false, store, "service_unavailable", liveTc)
        val latestTc = if (reply.afterTc.readable) reply.afterTc else liveTc

        val verify = FirewallRuleEngine.verifyEffectiveState(
            uid = preApp.uid,
            chain3Enabled = reply.afterChain3,
            packageNetworkingEnabled = reply.afterPkgEnabled,
            trafficController = reply.afterTc,
        )
        if (!verify.verified || verify.state != NetworkAccessState.ALLOWED) {
            store = store.withEvent(
                FirewallAuditEvent(System.currentTimeMillis(), "ALLOW", preApp.packageName, preApp.uid, "UNVERIFIED", verify.detail),
            )
            FirewallStore.save(app, store)
            return MutationOutcome(false, store, "verification_failed:${verify.detail}", latestTc)
        }
        val stillBlockedOwned = ownedSet.intersect(reply.afterTc.blockedUids)
        if (stillBlockedOwned.isNotEmpty() && existingRule != null) {
            val detail = "sibling_still_blocked:${stillBlockedOwned.map { "${it}@u${FirewallSafetyPolicy.userIdOf(it)}" }.joinToString(",")}"
            store = FirewallRuleEngine.recordRulePartialRemaining(
                store = store,
                rule = existingRule,
                remainingBlockedUids = stillBlockedOwned,
                nowMs = System.currentTimeMillis(),
                detail = detail,
            )
            FirewallStore.save(app, store)
            return MutationOutcome(false, store, detail, latestTc)
        }
        val allOwnedNow = FirewallSafetyPolicy.allOwnedUids(store.ownedRules)
        val unexpectedRemoved = if (reply.beforeTc.readable && reply.afterTc.readable) {
            (reply.beforeTc.blockedUids - reply.afterTc.blockedUids).count { it !in allOwnedNow }
        } else {
            0
        }
        store = FirewallRuleEngine.recordRuleRemoved(
            store = store,
            uid = preApp.uid,
            packageName = preApp.packageName,
            nowMs = System.currentTimeMillis(),
            detail = "uids=${ownedSet.size}",
        )
        if (unexpectedRemoved > 0) {
            store = store.withEvent(
                FirewallAuditEvent(
                    System.currentTimeMillis(),
                    "UNEXPECTED_BPF_REMOVE",
                    preApp.packageName,
                    preApp.uid,
                    "UNVERIFIED",
                    "count=$unexpectedRemoved",
                ),
            )
        }
        FirewallStore.save(app, store)
        return MutationOutcome(true, store, verify.detail, latestTc)
    }

    private suspend fun maybeDisableChain3IfEmptyLocked(
        app: Context,
        initialStore: FirewallStoreState,
        bpfBlockedUids: Set<Int>,
        nowMs: Long,
    ): FirewallStoreState {
        var store = initialStore
        if (store.ownedRules.isNotEmpty()) return store
        val restorePlan = FirewallRuleEngine.planRestoreAll(store, bpfBlockedUids)
        if (restorePlan.disableChain3AfterRestore) {
            val disableReply = FirewallClient.setChain3Enabled(app, false)
            if (disableReply != null && disableReply.afterChain3 == false) {
                store = store.copy(
                    moduleActivatedChain3 = false,
                    initialChain3Enabled = null,
                    bootId = "",
                ).withEvent(
                    FirewallAuditEvent(nowMs, "DISABLE_CHAIN3", "", -1, "VERIFIED", "no_owned_rules_remaining"),
                )
            }
        } else if (store.moduleActivatedChain3) {
            store = store.withEvent(
                FirewallAuditEvent(nowMs, "RESTORE_CHAIN3_SKIPPED", "", -1, "SAFE_KEEP", restorePlan.skipDisableReason),
            )
        }
        return store
    }

    private fun updateUiAfterMutation(
        app: Context,
        postProbe: FirewallProbeResult,
        store: FirewallStoreState,
        nowElapsed: Long,
        nowWall: Long,
        targetPkg: String,
        targetError: String,
    ) {
        _uiState.update {
            it.copy(
                probe = postProbe,
                store = store,
                bootResetDetected = false,
                nowElapsedMs = nowElapsed,
                apps = it.apps.map { entry ->
                    val updated = recomputeAppState(entry, postProbe, store, app.packageName, nowElapsed, nowWall)
                    if (entry.packageName == targetPkg) updated.copy(lastError = targetError, lastVerifiedAtMs = nowWall)
                    else updated
                }.sortedWith(appComparator()),
            )
        }
    }

    private fun registerRecoveryProvider() {
        if (!recoveryRegistered.compareAndSet(false, true)) return
        CoreServices.recovery().register(object : RecoveryRegistry.Provider {
            override fun moduleId(): String = MODULE_ID

            override fun inspect(context: Any?): List<RecoveryRegistry.Item> {
                val ctx = context as? Context ?: return emptyList()
                val store = FirewallStore.load(ctx)
                if (store.corrupted) {
                    return listOf(
                        RecoveryRegistry.Item(
                            "firewall.journal_corrupted", MODULE_ID, "Firewall recovery journal",
                            "Recovery journal cannot be parsed", true, false, true,
                            "Open Internet Firewall and inspect diagnostics before removing.",
                        ),
                    )
                }
                if (store.ownedRules.isEmpty() && !store.moduleActivatedChain3) return emptyList()
                val canRecover = ShizukuAccess.status() == ShizukuStatus.READY
                return listOf(
                    RecoveryRegistry.Item(
                        "firewall.active_rules", MODULE_ID, "Firewall active rules (${store.ownedRules.size})",
                        "Active module-owned chain3 rules require restoration", true, canRecover, false,
                        "Start Shizuku and tap Restore All Rules in Internet Firewall.",
                    ),
                )
            }

            override fun recover(context: Any?): String {
                val ctx = context as? Context ?: throw IllegalStateException("Missing context")
                val outcome = runBlocking { restoreAllOwnedRules(ctx) }
                if (!outcome.success) throw IllegalStateException(outcome.message)
                return outcome.message
            }

            override fun canRecoverOnPackageChange(): Boolean = true
        })
    }

    private suspend fun runProbeLocked(app: Context, store: FirewallStoreState): FirewallProbeResult {
        val reply = FirewallClient.probeFirewall(app)
        if (!reply.ok || reply.json == null) {
            return FirewallProbeResult(
                supportState = FirewallSupportState.SERVICE_BIND_FAILED,
                detail = reply.error,
                probedAtMs = System.currentTimeMillis(),
            )
        }
        val j = reply.json
        val help = HelpCapabilities(
            hasGetChain3 = j.optBoolean("hasGetChain3", false),
            hasSetChain3 = j.optBoolean("hasSetChain3", false),
            hasGetPackageNetworking = j.optBoolean("hasGetPackageNetworking", false),
            hasSetPackageNetworking = j.optBoolean("hasSetPackageNetworking", false),
            supportsUserFlag = j.optBoolean("supportsUserFlag", false),
            matchedCommands = parseStringList(j.optJSONArray("matchedCommands")),
            excerpt = j.optString("helpExcerpt", ""),
        )
        val chain3 = if (!j.has("chain3Enabled") || j.isNull("chain3Enabled")) null else j.optBoolean("chain3Enabled")
        val tcBlocked = parseIntSet(j.optJSONArray("tcBlockedUids"))
        val tc = TrafficControllerSnapshot(
            readable = j.optBoolean("tcReadable", false),
            hasUidOwnerMap = j.optBoolean("tcHasUidOwnerMap", false),
            chain3FlagEnabled = if (!j.has("tcChain3Flag") || j.isNull("tcChain3Flag")) null else j.optBoolean("tcChain3Flag"),
            blockedUids = tcBlocked,
            formatLabel = j.optString("tcFormat", "unreadable"),
            totalOwnerEntries = j.optInt("tcTotalEntries", 0),
            summary = j.optString("tcSummary", ""),
        )
        val users = parseUsersArray(j.optJSONArray("users"))
        val shellUid = j.optInt("shellUid", -1)
        val classification = FirewallSafetyPolicy.classifyBlockedUids(tc.blockedUids, store.ownedRules)
        val supportState = FirewallSafetyPolicy.classifySupportState(
            shellUid = shellUid,
            help = help,
            chain3Enabled = chain3,
            trafficController = tc,
            ownedRules = store.ownedRules,
            corruptedJournal = store.corrupted,
        )
        return FirewallProbeResult(
            supportState = supportState,
            androidSdk = j.optInt("androidSdk", 0),
            oneUiPlatform = j.optInt("oneUiPlatform", 0),
            shellUid = shellUid,
            bootId = j.optString("bootId", ""),
            help = help,
            hasConnectivityManagerSetUidFirewallRule = j.optBoolean("hasConnectivityManagerSetUidFirewallRule", false),
            chain3Enabled = chain3,
            trafficController = tc,
            users = users,
            foreignBlockedUids = classification.foreignUids,
            unverifiedBlockedUids = classification.unverifiedUids,
            rawChain3Output = j.optString("chain3Raw", ""),
            chain3ExitCode = j.optInt("chain3ExitCode", -1),
            tcExitCode = j.optInt("tcExitCode", -1),
            detail = "cmds=${help.matchedCommands.size},tc=${tc.formatLabel},unv=${classification.unverifiedUids.size},foreign=${classification.foreignUids.size}",
            probedAtMs = System.currentTimeMillis(),
        )
    }

    private fun parseApps(
        json: JSONObject,
        probe: FirewallProbeResult,
        store: FirewallStoreState,
        selfPkg: String,
        nowElapsed: Long,
        nowWall: Long,
    ): List<FirewallAppEntry> {
        val arr = json.optJSONArray("apps") ?: return emptyList()
        val result = ArrayList<FirewallAppEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pkg = o.optString("packageName", "").trim()
            if (!FirewallCommandParser.isValidPackageName(pkg)) continue
            val uid = o.optInt("uid", -1)
            val userId = o.optInt("userId", FirewallSafetyPolicy.userIdOf(uid))
            val badgeName = o.optString("userBadge", UserProfileBadge.PRIMARY.name)
            val badge = UserProfileBadge.entries.firstOrNull { it.name == badgeName } ?: UserProfileBadge.PRIMARY
            val rawEntry = FirewallAppEntry(
                packageName = pkg,
                label = o.optString("label", pkg).ifBlank { pkg },
                uid = uid,
                userId = userId,
                appId = o.optInt("appId", FirewallSafetyPolicy.appIdOf(uid)),
                userBadge = badge,
                userLabel = o.optString("userLabel", ""),
                isSystemApp = o.optBoolean("isSystemApp", false),
                isPersistent = o.optBoolean("isPersistent", false),
                holdsInternetPermission = o.optBoolean("holdsInternetPermission", true),
                sharedUidPackages = parseStringList(o.optJSONArray("sharedUidPackages")),
                installedUserIds = parseIntList(o.optJSONArray("installedUserIds")),
                allUserUids = parseIntList(o.optJSONArray("allUserUids")),
            )
            result.add(recomputeAppState(rawEntry, probe, store, selfPkg, nowElapsed, nowWall))
        }
        return result.sortedWith(appComparator())
    }

    private fun recomputeAppState(
        entry: FirewallAppEntry,
        probe: FirewallProbeResult,
        store: FirewallStoreState,
        selfPkg: String,
        nowElapsed: Long,
        nowWall: Long,
    ): FirewallAppEntry {
        val managed = entry.uid in store.ownedRules.keys
        val foreign = entry.uid in probe.nonOwnedBlockedUids
        val protection = FirewallSafetyPolicy.evaluateProtection(
            packageName = entry.packageName,
            uid = entry.uid,
            userId = entry.userId,
            isPersistent = entry.isPersistent,
            holdsInternetPermission = entry.holdsInternetPermission,
            sharedUidPackages = entry.sharedUidPackages,
            installedUserIds = entry.installedUserIds,
            supportsUserFlag = probe.help.supportsUserFlag,
            isForeignRule = foreign,
            selfPackage = selfPkg,
        )
        val netState = FirewallRuleEngine.deriveDisplayState(
            uid = entry.uid,
            chain3Enabled = probe.chain3Enabled,
            trafficController = probe.trafficController,
        )
        val tempRule = store.tempBlocks[entry.uid]
        val remaining = tempRule?.let {
            FirewallRulePolicy.remainingMs(it, probe.bootId.ifBlank { store.bootId }, nowElapsed, nowWall)
        }
        val sources = FirewallRulePolicy.sourcesForUid(entry.uid, entry.packageName, store, foreign)
        return entry.copy(
            protectionReason = protection,
            networkState = netState,
            managedByModule = managed,
            foreignRule = foreign,
            sources = sources,
            tempBlockRemainingMs = remaining,
            tempBlockPendingRestore = tempRule?.pendingRestore == true,
        )
    }

    private fun appComparator(): Comparator<FirewallAppEntry> =
        compareByDescending<FirewallAppEntry> { it.networkState == NetworkAccessState.BLOCKED }
            .thenBy { it.isProtected }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label }

    private fun finishWithMessage(success: Boolean, detail: String): ToggleOutcome {
        _uiState.update { it.copy(lastMessage = detail) }
        return ToggleOutcome(success, detail)
    }

    private fun mapShizukuState(status: ShizukuStatus): FirewallSupportState = when (status) {
        ShizukuStatus.DISCONNECTED -> FirewallSupportState.SHIZUKU_DISCONNECTED
        ShizukuStatus.PERMISSION_NEEDED -> FirewallSupportState.SHIZUKU_PERMISSION_NEEDED
        ShizukuStatus.UNSUPPORTED_VERSION -> FirewallSupportState.SHIZUKU_UNSUPPORTED_VERSION
        ShizukuStatus.UNSUPPORTED_UID -> FirewallSupportState.SHIZUKU_UNSUPPORTED_UID
        ShizukuStatus.UNAVAILABLE -> FirewallSupportState.SHIZUKU_UNAVAILABLE
        ShizukuStatus.READY -> FirewallSupportState.PROBING
    }

    private fun newToken(): String = UUID.randomUUID().toString().replace("-", "")

    private fun parseStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) add(s)
            }
        }
    }

    private fun parseIntList(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) add(arr.optInt(i))
        }
    }

    private fun parseIntSet(arr: JSONArray?): Set<Int> {
        if (arr == null) return emptySet()
        val set = LinkedHashSet<Int>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optInt(i, -1)
            if (v >= 0) set.add(v)
        }
        return set
    }

    private fun parseUsersArray(arr: JSONArray?): List<AndroidUserInfo> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val badgeName = o.optString("badge", UserProfileBadge.PRIMARY.name)
                val badge = UserProfileBadge.entries.firstOrNull { it.name == badgeName }
                    ?: UserProfileBadge.CLONE_OR_SECONDARY
                add(
                    AndroidUserInfo(
                        userId = o.optInt("userId", 0),
                        name = o.optString("name", ""),
                        flagsHex = o.optString("flagsHex", ""),
                        badge = badge,
                    ),
                )
            }
        }
    }
}
