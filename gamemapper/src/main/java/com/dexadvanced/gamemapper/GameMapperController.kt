package com.dexadvanced.gamemapper

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.dexadvanced.shizuku.CorePlatform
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Central state coordinator for Game Mapper.
 * Owns profile persistence, installed app & real icon cache, capability probing, session lifecycle,
 * overlay HUD/editor synchronization, backup/restore, and TXT diagnostic reporting.
 */
object GameMapperController {

    data class UiState(
        val initialized: Boolean = false,
        val store: GameMapperStoreState = GameMapperStoreState(),
        val liveDisplays: List<LiveDisplayInfo> = emptyList(),
        val installedApps: List<InstalledGameApp> = emptyList(),
        val loadingApps: Boolean = false,
        val capabilities: GameMapperCapabilities = GameMapperCapabilities(),
        val session: SessionRuntimeSnapshot = SessionRuntimeSnapshot(),
        val editorOpen: Boolean = false,
        val shizukuStatus: ShizukuStatus = ShizukuStatus.DISCONNECTED,
        val overlayGranted: Boolean = false,
    ) {
        val selectedProfile: GameProfile? get() = store.selectedProfile
        val isSessionActive: Boolean get() = session.phase.isRunning
    }

    sealed interface ActionBlockedReason {
        data object NoProfile : ActionBlockedReason
        data object NoGameSelected : ActionBlockedReason
        data object ShizukuRequired : ActionBlockedReason
        data object OverlayRequired : ActionBlockedReason
        data object DisplayUnavailable : ActionBlockedReason
        data class InputUnavailable(val detail: String) : ActionBlockedReason
        data class StartFailed(val detail: String) : ActionBlockedReason
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    private val iconCache = ConcurrentHashMap<String, Bitmap>()
    private val iconVersionFlow = MutableStateFlow(0)
    val iconVersion: StateFlow<Int> = iconVersionFlow.asStateFlow()

    @Volatile private var storeInstance: GameMapperStore? = null
    @Volatile private var appContextRef: Context? = null
    @Volatile private var envDisplayListener: DisplayManager.DisplayListener? = null
    @Volatile private var envInputListener: InputManager.InputDeviceListener? = null
    private var debouncedRefreshJob: Job? = null
    @Volatile private var lastAutoCapsRefreshMs: Long = 0L

    private fun store(context: Context): GameMapperStore {
        storeInstance?.let { return it }
        val app = context.applicationContext ?: context
        val file = File(File(app.filesDir, "gamemapper"), "profiles.json")
        return GameMapperStore(file).also { storeInstance = it }
    }

    fun ensureInitialized(context: Context) {
        val app = context.applicationContext ?: context
        appContextRef = app

        GameMapperClient.setListeners(
            onSnapshot = { snap -> onRemoteSessionSnapshot(snap) },
            onDied = { onRemoteServiceDied() },
        )
        registerEnvironmentListeners(app)

        if (!_uiState.value.initialized) {
            val loaded = store(app).load()
            _uiState.update {
                it.copy(
                    initialized = true,
                    store = loaded,
                    shizukuStatus = ShizukuAccess.status(),
                    overlayGranted = Settings.canDrawOverlays(app),
                )
            }
        }
        refreshEnvironment(app)
    }

    private fun registerEnvironmentListeners(app: Context) {
        if (envDisplayListener == null) {
            val dm = app.getSystemService(DisplayManager::class.java)
            if (dm != null) {
                val dl = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                    override fun onDisplayRemoved(displayId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                    override fun onDisplayChanged(displayId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                }
                runCatching {
                    dm.registerDisplayListener(dl, mainHandler)
                    envDisplayListener = dl
                }
            }
        }
        if (envInputListener == null) {
            val im = app.getSystemService(InputManager::class.java)
            if (im != null) {
                val il = object : InputManager.InputDeviceListener {
                    override fun onInputDeviceAdded(deviceId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                    override fun onInputDeviceRemoved(deviceId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                    override fun onInputDeviceChanged(deviceId: Int) = scheduleDebouncedEnvironmentRefresh(app)
                }
                runCatching {
                    im.registerInputDeviceListener(il, mainHandler)
                    envInputListener = il
                }
            }
        }
    }

    private fun unregisterEnvironmentListeners(app: Context) {
        debouncedRefreshJob?.cancel()
        debouncedRefreshJob = null
        envDisplayListener?.let { dl ->
            runCatching { app.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(dl) }
            envDisplayListener = null
        }
        envInputListener?.let { il ->
            runCatching { app.getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(il) }
            envInputListener = null
        }
    }

    private fun scheduleDebouncedEnvironmentRefresh(app: Context) {
        debouncedRefreshJob?.cancel()
        debouncedRefreshJob = scope.launch {
            delay(300L)
            refreshEnvironment(app)
        }
    }

    fun refreshEnvironment(context: Context) {
        val app = context.applicationContext ?: context
        appContextRef = app
        val shizuku = ShizukuAccess.status()
        val overlay = Settings.canDrawOverlays(app)
        val localDisplays = readLocalPublicDisplays(app)

        // If Shizuku dropped or overlay revoked while running, terminate session cleanly.
        val currentSession = _uiState.value.session
        if (currentSession.phase.isRunning && shizuku != ShizukuStatus.READY) {
            forceStopLocal("shizuku_disconnected")
        } else if (currentSession.phase.isRunning && !overlay) {
            GameMapperOverlayManager.teardownAll()
        }

        _uiState.update { state ->
            state.copy(
                shizukuStatus = shizuku,
                overlayGranted = overlay,
                liveDisplays = if (state.liveDisplays.isEmpty()) localDisplays else state.liveDisplays,
            )
        }

        scope.launch {
            val displays = if (shizuku == ShizukuStatus.READY) {
                GameMapperClient.listDisplays(app)?.takeIf { it.isNotEmpty() } ?: localDisplays
            } else {
                localDisplays
            }
            val targetId = _uiState.value.selectedProfile?.let { p ->
                GameDisplayResolver.resolveTargetDisplay(p.targetDisplay, displays).display?.displayId
            } ?: displays.firstOrNull { it.kind.isDexCapable }?.displayId ?: Display.DEFAULT_DISPLAY

            val probedCaps = if (shizuku == ShizukuStatus.READY) {
                GameMapperClient.probeCapabilities(app, targetId, overlay)
            } else {
                GameMapperCapabilities(overlayPermissionGranted = overlay, detail = "shizuku_${shizuku.name.lowercase()}")
            }

            _uiState.update { state ->
                val mergedCaps = if (
                    probedCaps.cursorProbeTransientError &&
                    state.capabilities.probed &&
                    state.capabilities.cursorHideSupported &&
                    shizuku == ShizukuStatus.READY
                ) {
                    // Never downgrade an already verified firmware hide capability on a transient Binder glitch.
                    state.capabilities.copy(
                        overlayPermissionGranted = overlay,
                        cursorProbeTransientError = true,
                        cursorProbeError = probedCaps.cursorProbeError,
                    )
                } else {
                    probedCaps
                }
                state.copy(
                    liveDisplays = displays,
                    capabilities = mergedCaps,
                )
            }

            // Load launchable apps if not yet loaded.
            if (_uiState.value.installedApps.isEmpty() && !_uiState.value.loadingApps) {
                refreshInstalledApps(app)
            }
        }
    }

    fun refreshInstalledApps(context: Context) {
        val app = context.applicationContext ?: context
        if (_uiState.value.loadingApps) return
        _uiState.update { it.copy(loadingApps = true) }
        scope.launch {
            val fromShizuku = if (ShizukuAccess.status() == ShizukuStatus.READY) {
                GameMapperClient.listLaunchableApps(app)
            } else {
                null
            }
            val apps = fromShizuku?.takeIf { it.isNotEmpty() }
                ?: withContext(Dispatchers.IO) { queryLocalLaunchableApps(app) }
            _uiState.update { it.copy(installedApps = apps, loadingApps = false) }
        }
    }

    fun cachedAppIcon(context: Context, packageName: String, className: String = ""): Bitmap? {
        if (packageName.isBlank()) return null
        val key = "$packageName/$className"
        iconCache[key]?.let { return it }

        // Try direct PackageManager first (fast, zero IPC), then Shizuku fallback for hidden packages.
        val local = loadLocalAppIcon(context, packageName, className, 72)
        if (local != null) {
            iconCache[key] = local
            return local
        }
        val app = context.applicationContext ?: context
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            scope.launch(Dispatchers.IO) {
                if (iconCache.containsKey(key)) return@launch
                val png = GameMapperClient.loadAppIconPng(app, packageName, className, 72) ?: return@launch
                val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return@launch
                iconCache[key] = bmp
                iconVersionFlow.value = iconVersionFlow.value + 1
            }
        }
        return null
    }

    // ---- Profile CRUD & Settings ----

    fun createProfile(context: Context, name: String, game: InstalledGameApp?) {
        mutateStore(context) { GameMapperStore.createProfile(it, name, game) }
    }

    fun selectProfile(context: Context, profileId: String) {
        if (_uiState.value.isSessionActive && _uiState.value.session.profileId != profileId) {
            scope.launch { stopSession(context, "profile_switched") }
        }
        mutateStore(context) { state ->
            if (state.profiles.any { it.id == profileId }) state.copy(selectedProfileId = profileId) else state
        }
    }

    fun renameProfile(context: Context, profileId: String, newName: String) {
        mutateStore(context) { GameMapperStore.renameProfile(it, profileId, newName) }
    }

    fun deleteProfile(context: Context, profileId: String) {
        if (_uiState.value.isSessionActive && _uiState.value.session.profileId == profileId) {
            scope.launch { stopSession(context, "profile_deleted") }
        }
        mutateStore(context) { GameMapperStore.deleteProfile(it, profileId) }
    }

    fun setProfileGame(context: Context, game: InstalledGameApp) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) {
                it.copy(
                    packageName = game.packageName,
                    activityClassName = game.className,
                    appLabel = game.label,
                )
            }
        }
    }

    fun setTargetDisplay(context: Context, config: TargetDisplayConfig) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(targetDisplay = config) }
        }
    }

    fun setMouseSensitivity(context: Context, sensitivity: Float) {
        val current = _uiState.value.selectedProfile ?: return
        val clamped = GameMapperConstants.clampSensitivity(sensitivity)
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(mouseSensitivity = clamped) }
        }
        syncLiveProfileIfRunning(context)
    }

    fun setShowKeyMappings(context: Context, show: Boolean) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(showKeyMappings = show) }
        }
        updateHudForCurrentState(context)
    }

    fun setLockCursorDuringGameplay(context: Context, lock: Boolean) {
        val current = _uiState.value.selectedProfile ?: return
        if (lock && !_uiState.value.capabilities.cursorLockConfigurable) return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(lockCursorDuringGameplay = lock) }
        }
        syncLiveProfileIfRunning(context)
    }

    fun setToggleShortcut(context: Context, binding: InputBinding) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(toggleShortcut = binding) }
        }
        syncLiveProfileIfRunning(context)
    }

    fun setReleaseCursorShortcut(context: Context, binding: InputBinding) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(releaseCursorShortcut = binding) }
        }
        syncLiveProfileIfRunning(context)
    }

    fun saveControls(context: Context, controls: List<MappingControl>) {
        val current = _uiState.value.selectedProfile ?: return
        mutateStore(context) { state ->
            GameMapperStore.updateProfile(state, current.id) { it.copy(controls = controls) }
        }
        syncLiveProfileIfRunning(context)
        updateHudForCurrentState(context)
    }

    // ---- Session Control (Start / Stop / Live Overlay Editor) ----

    suspend fun startSession(context: Context): ActionBlockedReason? {
        val app = context.applicationContext ?: context
        val state = _uiState.value
        val profile = state.selectedProfile ?: return ActionBlockedReason.NoProfile
        if (profile.packageName.isBlank()) return ActionBlockedReason.NoGameSelected
        if (ShizukuAccess.status() != ShizukuStatus.READY) return ActionBlockedReason.ShizukuRequired

        // Never start multiple concurrent sessions.
        if (state.isSessionActive) {
            return null
        }

        val displays = GameMapperClient.listDisplays(app)?.takeIf { it.isNotEmpty() } ?: readLocalPublicDisplays(app)
        val resolved = GameDisplayResolver.resolveTargetDisplay(profile.targetDisplay, displays)
        val targetDisplay = resolved.display ?: run {
            _uiState.update { it.copy(liveDisplays = displays) }
            return ActionBlockedReason.DisplayUnavailable
        }

        // Refresh live capabilities on the target display before starting so newly connected hardware is detected.
        val overlay = Settings.canDrawOverlays(app)
        val freshCaps = GameMapperClient.probeCapabilities(app, targetDisplay.displayId, overlay)
        _uiState.update { cur ->
            val merged = if (
                freshCaps.cursorProbeTransientError &&
                cur.capabilities.probed &&
                cur.capabilities.cursorHideSupported
            ) {
                cur.capabilities.copy(
                    overlayPermissionGranted = overlay,
                    cursorProbeTransientError = true,
                    cursorProbeError = freshCaps.cursorProbeError,
                )
            } else {
                freshCaps
            }
            cur.copy(liveDisplays = displays, capabilities = merged, overlayGranted = overlay)
        }

        // Open game on target display if needed or bring running task to front.
        GameMapperClient.launchOrActivateGame(app, profile.packageName, profile.activityClassName, targetDisplay.displayId)
        delay(350L)

        // Preserve user's lockCursorDuringGameplay preference on supported firmware; UserService gates actual hide
        // safely on live mouse reader + MultiControl availability.
        val effectiveProfile = if (profile.lockCursorDuringGameplay && !_uiState.value.capabilities.cursorLockConfigurable) {
            profile.copy(lockCursorDuringGameplay = false)
        } else {
            profile
        }

        val result = GameMapperClient.startSession(app, effectiveProfile, targetDisplay.displayId)
        return result.fold(
            onSuccess = { snap ->
                DiagnosticLog.event(
                    GameMapperConstants.MODULE_ID,
                    "session.started:phase=${snap.phase.key},readers=${snap.activeEvdevReadersCount},mouse=${snap.activeMouseReadersCount},state=${snap.inputPipelineState}",
                )
                _uiState.update { state ->
                    val updatedCaps = if (snap.activeEvdevReadersCount > 0) {
                        state.capabilities.copy(
                            evdevReadable = true,
                            keyboardNodesCount = maxOf(state.capabilities.keyboardNodesCount, snap.connectedKeyboardsCount),
                            mouseNodesCount = maxOf(state.capabilities.mouseNodesCount, snap.connectedMiceCount),
                            readableMouseNodesCount = if (snap.activeMouseReadersCount > 0) {
                                maxOf(state.capabilities.readableMouseNodesCount, snap.activeMouseReadersCount)
                            } else {
                                state.capabilities.readableMouseNodesCount
                            },
                            selectedInputBackend = snap.selectedInputBackend,
                            inputPipelineState = snap.inputPipelineState,
                            discoverySource = snap.discoverySource,
                        )
                    } else {
                        state.capabilities.copy(
                            androidKeyboardCount = maxOf(state.capabilities.androidKeyboardCount, snap.androidKeyboardsCount),
                            androidMouseCount = maxOf(state.capabilities.androidMouseCount, snap.androidMiceCount),
                            inputPipelineState = snap.inputPipelineState,
                            discoverySource = snap.discoverySource,
                            inputProbeError = snap.inputReaderFailures.ifBlank { state.capabilities.inputProbeError },
                        )
                    }
                    state.copy(session = snap, capabilities = updatedCaps)
                }
                updateHudForCurrentState(app)
                if (snap.phase == SessionPhase.PAUSED_INPUT || snap.activeEvdevReadersCount <= 0) {
                    val detail = snap.inputReaderFailures
                        .ifBlank { snap.inputPipelineState.takeIf { it != "unknown" }.orEmpty() }
                        .ifBlank { "no_hardware_connected" }
                    ActionBlockedReason.InputUnavailable(detail)
                } else {
                    null
                }
            },
            onFailure = { err ->
                DiagnosticLog.report(app, GameMapperConstants.MODULE_ID, "session.start", err)
                ActionBlockedReason.StartFailed(err.message ?: "start_failed")
            },
        )
    }

    suspend fun stopSession(context: Context, reason: String = "user_stopped") {
        val app = context.applicationContext ?: context
        GameMapperOverlayManager.teardownAll()
        GameMapperClient.stopSession(app, reason)
        DiagnosticLog.event(GameMapperConstants.MODULE_ID, "session.stopped:$reason")
        _uiState.update { state ->
            state.copy(
                editorOpen = false,
                session = state.session.copy(
                    phase = SessionPhase.STOPPED,
                    activeTouchCount = 0,
                    cursorLockActive = false,
                    endReason = reason,
                ),
            )
        }
    }

    suspend fun openMappingEditor(context: Context): ActionBlockedReason? {
        val app = context.applicationContext ?: context
        val state = _uiState.value
        val profile = state.selectedProfile ?: return ActionBlockedReason.NoProfile
        if (profile.packageName.isBlank()) return ActionBlockedReason.NoGameSelected
        if (!Settings.canDrawOverlays(app)) return ActionBlockedReason.OverlayRequired
        if (ShizukuAccess.status() != ShizukuStatus.READY) return ActionBlockedReason.ShizukuRequired

        val displays = GameMapperClient.listDisplays(app)?.takeIf { it.isNotEmpty() } ?: readLocalPublicDisplays(app)
        _uiState.update { it.copy(liveDisplays = displays) }
        val resolved = GameDisplayResolver.resolveTargetDisplay(profile.targetDisplay, displays)
        val targetDisplay = resolved.display ?: return ActionBlockedReason.DisplayUnavailable

        // Ensure the real game window is visible on the target display (never replace with a mock!).
        GameMapperClient.launchOrActivateGame(app, profile.packageName, profile.activityClassName, targetDisplay.displayId)
        delay(350L)

        // Pause live input translation while editing.
        if (_uiState.value.isSessionActive) {
            GameMapperClient.setEditingPaused(app, true)
        }

        val liveBounds = GameMapperClient.resolveGameBounds(app, profile.packageName, targetDisplay.displayId)
            ?.takeIf { it.isReliable }
            ?: GameBounds(
                displayId = targetDisplay.displayId,
                displayWidthPx = targetDisplay.widthPx,
                displayHeightPx = targetDisplay.heightPx,
                windowBounds = targetDisplay.workArea,
                contentBounds = targetDisplay.workArea,
                focused = true,
                source = "display_work_area_fallback",
            )

        val opened = GameMapperOverlayManager.openEditor(
            context = app,
            displayId = targetDisplay.displayId,
            bounds = liveBounds,
            profile = profile,
            onSave = { updatedControls ->
                saveControls(app, updatedControls)
                _uiState.update { it.copy(editorOpen = false) }
                scope.launch {
                    if (_uiState.value.isSessionActive) {
                        GameMapperClient.setEditingPaused(app, false)
                    }
                    updateHudForCurrentState(app)
                }
            },
            onCancel = {
                _uiState.update { it.copy(editorOpen = false) }
                scope.launch {
                    if (_uiState.value.isSessionActive) {
                        GameMapperClient.setEditingPaused(app, false)
                    }
                    updateHudForCurrentState(app)
                }
            },
        )
        if (!opened) {
            if (_uiState.value.isSessionActive) {
                GameMapperClient.setEditingPaused(app, false)
            }
            return ActionBlockedReason.OverlayRequired
        }
        _uiState.update { it.copy(editorOpen = true) }
        return null
    }

    fun openOverlayPermissionSettings(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    // ---- Package Change / Removal, Backup/Restore, Diagnostics ----

    suspend fun teardownForPackageChange(context: Context) {
        val app = context.applicationContext ?: context
        unregisterEnvironmentListeners(app)
        GameMapperOverlayManager.teardownAll()
        if (_uiState.value.isSessionActive) {
            GameMapperClient.stopSession(app, "module_package_change")
        }
        GameMapperClient.disconnect()
        _uiState.update { state ->
            state.copy(
                editorOpen = false,
                session = state.session.copy(
                    phase = SessionPhase.STOPPED,
                    activeTouchCount = 0,
                    cursorLockActive = false,
                    endReason = "module_package_change",
                ),
            )
        }
    }

    fun exportBackup(context: Context): JSONObject = store(context).exportBackup()

    fun applyBackup(context: Context, data: JSONObject) {
        val restored = store(context).restoreBackup(data).getOrNull() ?: return
        _uiState.update { it.copy(store = restored) }
    }

    /**
     * Collects sanitized TXT diagnostic lines for DexAdvanced's built-in Bug Report / GitHub Issue tool.
     * Consolidated into at most 12 compact lines (<= 480 chars each) so Base `BugReport`'s `takeLast(12)`
     * never truncates input discovery or reader errors. Aggregate counters only.
     */
    fun collectDiagnostics(context: Context): List<String> {
        val state = _uiState.value
        val s = state.session
        val caps = state.capabilities
        val localCounts = if (!caps.probed) readLocalAndroidInputCounts(context) else null
        return InputDeviceDiscovery.formatCompactDiagnostics(
            moduleVersion = GameMapperConstants.MODULE_VERSION,
            serviceVersion = GameMapperConstants.USER_SERVICE_VERSION,
            session = s,
            caps = caps,
            shizukuStatus = state.shizukuStatus.name,
            overlayGranted = state.overlayGranted,
            editorOpen = state.editorOpen,
            mappingPointsCount = state.selectedProfile?.controls?.size ?: s.controlCount,
            localAndroidKb = localCounts?.first,
            localAndroidMouse = localCounts?.second,
        )
    }

    private fun readLocalAndroidInputCounts(context: Context): Pair<Int, Int>? = runCatching {
        val im = context.getSystemService(InputManager::class.java)
        val ids = im?.inputDeviceIds ?: InputDevice.getDeviceIds() ?: IntArray(0)
        val infos = ArrayList<InputDeviceDiscovery.AndroidInputDeviceInfo>(ids.size)
        for (id in ids) {
            val dev = runCatching { im?.getInputDevice(id) ?: InputDevice.getDevice(id) }.getOrNull() ?: continue
            val isVirt = runCatching { dev.isVirtual }.getOrDefault(id < 0)
            val isExt = if (Build.VERSION.SDK_INT >= 29) {
                runCatching { dev.isExternal }.getOrDefault(false)
            } else {
                false
            }
            val hasGameplayKeys = if (!isVirt && id >= 0) {
                runCatching {
                    dev.hasKeys(
                        KeyEvent.KEYCODE_W,
                        KeyEvent.KEYCODE_A,
                        KeyEvent.KEYCODE_S,
                        KeyEvent.KEYCODE_D,
                        KeyEvent.KEYCODE_SPACE,
                        KeyEvent.KEYCODE_ENTER,
                    ).count { it } >= 4
                }.getOrDefault(false)
            } else {
                false
            }
            val hasMouseMotion = runCatching {
                dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_MOUSE) != null &&
                    dev.getMotionRange(MotionEvent.AXIS_Y, InputDevice.SOURCE_MOUSE) != null
            }.getOrDefault(false)
            val hasRelMotion = runCatching {
                dev.getMotionRange(MotionEvent.AXIS_RELATIVE_X, InputDevice.SOURCE_MOUSE_RELATIVE) != null ||
                    dev.getMotionRange(MotionEvent.AXIS_RELATIVE_Y, InputDevice.SOURCE_MOUSE_RELATIVE) != null ||
                    dev.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_MOUSE_RELATIVE) != null
            }.getOrDefault(false)
            infos.add(
                InputDeviceDiscovery.AndroidInputDeviceInfo(
                    id = id,
                    name = dev.name.orEmpty(),
                    descriptor = dev.descriptor.orEmpty(),
                    vendorId = dev.vendorId,
                    productId = dev.productId,
                    sources = dev.sources,
                    keyboardType = dev.keyboardType,
                    isVirtual = isVirt,
                    isExternal = isExt,
                    hasGameplayKeys = hasGameplayKeys,
                    hasMouseMotion = hasMouseMotion,
                    hasRelativeMotion = hasRelMotion,
                ),
            )
        }
        val summary = InputDeviceDiscovery.summarizeAndroidDevices(infos)
        summary.keyboardCount to summary.mouseCount
    }.getOrNull()

    // ---- Internals ----

    private fun onRemoteSessionSnapshot(snap: SessionRuntimeSnapshot) {
        val app = appContextRef
        var shouldRefreshCaps = false
        _uiState.update { state ->
            val prevCaps = state.capabilities
            val mouseCameOnline = snap.activeMouseReadersCount > 0 &&
                (prevCaps.readableMouseNodesCount <= 0 || prevCaps.cursorLockCapabilityState == CursorLockCapabilityState.WAITING_MOUSE)
            val readerCameOnline = snap.activeEvdevReadersCount > 0 && !prevCaps.evdevReadable
            val mouseWentOffline = snap.phase.isRunning && snap.activeMouseReadersCount == 0 && prevCaps.readableMouseNodesCount > 0
            if (mouseCameOnline || readerCameOnline || mouseWentOffline) {
                shouldRefreshCaps = true
            }
            val updatedCaps = prevCaps.copy(
                evdevReadable = if (snap.phase.isRunning) snap.activeEvdevReadersCount > 0 else prevCaps.evdevReadable,
                keyboardNodesCount = if (snap.phase.isRunning) snap.connectedKeyboardsCount else prevCaps.keyboardNodesCount,
                mouseNodesCount = if (snap.phase.isRunning) snap.connectedMiceCount else prevCaps.mouseNodesCount,
                readableMouseNodesCount = when {
                    snap.activeMouseReadersCount > 0 -> maxOf(prevCaps.readableMouseNodesCount, snap.activeMouseReadersCount)
                    snap.phase.isRunning && snap.activeMouseReadersCount == 0 -> 0
                    else -> prevCaps.readableMouseNodesCount
                },
                androidKeyboardCount = if (snap.phase.isRunning) snap.androidKeyboardsCount else prevCaps.androidKeyboardCount,
                androidMouseCount = if (snap.phase.isRunning) snap.androidMiceCount else prevCaps.androidMouseCount,
                selectedInputBackend = snap.selectedInputBackend.takeIf { it.isNotBlank() && it != "none" } ?: prevCaps.selectedInputBackend,
                discoverySource = snap.discoverySource.takeIf { it.isNotBlank() && it != "none" } ?: prevCaps.discoverySource,
                inputPipelineState = snap.inputPipelineState.takeIf { it.isNotBlank() && it != "unknown" } ?: prevCaps.inputPipelineState,
            )
            state.copy(session = snap, capabilities = updatedCaps)
        }
        if (app != null) {
            updateHudForCurrentState(app)
            if (shouldRefreshCaps) {
                val now = android.os.SystemClock.elapsedRealtime()
                if ((now - lastAutoCapsRefreshMs) >= 2_000L) {
                    lastAutoCapsRefreshMs = now
                    scheduleDebouncedEnvironmentRefresh(app)
                }
            }
        }
    }

    private fun onRemoteServiceDied() {
        forceStopLocal("shizuku_service_died")
    }

    private fun forceStopLocal(reason: String) {
        GameMapperOverlayManager.teardownAll()
        _uiState.update { state ->
            state.copy(
                editorOpen = false,
                session = state.session.copy(
                    phase = SessionPhase.STOPPED,
                    activeTouchCount = 0,
                    cursorLockActive = false,
                    endReason = reason,
                ),
            )
        }
    }

    private fun syncLiveProfileIfRunning(context: Context) {
        val state = _uiState.value
        val profile = state.selectedProfile ?: return
        if (!state.isSessionActive || state.session.profileId != profile.id) return
        val app = context.applicationContext ?: context
        scope.launch {
            GameMapperClient.updateSessionConfig(app, profile)?.let { snap ->
                _uiState.update { it.copy(session = snap) }
            }
        }
    }

    private fun updateHudForCurrentState(context: Context) {
        val state = _uiState.value
        val profile = state.selectedProfile
        val session = state.session
        val shouldShow = !state.editorOpen &&
            session.phase == SessionPhase.ACTIVE &&
            profile != null &&
            profile.showKeyMappings &&
            session.targetDisplayId >= 0 &&
            session.gameBounds?.isReliable == true
        GameMapperOverlayManager.showOrUpdateHud(
            context = context,
            displayId = session.targetDisplayId,
            bounds = session.gameBounds,
            controls = profile?.controls.orEmpty(),
            visible = shouldShow,
        )
    }

    private fun mutateStore(context: Context, transform: (GameMapperStoreState) -> GameMapperStoreState) {
        val current = _uiState.value.store
        val updated = transform(current)
        val saved = store(context).save(updated).getOrDefault(updated)
        _uiState.update { it.copy(store = saved) }
    }

    private fun readLocalPublicDisplays(context: Context): List<LiveDisplayInfo> {
        val displays = CorePlatform.publicDisplays(context)
        return displays.mapNotNull { d ->
            val id = d.displayId
            val mode = d.mode
            val w = mode?.physicalWidth?.coerceAtLeast(1) ?: 1
            val h = mode?.physicalHeight?.coerceAtLeast(1) ?: 1
            val kind = if (id == Display.DEFAULT_DISPLAY) DisplayKind.PHONE else DisplayKind.WIRED_DEX
            LiveDisplayInfo(
                displayId = id,
                uniqueId = "local:$id",
                name = d.name.orEmpty().ifBlank { "Display #$id" },
                kind = kind,
                widthPx = w,
                heightPx = h,
                dpi = context.resources.displayMetrics.densityDpi,
                rotation = d.rotation,
                workArea = PixelRect.fromDisplaySize(w, h),
                stateOn = d.state != Display.STATE_OFF,
                dexPriority = if (kind.isDexCapable) 2 else 0,
            )
        }
    }

    private fun queryLocalLaunchableApps(context: Context): List<InstalledGameApp> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }
        }.getOrDefault(emptyList())

        val seen = HashSet<String>()
        val list = mutableListOf<InstalledGameApp>()
        for (ri in resolved) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            val cls = ai.name ?: continue
            if (pkg == context.packageName) continue
            if (!seen.add("$pkg/$cls")) continue
            val label = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                ?.takeIf { it.isNotEmpty() } ?: pkg
            val isGame = runCatching {
                val appInfo = ai.applicationInfo
                appInfo.category == ApplicationInfo.CATEGORY_GAME ||
                    (appInfo.flags and ApplicationInfo.FLAG_IS_GAME) != 0
            }.getOrDefault(false)
            list.add(InstalledGameApp(pkg, cls, label, isGame))
        }
        return list.sortedWith(
            compareByDescending<InstalledGameApp> { it.isGameHint }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.label },
        )
    }

    private fun loadLocalAppIcon(context: Context, packageName: String, className: String, sizePx: Int): Bitmap? {
        val pm = context.packageManager
        val drawable: Drawable = runCatching {
            if (className.isNotBlank()) {
                pm.getActivityIcon(android.content.ComponentName(packageName, className))
            } else {
                pm.getApplicationIcon(packageName)
            }
        }.getOrElse {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
        } ?: return null

        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return Bitmap.createScaledBitmap(drawable.bitmap, sizePx, sizePx, true)
        }
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, sizePx, sizePx)
        drawable.draw(canvas)
        return bitmap
    }
}
