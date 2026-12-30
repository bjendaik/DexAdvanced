package com.dexadvanced.workspace

import android.content.Context
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

data class WorkspaceUiState(
    val store: WorkspaceStoreState = WorkspaceStoreState(),
    val draftProfile: WorkspaceProfile? = null,
    val liveDisplays: List<LiveDisplayInfo> = emptyList(),
    val installedCatalog: List<InstalledAppInfo> = emptyList(),
    val catalogComplete: Boolean = false,
    val loadingCatalog: Boolean = false,
    val appInstallStatuses: Map<String, AppInstallStatus> = emptyMap(),
    val capabilities: WorkspaceCapabilities = WorkspaceCapabilities(),
    val isLaunching: Boolean = false,
    val launchProgressIndex: Int = 0,
    val launchProgressTotal: Int = 0,
    val launchProgressApp: String = "",
    val lastLaunchReport: WorkspaceLaunchReport? = null,
) {
    val selectedProfile: WorkspaceProfile?
        get() = draftProfile ?: store.profiles.firstOrNull { it.id == store.selectedProfileId }

    val canCaptureCurrentLayout: Boolean
        get() = capabilities.shizukuConnected && capabilities.canReadTaskBounds
}

/**
 * Unidirectional state holder for Workspace Manager.
 * Persists profile CRUD & selection immediately, holds live edits for the selected profile,
 * and persists edited layout/apps/display on explicit Save Layout (and returns real success/failure).
 */
object WorkspaceController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(WorkspaceUiState())
    val uiState: StateFlow<WorkspaceUiState> = _uiState.asStateFlow()

    @Volatile private var initialized = false

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext ?: context
        if (!initialized) {
            val loaded = WorkspaceStore.load(app)
            val selected = loaded.profiles.firstOrNull { it.id == loaded.selectedProfileId }
            _uiState.update {
                it.copy(
                    store = loaded,
                    draftProfile = selected,
                )
            }
            initialized = true
        }
        refreshEnvironment(app)
    }

    fun refreshEnvironment(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch {
            val displays = WorkspaceLauncher.readLiveDisplays(app)
            val targetId = _uiState.value.selectedProfile?.let { profile ->
                WorkspaceDisplayResolver.resolveTargetDisplay(profile.targetDisplay, displays).display?.displayId
            } ?: -1
            val caps = if (ShizukuAccess.status() == ShizukuStatus.READY) {
                WorkspaceClient.probeCapabilities(app, targetId)
            } else {
                WorkspaceCapabilities()
            }
            _uiState.update { current ->
                current.copy(
                    liveDisplays = displays,
                    capabilities = caps,
                )
            }
            refreshInstalledCatalogInternal(app)
        }
    }

    fun refreshInstalledCatalog(context: Context) {
        val app = context.applicationContext ?: context
        scope.launch {
            refreshInstalledCatalogInternal(app)
        }
    }

    private suspend fun refreshInstalledCatalogInternal(app: Context) {
        _uiState.update { it.copy(loadingCatalog = true) }
        val result = WorkspaceAppCatalog.loadLaunchableApps(app)
        _uiState.update { current ->
            val activeApps = current.selectedProfile?.apps.orEmpty()
            val statuses = WorkspaceAppCatalog.checkInstallStatuses(
                apps = activeApps,
                installedCatalog = result.apps,
                catalogComplete = result.completeViaShizuku,
                context = app,
            )
            current.copy(
                installedCatalog = result.apps,
                catalogComplete = result.completeViaShizuku,
                loadingCatalog = false,
                appInstallStatuses = statuses,
            )
        }
    }

    private fun recomputeStatuses(app: Context, profile: WorkspaceProfile?) {
        val current = _uiState.value
        val statuses = if (profile == null) {
            emptyMap()
        } else {
            WorkspaceAppCatalog.checkInstallStatuses(
                apps = profile.apps,
                installedCatalog = current.installedCatalog,
                catalogComplete = current.catalogComplete,
                context = app,
            )
        }
        _uiState.update { it.copy(appInstallStatuses = statuses) }
    }

    fun selectProfile(context: Context, profileId: String) {
        val app = context.applicationContext ?: context
        val current = _uiState.value
        if (current.store.selectedProfileId == profileId && current.draftProfile?.id == profileId) return
        val nextStore = WorkspaceStore.selectProfile(current.store, profileId)
        val nextSelected = nextStore.profiles.firstOrNull { it.id == nextStore.selectedProfileId }
        WorkspaceStore.save(app, nextStore)
        _uiState.update {
            it.copy(
                store = nextStore,
                draftProfile = nextSelected,
            )
        }
        recomputeStatuses(app, nextSelected)
    }

    fun createProfile(context: Context, name: String, icon: WorkspaceIcon): Result<WorkspaceProfile> {
        val app = context.applicationContext ?: context
        return runCatching {
            val (nextStore, created) = WorkspaceStore.createProfile(_uiState.value.store, name, icon)
            WorkspaceStore.save(app, nextStore).getOrThrow()
            _uiState.update {
                it.copy(
                    store = nextStore,
                    draftProfile = created,
                    appInstallStatuses = emptyMap(),
                )
            }
            created
        }
    }

    fun updateProfileMetadata(context: Context, profileId: String, name: String, icon: WorkspaceIcon): Result<Unit> {
        val app = context.applicationContext ?: context
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("Blank profile name"))
        val current = _uiState.value
        val target = (current.draftProfile?.takeIf { it.id == profileId }
            ?: current.store.profiles.firstOrNull { it.id == profileId })
            ?: return Result.failure(IllegalStateException("Profile not found"))
        val updated = target.copy(name = trimmed, icon = icon)
        val nextStore = WorkspaceStore.updateProfile(current.store, updated)
        return WorkspaceStore.save(app, nextStore).onSuccess {
            _uiState.update {
                it.copy(
                    store = nextStore,
                    draftProfile = if (it.draftProfile?.id == profileId) updated else it.draftProfile,
                )
            }
        }
    }

    fun duplicateProfile(context: Context, sourceId: String, copyName: String): Result<WorkspaceProfile> {
        val app = context.applicationContext ?: context
        val current = _uiState.value
        // Persist any live edits of source into the duplicate cleanly without mutating un-saved source on disk.
        val sourceBase = if (current.draftProfile?.id == sourceId) {
            current.store.copy(
                profiles = current.store.profiles.map { if (it.id == sourceId) current.draftProfile else it },
            )
        } else {
            current.store
        }
        val dup = WorkspaceStore.duplicateProfile(sourceBase, sourceId, copyName)
            ?: return Result.failure(IllegalStateException("Profile not found"))
        val persistedStore = current.store.copy(
            selectedProfileId = dup.second.id,
            profiles = current.store.profiles + dup.second,
        )
        return WorkspaceStore.save(app, persistedStore).map {
            _uiState.update {
                it.copy(
                    store = persistedStore,
                    draftProfile = dup.second,
                )
            }
            recomputeStatuses(app, dup.second)
            dup.second
        }
    }

    fun deleteProfile(context: Context, profileId: String): Result<Unit> {
        val app = context.applicationContext ?: context
        val previousAutoLaunchId = _uiState.value.store.autoLaunchProfileId
        val nextStore = WorkspaceStore.deleteProfile(_uiState.value.store, profileId)
        val nextSelected = nextStore.profiles.firstOrNull { it.id == nextStore.selectedProfileId }
        return WorkspaceStore.save(app, nextStore).onSuccess {
            _uiState.update {
                it.copy(
                    store = nextStore,
                    draftProfile = nextSelected,
                )
            }
            if (previousAutoLaunchId == profileId) {
                WorkspaceAutoLaunchManager.onAutoLaunchSettingChanged(app, enabled = false)
            }
            recomputeStatuses(app, nextSelected)
        }
    }

    /**
     * Immediately persists exclusive auto-launch toggle without modifying or discarding
     * the currently edited draft profile or changing profile selection.
     */
    fun setAutoLaunchProfile(context: Context, profileId: String, enabled: Boolean): Result<Unit> {
        val app = context.applicationContext ?: context
        val nextStore = WorkspaceStore.setAutoLaunchProfile(_uiState.value.store, profileId, enabled)
        return WorkspaceStore.save(app, nextStore).onSuccess {
            _uiState.update { it.copy(store = nextStore) }
            WorkspaceAutoLaunchManager.onAutoLaunchSettingChanged(app, enabled = nextStore.autoLaunchProfileId != null)
        }
    }

    fun recordLaunchReport(report: WorkspaceLaunchReport) {
        _uiState.update { it.copy(lastLaunchReport = report) }
    }

    // --- Live draft editing (persisted explicitly on Save Layout) ---

    fun updateDraft(context: Context, transform: (WorkspaceProfile) -> WorkspaceProfile) {
        val app = context.applicationContext ?: context
        val currentDraft = _uiState.value.selectedProfile ?: return
        val nextDraft = transform(currentDraft)
        if (nextDraft == currentDraft) return
        _uiState.update { it.copy(draftProfile = nextDraft) }
        val currentKeys = currentDraft.apps.mapTo(HashSet(currentDraft.apps.size)) { it.componentKey }
        val nextKeys = nextDraft.apps.mapTo(HashSet(nextDraft.apps.size)) { it.componentKey }
        if (nextKeys != currentKeys) {
            recomputeStatuses(app, nextDraft)
        }
    }

    fun setTargetDisplay(context: Context, config: TargetDisplayConfig) {
        updateDraft(context) { it.copy(targetDisplay = config) }
    }

    fun setLayoutType(context: Context, nextLayout: WindowLayoutType) {
        updateDraft(context) { profile ->
            val updatedApps = if (nextLayout == WindowLayoutType.CUSTOM) {
                WorkspaceLayoutEngine.seedCustomBounds(profile.layoutType, profile.apps)
            } else {
                profile.apps
            }
            profile.copy(layoutType = nextLayout, apps = updatedApps)
        }
    }

    fun addApps(context: Context, additions: List<InstalledAppInfo>): Boolean {
        val current = _uiState.value.selectedProfile ?: return false
        val beforeCount = current.apps.size
        if (beforeCount >= MAX_APPS_PER_PROFILE) return false
        updateDraft(context) { WorkspaceStore.addAppsToProfile(it, additions) }
        val afterCount = _uiState.value.selectedProfile?.apps?.size ?: beforeCount
        return afterCount > beforeCount
    }

    fun removeApp(context: Context, componentKey: String) {
        updateDraft(context) { WorkspaceStore.removeAppFromProfile(it, componentKey) }
    }

    fun reorderApp(context: Context, fromIndex: Int, toIndex: Int) {
        updateDraft(context) { WorkspaceStore.reorderApp(it, fromIndex, toIndex) }
    }

    fun reorderAppsByKeys(context: Context, orderedKeys: List<String>) {
        updateDraft(context) { WorkspaceStore.reorderAppsByKeys(it, orderedKeys) }
    }

    fun assignAppToSlot(context: Context, slotIndex: Int, componentKey: String?) {
        updateDraft(context) { profile ->
            profile.copy(
                apps = WorkspaceLayoutEngine.assignAppToSlot(profile.layoutType, profile.apps, slotIndex, componentKey),
            )
        }
    }

    fun updateCustomBounds(context: Context, componentKey: String, bounds: NormalizedRect) {
        updateDraft(context) { profile ->
            profile.copy(
                apps = profile.apps.map { entry ->
                    if (entry.componentKey == componentKey) entry.copy(customBounds = bounds.clamped()) else entry
                },
            )
        }
    }

    fun saveCurrentLayout(context: Context): Result<Unit> {
        val app = context.applicationContext ?: context
        val draft = _uiState.value.selectedProfile
            ?: return Result.failure(IllegalStateException("No profile selected"))
        val previouslySavedCount = _uiState.value.store.profiles
            .firstOrNull { it.id == draft.id }
            ?.apps?.size ?: 0
        if (draft.apps.size > MAX_APPS_PER_PROFILE && draft.apps.size > previouslySavedCount) {
            return Result.failure(IllegalArgumentException("Profile exceeds MAX_APPS_PER_PROFILE"))
        }
        val nextStore = WorkspaceStore.updateProfile(_uiState.value.store, draft)
        return WorkspaceStore.save(app, nextStore).onSuccess {
            val savedProfile = nextStore.profiles.firstOrNull { it.id == draft.id } ?: draft
            _uiState.update {
                it.copy(
                    store = nextStore,
                    draftProfile = savedProfile,
                )
            }
        }
    }

    suspend fun launchCurrentProfile(context: Context): WorkspaceLauncher.LaunchExecutionResult {
        val app = context.applicationContext ?: context
        val profile = _uiState.value.selectedProfile
            ?: return WorkspaceLauncher.LaunchExecutionResult.Blocked(WorkspaceLauncher.LaunchPreflightResult.NoApps)

        _uiState.update {
            it.copy(
                isLaunching = true,
                launchProgressIndex = 0,
                launchProgressTotal = profile.apps.size,
                launchProgressApp = "",
            )
        }
        return try {
            val result = WorkspaceLauncher.launchProfile(app, profile) { index, total, label ->
                _uiState.update {
                    it.copy(
                        launchProgressIndex = index,
                        launchProgressTotal = total,
                        launchProgressApp = label,
                    )
                }
            }
            if (result is WorkspaceLauncher.LaunchExecutionResult.Completed) {
                _uiState.update { it.copy(lastLaunchReport = result.report) }
            }
            result
        } finally {
            _uiState.update { it.copy(isLaunching = false, launchProgressApp = "") }
        }
    }

    suspend fun captureCurrentLayoutIntoDraft(context: Context): WorkspaceLauncher.CaptureLayoutResult {
        val app = context.applicationContext ?: context
        val profile = _uiState.value.selectedProfile
            ?: return WorkspaceLauncher.CaptureLayoutResult.Unsupported
        val res = WorkspaceLauncher.captureCurrentLayout(app, profile.targetDisplay)
        if (res is WorkspaceLauncher.CaptureLayoutResult.Captured) {
            applyCapturedApps(app, res.apps)
        }
        return res
    }

    fun applyCapturedApps(context: Context, capturedApps: List<WorkspaceAppEntry>): Boolean {
        if (capturedApps.isEmpty() || capturedApps.size > MAX_APPS_PER_PROFILE) return false
        val app = context.applicationContext ?: context
        updateDraft(app) { current ->
            current.copy(
                layoutType = WindowLayoutType.CUSTOM,
                apps = capturedApps,
            )
        }
        return true
    }

    fun exportBackup(context: Context): JSONObject {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        return WorkspaceStore.encodeState(_uiState.value.store)
    }

    fun applyBackup(context: Context, data: JSONObject) {
        val app = context.applicationContext ?: context
        val restored = WorkspaceStore.decodeJson(data)
        WorkspaceStore.save(app, restored)
        val selected = restored.profiles.firstOrNull { it.id == restored.selectedProfileId }
        _uiState.update {
            it.copy(
                store = restored,
                draftProfile = selected,
            )
        }
        WorkspaceAutoLaunchManager.onAutoLaunchSettingChanged(app, enabled = restored.autoLaunchProfileId != null)
        recomputeStatuses(app, selected)
    }

    suspend fun teardownForPackageChange() {
        WorkspaceAutoLaunchManager.detach()
        WorkspaceClient.disconnect()
    }

    fun collectDiagnostics(context: Context): List<String> {
        val state = _uiState.value
        val caps = state.capabilities
        val report = state.lastLaunchReport
        return buildList {
            add("workspace.version=0.1.0-dev.12")
            add(
                "workspace.profiles=${state.store.profiles.size}," +
                    "selectedApps=${state.selectedProfile?.apps?.size ?: 0}," +
                    "autoLaunchSet=${state.store.autoLaunchProfileId != null}",
            )
            add("workspace.autoLaunch=${WorkspaceAutoLaunchManager.lastDiagnostic()}")
            add("workspace.displays=${state.liveDisplays.size},dexDisplays=${state.liveDisplays.count { it.kind.isDexCapable }}")
            add("workspace.bind=${WorkspaceClient.lastBindDiagnostic()}")
            add(
                "workspace.caps=shizuku=${caps.shizukuConnected},uid=${caps.shellUid},sdk=${caps.androidSdk}," +
                    "oneUi=${caps.oneUiPlatform},dex=${caps.dexSessionState}," +
                    "dumpsys=${caps.dumpsysActivitiesReadable},bounds=${caps.canReadTaskBounds}," +
                    "deskMove=${caps.canMoveTaskToDesk},desks=${caps.activeDeskCount},allDesks=${caps.allDeskCount}," +
                    "resizeBinder=${caps.canResizeTaskBinder},modeBinder=${caps.canSetWindowingModeBinder}," +
                    "insets=${caps.windowInsetsReadable},winFrame=${caps.canReadWindowFrames}," +
                    "winFocus=${caps.canReadFocusedWindow}",
            )
            if (caps.deskIdsSummary.isNotEmpty()) {
                add("workspace.deskIds=${caps.deskIdsSummary}")
            }
            if (report != null) {
                val summary = report.results.groupingBy { it.outcome.name }.eachCount()
                    .entries.joinToString(",") { "${it.key}:${it.value}" }
                add(
                    "workspace.lastLaunch=d${report.targetDisplayId},desk=${report.targetDeskId}," +
                        "ms=${report.durationMs},restored=${report.restoredTaskCount},fresh=${report.freshLaunchCount}," +
                        "reconcilePasses=${report.reconcilePasses}," +
                        "reconcileAdjusted=${report.reconcileAdjustedCount}," +
                        "reconcileStop=${report.reconcileStopReason.ifEmpty { "none" }}," +
                        "finalVerify=${report.finalVerificationStatus.ifEmpty { "none" }}," +
                        "aborted=${report.abortedReason.ifEmpty { "none" }},outcomes={$summary}",
                )
                val min = report.minimizeReport
                if (min != null) {
                    add(
                        "workspace.autoMinimize=d${min.displayId},status=${min.status}," +
                            "before=${min.visibleCount},after=${min.remainingVisibleCount}," +
                            "ok=${min.minimizedCount},fail=${min.failedCount},missing=${min.missingCount}," +
                            "minDesk=${min.minDeskCount},hidden=${min.hiddenCount},ms=${min.durationMs}",
                    )
                    add(
                        "workspace.autoMinimizeApi=used=${min.method.take(120)}," +
                            "avail=${min.availableApis.ifEmpty { "none" }.take(220)}",
                    )
                    add(
                        "workspace.autoMinimizeWm=cmds=${min.wmShellCommands.ifEmpty { "none" }.take(180)}," +
                            "reason=${min.failureReason.ifEmpty { "none" }.take(160)}",
                    )
                    if (min.detail.isNotEmpty()) {
                        add("workspace.autoMinimizeNote=${min.detail.take(200)}")
                    }
                }
                add(
                    "workspace.dualPass=launchPassCount=${report.launchPassCount}," +
                        "firstPassDurationMs=${report.firstPassDurationMs}," +
                        "secondPassDurationMs=${report.secondPassDurationMs}," +
                        "settleWaitMs=${report.warmPassSettleWaitMs}," +
                        "warmPassExecuted=${report.warmPassExecuted}," +
                        "warmPassActivatedTasks=${report.warmPassActivatedTasks}," +
                        "warmPassPlacedTasks=${report.warmPassPlacedTasks}," +
                        "warmPassFailedTasks=${report.warmPassFailedTasks}," +
                        "warmVerify=${report.warmPassVerificationStatus}",
                )
                add(
                    "workspace.deskInfo=target=${report.targetDeskId},source=${report.deskSource}," +
                        "count=${report.deskCountOnDisplay},ambiguous=${report.deskAmbiguous}," +
                        "winRead=${report.windowReadStatus}," +
                        "dispTrans=${report.displayTransitionActive?.toString() ?: "unknown"}",
                )
                add(
                    "workspace.focus=disp=${report.targetDisplayId}," +
                        "focused=${report.focusedComponent.ifEmpty { "none" }}",
                )
                report.results.take(MAX_APPS_PER_PROFILE).forEach { r ->
                    add(
                        "workspace.appTask=pkg=${r.app.packageName},comp=${r.app.className}," +
                            "actualComp=${r.actualComponent.ifEmpty { "none" }}," +
                            "outcome=${r.outcome.name},reason=${r.classificationReason.ifEmpty { "none" }}",
                    )
                    add(
                        "workspace.appIds=pkg=${r.app.packageName},taskBefore=${r.beforeTaskId},taskAfter=${r.taskId}," +
                            "rootBefore=${r.beforeRootTaskId},rootAfter=${r.actualRootTaskId}," +
                            "rootChg=${r.rootTaskChanges},rootHist=${r.rootTaskHistory.ifEmpty { "none" }}," +
                            "desk=${r.deskId},reused=${r.reusedExistingTask}," +
                            "taskIdChg=${r.taskIdChanges},compChg=${r.componentChanges}",
                    )
                    add(
                        "workspace.appDual=pkg=${r.app.packageName}," +
                            "p1T=${r.pass1TaskId}(r=${r.pass1RootTaskId},d=${r.pass1DisplayId})," +
                            "p1B=${r.pass1BeforeBounds?.toShortString() ?: "none"}->${r.pass1AfterBounds?.toShortString() ?: "none"}," +
                            "p2B=${r.pass2BeforeBounds?.toShortString() ?: "none"}->${r.pass2AfterBounds?.toShortString() ?: "none"}," +
                            "wAct=${r.warmPassActivated},wPlaced=${r.warmPassPlaced},wRes=${r.warmPassResult}",
                    )
                    add(
                        "workspace.appWin=pkg=${r.app.packageName},disp=${r.actualDisplayId}," +
                            "modeReq=${r.requestedWindowingMode.ifEmpty { "unknown" }}," +
                            "modeAct=${r.actualWindowingMode.ifEmpty { "unknown" }}," +
                            "focus=${r.windowFocused?.toString() ?: "unknown"}," +
                            "frameStatus=${r.windowFrameStatus}," +
                            "winTrans=${r.windowTransitionActive?.toString() ?: "unknown"}",
                    )
                    add(
                        "workspace.appBounds=pkg=${r.app.packageName}," +
                            "req=${r.requestedBounds?.toShortString() ?: "none"}," +
                            "act=${r.actualBounds?.toShortString() ?: "none"}," +
                            "winFrame=${r.windowFrame?.toShortString() ?: "none"}," +
                            "hist=${r.boundsHistory.ifEmpty { "none" }}",
                    )
                    add(
                        "workspace.appSync=pkg=${r.app.packageName}," +
                            "act=${r.activationMethod.ifEmpty { "none" }}(${r.activationCount})," +
                            "resize=${r.resizeMethod.ifEmpty { "none" }},methods=${r.resizeMethods.ifEmpty { "none" }}," +
                            "fb=${r.fallbackResult.ifEmpty { "none" }},waitMs=${r.stabilizeWaitMs}," +
                            "postStable=${r.postPlacementStable}," +
                            "reconcile=${r.reconcileResult.ifEmpty { "none" }}," +
                            "finalVerify=${r.finalVerificationStatus.ifEmpty { "none" }}",
                    )
                    val resetsLine = "reset=${r.stabilityResetReasons.ifEmpty { "none" }}," +
                        "postReset=${r.postPlacementResetReasons.ifEmpty { "none" }}"
                    add("workspace.appReset=pkg=${r.app.packageName},$resetsLine")
                    if (r.detail.isNotBlank()) {
                        add("workspace.appNote=pkg=${r.app.packageName},note=${r.detail.take(260)}")
                    }
                }
            }
        }
    }
}
