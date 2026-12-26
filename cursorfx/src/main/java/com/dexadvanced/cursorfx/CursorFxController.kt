package com.dexadvanced.cursorfx

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import com.dexadvanced.phonemirror.DexDisplayClassifier
import com.dexadvanced.sdk.CoreServices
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
import java.util.UUID

enum class CursorFxPhase {
    IDLE,
    ACTIVE,
    FULL_OVERLAY_ACTIVE,
    RESTORED,
    BLOCKED,
    ERROR,
}

data class CursorFxUiState(
    val initialized: Boolean = false,
    val store: CursorFxProfileStore.StoreSnapshot = CursorFxProfileStore.defaultStoreSnapshot(),
    val busy: Boolean = false,
    val phase: CursorFxPhase = CursorFxPhase.IDLE,
    val isTimedPreview: Boolean = false,
    val remainingSeconds: Int = 0,
    val remainingFraction: Float = 0f,
    val overlayRunning: Boolean = false,
    val multiControlAvailable: Boolean? = null,
    val capabilitySummary: String = "",
    val capabilityProfile: CursorCompatibilityEngine.DeviceCapabilityProfile? = null,
    val backendSelection: CursorCompatibilityEngine.BackendSelection? = null,
    val apiUsed: String = "",
    val binderSummary: String = "",
    val lastCode: String = "",
    val lastDetail: String = "",
    val diagnosticReport: String = "",
    val pendingImport: CursorZipImporter.PendingPackImport? = null,
) {
    val activeProfile: CursorProfile get() = store.activeProfile()
    val settings: CursorFxSettings get() = store.settings
}

/**
 * Coordinates CursorFX 0.1.0-dev.4 across Native Mode, Full Cursor Overlay Mode with Auto System
 * Region Native Fallback, Coordinate Calibration Debug, and Samsung Compatibility Engine.
 */
object CursorFxController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(CursorFxUiState())
    val uiState: StateFlow<CursorFxUiState> = _uiState.asStateFlow()

    @Volatile private var countdownJob: Job? = null
    @Volatile private var activeLeaseSessionId: String? = null

    fun ensureInitialized(context: Context) {
        if (_uiState.value.initialized) return
        val app = context.applicationContext ?: context
        val loaded = CursorFxProfileStore.load(app)
        val cachedCap = CursorCompatibilityEngine.loadCachedIfMatchingFingerprint(app, Build.FINGERPRINT)
        val selection = cachedCap?.let {
            CursorCompatibilityEngine.selectBackend(it, loaded.settings.manualBackendPreference)
        }
        _uiState.update {
            it.copy(
                initialized = true,
                store = loaded,
                capabilityProfile = cachedCap,
                backendSelection = selection,
                multiControlAvailable = cachedCap?.let { p ->
                    p.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.SUPPORTED ||
                        p.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED
                },
            )
        }
    }

    fun detectActiveDexDisplayId(context: Context): Int {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return -1
        val defaultLayer = readLayerStack(dm.getDisplay(Display.DEFAULT_DISPLAY))
        return dm.displays
            .mapNotNull { d ->
                val type = readDisplayInt(d, "getType", -1)
                val owner = readDisplayString(d, "getOwnerPackageName")
                val layer = readLayerStack(d)
                val priority = DexDisplayClassifier.priorityFor(
                    displayId = d.displayId,
                    ownMirrorDisplayId = -1,
                    type = type,
                    state = d.state,
                    name = d.name ?: "",
                    ownerPackageName = owner,
                    layerStack = layer,
                    defaultLayerStack = defaultLayer,
                )
                if (priority > 0) d.displayId to priority else null
            }
            .maxByOrNull { it.second }
            ?.first ?: -1
    }

    fun updateActiveProfile(
        context: Context,
        dexDisplayId: Int,
        transform: (CursorProfile) -> CursorProfile,
    ) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val current = _uiState.value.store
        val active = current.activeProfile()
        val updated = transform(active).copy(updatedAtMs = System.currentTimeMillis())
        val nextProfiles = current.profiles.map { if (it.id == active.id) updated else it }
        val nextStore = current.copy(profiles = nextProfiles)
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }

        if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            // Hot-swap pre-decoded Bitmap/ANI cache without recreating overlay window!
            scope.launch {
                val rebuilt = CursorRenderCache.build(app, updated)
                CursorFxEffectOverlay.updateRenderCache(rebuilt)
                CursorFxEffectOverlay.sync(
                    context = app,
                    dexDisplayId = dexDisplayId,
                    effectConfig = updated.effect,
                    activeEnabled = true,
                    coordSpace = nextStore.settings.coordinateSpace,
                    backend = nextStore.settings.renderBackend,
                    samplingTargetHz = nextStore.settings.samplingTargetHz,
                    autoSystemRegionFallback = nextStore.settings.autoSystemRegionFallback,
                    calibrationDebug = nextStore.settings.calibrationDebugEnabled,
                )
            }
        } else {
            syncEffectOverlay(app, dexDisplayId, updated.effect, _uiState.value.phase == CursorFxPhase.ACTIVE || nextStore.settings.enabled || nextStore.settings.calibrationDebugEnabled, nextStore.settings)
        }
    }

    fun updateSettings(
        context: Context,
        dexDisplayId: Int,
        transform: (CursorFxSettings) -> CursorFxSettings,
    ) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val current = _uiState.value.store
        val nextSettings = transform(current.settings)
        val nextStore = current.copy(settings = nextSettings)
        CursorFxProfileStore.save(app, nextStore)
        val refreshedSel = _uiState.value.capabilityProfile?.let {
            CursorCompatibilityEngine.selectBackend(it, nextSettings.manualBackendPreference)
        }
        _uiState.update { it.copy(store = nextStore, backendSelection = refreshedSel ?: it.backendSelection) }
        if (!CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            syncEffectOverlay(
                app,
                dexDisplayId,
                nextStore.activeProfile().effect,
                _uiState.value.phase == CursorFxPhase.ACTIVE || nextSettings.enabled || nextSettings.calibrationDebugEnabled,
                nextSettings,
            )
        } else {
            CursorFxEffectOverlay.sync(
                context = app,
                dexDisplayId = dexDisplayId,
                effectConfig = nextStore.activeProfile().effect,
                activeEnabled = true,
                coordSpace = nextSettings.coordinateSpace,
                backend = nextSettings.renderBackend,
                samplingTargetHz = nextSettings.samplingTargetHz,
                autoSystemRegionFallback = nextSettings.autoSystemRegionFallback,
                calibrationDebug = nextSettings.calibrationDebugEnabled,
            )
        }
    }

    fun selectProfile(context: Context, profileId: String, dexDisplayId: Int) {
        updateSettings(context, dexDisplayId) { it.copy(activeProfileId = profileId) }
        if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            val app = context.applicationContext ?: context
            val prof = _uiState.value.activeProfile
            scope.launch {
                CursorFxEffectOverlay.updateRenderCache(CursorRenderCache.build(app, prof))
            }
        }
    }

    fun setDefaultProfile(context: Context, profileId: String, dexDisplayId: Int) {
        updateSettings(context, dexDisplayId) { it.copy(defaultProfileId = profileId) }
    }

    fun createProfile(context: Context, name: String, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val clean = name.trim().ifBlank { "Cursor Theme" }
        val created = CursorProfile(id = "prof_${UUID.randomUUID().toString().take(8)}", name = clean)
        val current = _uiState.value.store
        val nextStore = current.copy(
            settings = current.settings.copy(activeProfileId = created.id),
            profiles = current.profiles + created,
        )
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
    }

    fun renameProfile(context: Context, profileId: String, newName: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val clean = newName.trim()
        if (clean.isEmpty()) return
        val current = _uiState.value.store
        val nextStore = current.copy(
            profiles = current.profiles.map {
                if (it.id == profileId) it.copy(name = clean, updatedAtMs = System.currentTimeMillis()) else it
            },
        )
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
    }

    fun duplicateProfile(context: Context, profileId: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val current = _uiState.value.store
        val source = current.profiles.firstOrNull { it.id == profileId } ?: return
        val copy = source.copy(
            id = "prof_${UUID.randomUUID().toString().take(8)}",
            name = "${source.name} (Copy)",
            updatedAtMs = System.currentTimeMillis(),
        )
        val nextStore = current.copy(
            settings = current.settings.copy(activeProfileId = copy.id),
            profiles = current.profiles + copy,
        )
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
    }

    fun deleteProfile(context: Context, profileId: String, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val current = _uiState.value.store
        if (current.profiles.size <= 1) return
        val remaining = current.profiles.filterNot { it.id == profileId }
        val fallbackId = remaining.first().id
        val nextSettings = current.settings.copy(
            activeProfileId = if (current.settings.activeProfileId == profileId) fallbackId else current.settings.activeProfileId,
            defaultProfileId = if (current.settings.defaultProfileId == profileId) fallbackId else current.settings.defaultProfileId,
        )
        val nextStore = CursorFxProfileStore.StoreSnapshot(nextSettings, remaining)
        CursorFxProfileStore.save(app, nextStore)
        CursorFxProfileStore.garbageCollectAssets(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
    }

    fun applySlotToMultipleRoles(
        context: Context,
        sourceSlot: SchemeSlotEntry,
        targetRoles: Set<CursorRole>,
        dexDisplayId: Int,
    ) {
        if (targetRoles.isEmpty()) return
        updateActiveProfile(context, dexDisplayId) { prof ->
            val nextSlots = LinkedHashMap(prof.schemeSlots)
            for (role in targetRoles) {
                nextSlots[role] = sourceSlot.copy(role = role)
            }
            val nextAppearance = if (CursorRole.NORMAL in targetRoles) {
                prof.appearance.copy(
                    sourceKind = if (sourceSlot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                    assetFile = sourceSlot.assetFile,
                    hotspotNormX = sourceSlot.hotspotNormX,
                    hotspotNormY = sourceSlot.hotspotNormY,
                )
            } else {
                prof.appearance
            }
            prof.copy(appearance = nextAppearance, schemeSlots = nextSlots)
        }
    }

    fun setOemRoleOverride(context: Context, oemTypeId: Int, role: CursorRole?, dexDisplayId: Int) {
        updateActiveProfile(context, dexDisplayId) { prof ->
            val next = if (role == null) prof.oemRoleOverrides - oemTypeId else prof.oemRoleOverrides + (oemTypeId to role)
            prof.copy(oemRoleOverrides = next)
        }
    }

    suspend fun importSingleCursor(context: Context, uri: Uri, role: CursorRole, dexDisplayId: Int): String =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            ensureInitialized(app)
            runCatching {
                val slot = CursorFxProfileStore.importSingleCursorUri(app, uri, role)
                updateActiveProfile(app, dexDisplayId) { prof ->
                    val nextSlots = prof.schemeSlots + (role to slot)
                    val nextAppearance = if (role == CursorRole.NORMAL) {
                        prof.appearance.copy(
                            sourceKind = if (slot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                            assetFile = slot.assetFile,
                            hotspotNormX = slot.hotspotNormX,
                            hotspotNormY = slot.hotspotNormY,
                            borderEnabled = false,
                            tintImported = false,
                        )
                    } else {
                        prof.appearance
                    }
                    prof.copy(appearance = nextAppearance, schemeSlots = nextSlots)
                }
                "OK:${slot.displayName}"
            }.getOrElse { err -> "ERROR:${err.javaClass.simpleName}: ${err.message}" }
        }

    suspend fun stagePackImport(context: Context, uris: List<Uri>): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(busy = true) }
        runCatching {
            val pending = CursorZipImporter.stageFromUris(app, uris)
            if (pending.items.isEmpty() && !pending.isDexAdvancedProfileZip) {
                pending.recyclePreviews()
                _uiState.update { it.copy(busy = false) }
                return@withContext "ERROR:No supported cursor files (.cur/.ani/.png/.webp) found."
            }
            _uiState.value.pendingImport?.recyclePreviews()
            _uiState.update { it.copy(busy = false, pendingImport = pending) }
            "OK:${pending.items.size}"
        }.getOrElse { err ->
            _uiState.update { it.copy(busy = false, phase = CursorFxPhase.ERROR, lastCode = "IMPORT_ERROR", lastDetail = "${err.javaClass.simpleName}: ${err.message}") }
            "ERROR:${err.javaClass.simpleName}: ${err.message}"
        }
    }

    suspend fun stageFolderImport(context: Context, treeUri: Uri): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(busy = true) }
        runCatching {
            val pending = CursorZipImporter.stageFromDocumentTree(app, treeUri)
            if (pending.items.isEmpty()) {
                pending.recyclePreviews()
                _uiState.update { it.copy(busy = false) }
                return@withContext "ERROR:No supported cursor files (.cur/.ani/.png/.webp) found in folder."
            }
            _uiState.value.pendingImport?.recyclePreviews()
            _uiState.update { it.copy(busy = false, pendingImport = pending) }
            "OK:${pending.items.size}"
        }.getOrElse { err ->
            _uiState.update { it.copy(busy = false, phase = CursorFxPhase.ERROR, lastCode = "IMPORT_ERROR", lastDetail = "${err.javaClass.simpleName}: ${err.message}") }
            "ERROR:${err.javaClass.simpleName}: ${err.message}"
        }
    }

    suspend fun commitPendingImport(
        context: Context,
        profileName: String,
        roleOverrides: Map<String, CursorRole?>,
        dexDisplayId: Int,
    ): String = withContext(Dispatchers.IO) {
        val app = context.applicationContext ?: context
        val pending = _uiState.value.pendingImport ?: return@withContext "ERROR:No pending import"
        runCatching {
            val created = CursorFxProfileStore.commitStagedImport(app, pending, profileName, roleOverrides)
            val current = _uiState.value.store
            val nextStore = current.copy(
                settings = current.settings.copy(activeProfileId = created.id),
                profiles = current.profiles + created,
            )
            CursorFxProfileStore.save(app, nextStore)
            pending.recyclePreviews()
            _uiState.update { it.copy(store = nextStore, pendingImport = null) }
            if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
                CursorFxEffectOverlay.updateRenderCache(CursorRenderCache.build(app, created))
            }
            "OK:${created.name}"
        }.getOrElse { err -> "ERROR:${err.javaClass.simpleName}: ${err.message}" }
    }

    fun cancelPendingImport() {
        _uiState.value.pendingImport?.recyclePreviews()
        _uiState.update { it.copy(pendingImport = null) }
    }

    suspend fun exportProfileZip(context: Context, profileId: String, destUri: Uri): String =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext ?: context
            ensureInitialized(app)
            val profile = _uiState.value.store.profiles.firstOrNull { it.id == profileId }
                ?: return@withContext "ERROR:Profile not found"
            runCatching {
                app.contentResolver.openOutputStream(destUri)?.use { out ->
                    CursorZipImporter.writeProfileZip(
                        profile = profile,
                        assetResolver = { rel -> CursorFxProfileStore.readAssetBytes(app, rel) },
                        output = out,
                    )
                } ?: error("Cannot open output stream")
                "OK:${profile.name}"
            }.getOrElse { err -> "ERROR:${err.javaClass.simpleName}: ${err.message}" }
        }

    // ---- Probes & Timed Diagnostics ----

    suspend fun probeCapabilities(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        _uiState.update { it.copy(busy = true) }
        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
        val overlayPerm = Settings.canDrawOverlays(app)
        val reply = if (shizukuReady) {
            CursorFxClient.probeCapabilities(app, dexDisplayId)
        } else {
            CursorFxPolicy.ServiceReply(ok = false, code = "SHIZUKU_NOT_READY", detail = "Shizuku not ready")
        }
        val profile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = reply,
            shizukuAvailable = shizukuReady,
            dexDisplayAvailable = dexDisplayId > 0,
            overlayPermissionGranted = overlayPerm,
            fallbackManufacturer = Build.MANUFACTURER,
            fallbackModel = Build.MODEL,
            fallbackAndroid = Build.VERSION.RELEASE,
            fallbackSdk = Build.VERSION.SDK_INT,
            fallbackFingerprint = Build.FINGERPRINT,
        )
        CursorCompatibilityEngine.saveCached(app, profile)
        val selection = CursorCompatibilityEngine.selectBackend(profile, _uiState.value.settings.manualBackendPreference)
        val mcOk = profile.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.SUPPORTED ||
            profile.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED
        val compatText = CursorCompatibilityEngine.formatDiagnosticsReport(profile, selection)
        val combinedDiag = buildString {
            appendLine(compatText)
            if (reply.diagnostics.isNotBlank()) {
                appendLine()
                append(reply.diagnostics)
            }
        }.trimEnd()
        _uiState.update { current ->
            current.copy(
                busy = false,
                multiControlAvailable = mcOk,
                capabilitySummary = "${selection.selected.enLabel} · ${selection.reason}",
                capabilityProfile = profile,
                backendSelection = selection,
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = formatBinderAndReadback(reply),
                lastCode = reply.code,
                lastDetail = selection.blockedReason.ifBlank { selection.reason },
                diagnosticReport = combinedDiag,
            )
        }
    }

    suspend fun probeCurrentState(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        _uiState.update { it.copy(busy = true) }
        val reply = CursorFxClient.probeStatus(app, dexDisplayId)
        _uiState.update { current ->
            current.copy(
                busy = false,
                overlayRunning = CursorFxEffectOverlay.isRunning(),
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = formatBinderAndReadback(reply),
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
    }

    suspend fun probeExtendedApis(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        _uiState.update { it.copy(busy = true) }
        val reply = CursorFxClient.probeExtendedApis(app, dexDisplayId)
        _uiState.update { current ->
            current.copy(
                busy = false,
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
    }

    suspend fun runTimedNativeHideTest(context: Context, durationSec: Int = 5) {
        val app = context.applicationContext ?: context
        _uiState.update { it.copy(busy = true) }
        val reply = CursorFxClient.testNativeCursorHideTimed(app, durationSec)
        _uiState.update { current ->
            current.copy(
                busy = false,
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
    }

    // ---- Apply Dispatch (Native Mode vs Full Cursor Overlay Mode — Experimental) ----

    suspend fun applyProfile(
        context: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
        profileId: String? = null,
    ) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (profileId != null) {
            selectProfile(app, profileId, dexDisplayId)
        }
        val settings = _uiState.value.settings
        val manual = CursorCompatibilityEngine.CursorBackend.fromKey(settings.manualBackendPreference)
        if (manual == CursorCompatibilityEngine.CursorBackend.EFFECTS_ONLY) {
            val activeProf = _uiState.value.activeProfile
            syncEffectOverlay(app, dexDisplayId, activeProf.effect.copy(enabled = true), activeEnabled = true, settings = settings)
            _uiState.update {
                it.copy(
                    phase = if (CursorFxEffectOverlay.isRunning()) CursorFxPhase.ACTIVE else CursorFxPhase.BLOCKED,
                    overlayRunning = CursorFxEffectOverlay.isRunning(),
                    lastCode = if (CursorFxEffectOverlay.isRunning()) "EFFECTS_ONLY_ACTIVE" else "EFFECTS_ONLY_BLOCKED",
                    lastDetail = if (CursorFxEffectOverlay.isRunning()) {
                        "Backend C (Effects Only) active; native cursor untouched."
                    } else {
                        "Effects Only requires active Samsung DeX display, Shizuku, and overlay permission."
                    },
                )
            }
            return
        }
        if (settings.renderingMode == RenderingMode.FULL_OVERLAY_EXPERIMENTAL) {
            applyFullOverlayMode(app, dexDisplayId, timed15s)
        } else {
            applyNativeMode(app, dexDisplayId, timed15s)
        }
    }

    /**
     * Strict 7-step safety sequence for Full Cursor Overlay Mode (Experimental):
     * 1. Verify capability (`IMultiControlManager.forceHideCursor(boolean)`) + Overlay permission + DeX display
     *    via [CursorCompatibilityEngine]. If unavailable -> fall back safely to Native Mode!
     * 2. Start Low Latency Overlay Engine.
     * 3. Confirm layout + PreparedTransform + valid coordinates + first rendered frame.
     * 4. Acquire Shizuku Lease Watchdog and invoke `forceHideCursor(true)`.
     * 5. Bind lease renewal + Auto System Region Native Fallback + health fault recovery callback.
     * 6. Monitor DeX, Shizuku, display hotplug/rotation/insets.
     * 7. Guarantee `forceHideCursor(false)` on end, fault, disconnect, crash, or timeout.
     */
    private suspend fun applyFullOverlayMode(
        app: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
    ) {
        val profile = _uiState.value.activeProfile
        val settings = _uiState.value.settings
        _uiState.update { it.copy(busy = true) }

        // Prerequisite checks before touching native visibility
        if (dexDisplayId <= 0 || !Settings.canDrawOverlays(app)) {
            val why = if (dexDisplayId <= 0) {
                "Full Cursor Overlay requires an active Samsung DeX display; falling back to Native Mode."
            } else {
                "Overlay permission required for Full Cursor Overlay; falling back to Native Mode."
            }
            _uiState.update { it.copy(lastCode = "FALLBACK_NATIVE", lastDetail = why) }
            applyNativeMode(app, dexDisplayId, timed15s)
            return
        }

        val capReply = CursorFxClient.probeCapabilities(app, dexDisplayId)
        val capProfile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = capReply,
            shizukuAvailable = ShizukuAccess.status() == ShizukuStatus.READY,
            dexDisplayAvailable = dexDisplayId > 0,
            overlayPermissionGranted = Settings.canDrawOverlays(app),
            fallbackManufacturer = Build.MANUFACTURER,
            fallbackModel = Build.MODEL,
            fallbackAndroid = Build.VERSION.RELEASE,
            fallbackSdk = Build.VERSION.SDK_INT,
            fallbackFingerprint = Build.FINGERPRINT,
        )
        CursorCompatibilityEngine.saveCached(app, capProfile)
        val selection = CursorCompatibilityEngine.selectBackend(capProfile, settings.manualBackendPreference)
        val fullSafetyBlock = CursorCompatibilityEngine.checkBackendSafety(capProfile, CursorCompatibilityEngine.CursorBackend.FULL_CURSOR_OVERLAY)
        val mcAvailable = fullSafetyBlock == null
        _uiState.update {
            it.copy(
                multiControlAvailable = mcAvailable,
                capabilitySummary = "${selection.selected.enLabel} · ${selection.reason}",
                capabilityProfile = capProfile,
                backendSelection = selection,
            )
        }
        if (fullSafetyBlock != null) {
            _uiState.update {
                it.copy(
                    lastCode = "MULTICONTROL_UNAVAILABLE_FALLBACK",
                    lastDetail = "$fullSafetyBlock Automatically fell back to Native Mode.",
                )
            }
            applyNativeMode(app, dexDisplayId, timed15s)
            return
        }

        val leaseConflict = CoreServices.resources().acquire(
            CursorFxPolicy.MODULE_ID,
            setOf(CursorFxPolicy.RESOURCE_POINTER_ICON),
        )
        if (leaseConflict != null) {
            _uiState.update { it.copy(busy = false, phase = CursorFxPhase.BLOCKED, lastCode = "RESOURCE_CONFLICT", lastDetail = leaseConflict) }
            return
        }

        // End any previous lease cleanly before starting a new session
        activeLeaseSessionId?.let { prev ->
            runCatching { CursorFxClient.endFullOverlayLease(app, prev, "replaced_by_new_session") }
            activeLeaseSessionId = null
        }
        CursorFxEffectOverlay.stop()

        val sessionId = "cfx_${UUID.randomUUID().toString().take(8)}"

        // Step 1-2: Start Overlay Engine & wait until coordinates + first frame are confirmed ready!
        val ready = CursorFxEffectOverlay.startFullOverlayAndAwaitReady(
            context = app,
            dexDisplayId = dexDisplayId,
            profile = profile,
            settings = settings,
            onHealthFailure = { faultReason ->
                scope.launch {
                    handleFullOverlayHealthFault(app, sessionId, faultReason)
                }
            },
        )
        if (!ready) {
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.ERROR,
                    overlayRunning = false,
                    lastCode = "OVERLAY_NOT_READY",
                    lastDetail = "Overlay did not receive cursor coordinates within 3s; native cursor was NOT hidden.",
                )
            }
            return
        }

        // Step 3-4: Overlay is confirmed live & drawing -> acquire Shizuku lease watchdog & call forceHideCursor(true)!
        val hardMaxMs = when {
            timed15s -> CursorFxPolicy.AUTO_RESTORE_MS
            settings.fullOverlayTimedSafetySec > 0 -> settings.fullOverlayTimedSafetySec * 1000L
            else -> 0L
        }
        val leaseReply = CursorFxClient.beginFullOverlayLease(
            context = app,
            sessionId = sessionId,
            leaseMs = CursorFxEffectOverlay.FULL_OVERLAY_LEASE_MS,
            hardMaxDurationMs = hardMaxMs,
            dexDisplayId = dexDisplayId,
        )
        if (!leaseReply.ok) {
            CursorFxEffectOverlay.stop()
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.ERROR,
                    overlayRunning = false,
                    lastCode = leaseReply.code,
                    lastDetail = leaseReply.detail,
                    diagnosticReport = leaseReply.diagnostics,
                )
            }
            return
        }

        activeLeaseSessionId = sessionId
        CursorFxEffectOverlay.bindLeaseSession(sessionId, "healthy(lease=4s)")
        CursorFxStateStore.markApplied(app, leaseReply.apiUsed, leaseReply.code)
        if (!timed15s) {
            updateSettings(app, dexDisplayId) { it.copy(enabled = true) }
        }

        _uiState.update {
            it.copy(
                busy = false,
                phase = CursorFxPhase.FULL_OVERLAY_ACTIVE,
                isTimedPreview = timed15s || hardMaxMs > 0L,
                remainingSeconds = CursorFxPolicy.remainingSeconds(hardMaxMs),
                remainingFraction = if (hardMaxMs > 0L) 1f else 0f,
                overlayRunning = true,
                apiUsed = leaseReply.apiUsed,
                binderSummary = formatBinderAndReadback(leaseReply),
                lastCode = leaseReply.code,
                lastDetail = leaseReply.detail,
                diagnosticReport = leaseReply.diagnostics,
            )
        }
        if (hardMaxMs > 0L) {
            startCountdown(app, dexDisplayId, hardMaxMs, isFullOverlay = true)
        } else {
            cancelCountdown()
        }
        DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "full_overlay.ok", leaseReply.code, "sid=$sessionId hardMaxMs=$hardMaxMs")
    }

    private suspend fun handleFullOverlayHealthFault(app: Context, sessionId: String, faultReason: String) {
        if (activeLeaseSessionId != sessionId) return
        activeLeaseSessionId = null
        cancelCountdown()
        CursorFxEffectOverlay.stop()
        val reply = CursorFxClient.endFullOverlayLease(app, sessionId, "health_fault:$faultReason")
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxStateStore.markRestored(app, "health_fault:$faultReason", reply.code)
        _uiState.update {
            it.copy(
                busy = false,
                phase = CursorFxPhase.RESTORED,
                isTimedPreview = false,
                remainingSeconds = 0,
                remainingFraction = 0f,
                overlayRunning = false,
                lastCode = "AUTO_RECOVERED_$faultReason",
                lastDetail = "Full Overlay fault ($faultReason); native Samsung cursor restored (${reply.detail}).",
            )
        }
        DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "full_overlay.fault", faultReason, reply.detail)
    }

    private suspend fun applyNativeMode(
        app: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
    ) {
        // Ensure Full Overlay lease is cleanly ended if switching back to Native Mode.
        activeLeaseSessionId?.let { sid ->
            activeLeaseSessionId = null
            CursorFxEffectOverlay.stop()
            runCatching { CursorFxClient.endFullOverlayLease(app, sid, "switch_to_native") }
        }

        val profile = _uiState.value.activeProfile
        val appearance = profile.appearance.clamped()
        val settings = _uiState.value.settings
        _uiState.update { it.copy(busy = true) }

        val leaseConflict = CoreServices.resources().acquire(
            CursorFxPolicy.MODULE_ID,
            setOf(CursorFxPolicy.RESOURCE_POINTER_ICON),
        )
        if (leaseConflict != null) {
            _uiState.update { it.copy(busy = false, phase = CursorFxPhase.BLOCKED, lastCode = "RESOURCE_CONFLICT", lastDetail = leaseConflict) }
            return
        }

        val timeoutMs = if (timed15s) CursorFxPolicy.AUTO_RESTORE_MS else 0L
        val reply: CursorFxPolicy.ServiceReply = withContext(Dispatchers.IO) {
            if (appearance.sourceKind == CursorSourceKind.IMPORTED_ANI && !appearance.assetFile.isNullOrBlank()) {
                val aniBytes = CursorFxProfileStore.readAssetBytes(app, appearance.assetFile)
                if (aniBytes != null) {
                    CursorFxClient.applyAnimatedCursor(app, aniBytes, appearance.toJson().toString(), CursorFxPolicy.TOOL_TYPE_MOUSE, dexDisplayId, timeoutMs)
                } else {
                    CursorFxPolicy.ServiceReply(ok = false, code = "ASSET_MISSING", detail = "Imported .ani asset not found.")
                }
            } else {
                val importedBmp = if (appearance.sourceKind != CursorSourceKind.BUILTIN) {
                    CursorFxProfileStore.decodeAssetStaticBitmap(app, appearance.assetFile, appearance.sizePx)
                } else {
                    null
                }
                val rendered = try {
                    CursorBitmapFactory.renderCursor(appearance, importedBmp)
                } finally {
                    importedBmp?.let { if (!it.isRecycled) it.recycle() }
                }
                val pngBytes = try {
                    CursorBitmapFactory.encodePng(rendered.bitmap)
                } finally {
                    if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle()
                }
                CursorFxClient.applyCustomCursor(app, pngBytes, rendered.hotspotX, rendered.hotspotY, CursorFxPolicy.TOOL_TYPE_MOUSE, dexDisplayId, timeoutMs)
            }
        }

        val binderText = formatBinderAndReadback(reply)
        if (reply.ok && reply.active) {
            CursorFxStateStore.markApplied(app, reply.apiUsed, reply.code)
            if (!timed15s) updateSettings(app, dexDisplayId) { it.copy(enabled = true) }
            syncEffectOverlay(app, dexDisplayId, profile.effect, activeEnabled = true, settings = settings)
            val durationMs = if (timed15s) (if (reply.remainingMs > 0L) reply.remainingMs else CursorFxPolicy.AUTO_RESTORE_MS) else 0L
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.ACTIVE,
                    isTimedPreview = timed15s,
                    remainingSeconds = CursorFxPolicy.remainingSeconds(durationMs),
                    remainingFraction = if (timed15s) 1f else 0f,
                    overlayRunning = CursorFxEffectOverlay.isRunning(),
                    apiUsed = reply.apiUsed,
                    binderSummary = binderText,
                    lastCode = reply.code,
                    lastDetail = reply.detail,
                    diagnosticReport = reply.diagnostics,
                )
            }
            if (timed15s) startCountdown(app, dexDisplayId, durationMs, isFullOverlay = false) else cancelCountdown()
        } else {
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            val isBlocked = reply.code.startsWith("EXTERNAL_")
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = if (isBlocked) CursorFxPhase.BLOCKED else CursorFxPhase.ERROR,
                    isTimedPreview = false,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    overlayRunning = CursorFxEffectOverlay.isRunning(),
                    apiUsed = reply.apiUsed,
                    binderSummary = binderText,
                    lastCode = reply.code,
                    lastDetail = reply.detail,
                    diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
                )
            }
        }
    }

    suspend fun restoreSamsungCursor(
        context: Context,
        reason: String,
        forceRestore: Boolean,
        disablePersistent: Boolean = forceRestore,
    ): CursorFxPolicy.ServiceReply {
        val app = context.applicationContext ?: context
        cancelCountdown()
        val leaseSid = activeLeaseSessionId
        activeLeaseSessionId = null
        CursorFxEffectOverlay.stop()
        _uiState.update { it.copy(busy = true, overlayRunning = false) }

        if (leaseSid != null) {
            runCatching { CursorFxClient.endFullOverlayLease(app, leaseSid, reason) }
        }
        val reply = if (forceRestore) {
            CursorFxClient.emergencyRestoreAll(app, reason)
        } else {
            CursorFxClient.restoreOriginalCursor(app, reason, forceRestore = false)
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)

        if (disablePersistent) {
            updateSettings(app, -1) { it.copy(enabled = false) }
        }
        if (reply.ok) {
            CursorFxStateStore.markRestored(app, reason, reply.code)
        } else if (ShizukuAccess.status() != ShizukuStatus.READY) {
            CursorFxStateStore.markPendingRestore(app, reason)
        }

        _uiState.update { current ->
            current.copy(
                busy = false,
                phase = if (reply.ok) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
                isTimedPreview = false,
                remainingSeconds = 0,
                remainingFraction = 0f,
                overlayRunning = false,
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = formatBinderAndReadback(reply),
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
        return reply
    }

    fun syncEffectOverlay(
        context: Context,
        dexDisplayId: Int,
        config: MotionEffectConfig,
        activeEnabled: Boolean,
        settings: CursorFxSettings = _uiState.value.settings,
    ) {
        CursorFxEffectOverlay.sync(
            context = context,
            dexDisplayId = dexDisplayId,
            effectConfig = config,
            activeEnabled = activeEnabled,
            coordSpace = settings.coordinateSpace,
            backend = settings.renderBackend,
            samplingTargetHz = settings.samplingTargetHz,
            autoSystemRegionFallback = settings.autoSystemRegionFallback,
            calibrationDebug = settings.calibrationDebugEnabled,
        )
        _uiState.update { it.copy(overlayRunning = CursorFxEffectOverlay.isRunning()) }
    }

    fun onShizukuLost(context: Context) {
        val app = context.applicationContext ?: context
        cancelCountdown()
        activeLeaseSessionId = null
        CursorFxEffectOverlay.stop()
        val state = CursorFxStateStore.load(app)
        if (state.activeOwned || _uiState.value.phase == CursorFxPhase.ACTIVE || _uiState.value.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE) {
            CursorFxStateStore.markPendingRestore(app, "shizuku_lost")
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxClient.invalidateLocalCache()
        _uiState.update {
            it.copy(
                busy = false,
                phase = if (it.phase == CursorFxPhase.ACTIVE || it.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE) CursorFxPhase.IDLE else it.phase,
                isTimedPreview = false,
                remainingSeconds = 0,
                remainingFraction = 0f,
                overlayRunning = false,
                lastCode = "SHIZUKU_LOST",
                lastDetail = "Shizuku disconnected; pending recovery check on reconnect.",
            )
        }
    }

    suspend fun onDexConnected(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (dexDisplayId <= 0 || ShizukuAccess.status() != ShizukuStatus.READY) return
        val settings = _uiState.value.settings
        if (settings.autoApplyOnDexConnect) {
            applyProfile(app, dexDisplayId, timed15s = false, profileId = settings.defaultProfileId)
        }
    }

    suspend fun reconcilePendingRestoreIfNeeded(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val persisted = CursorFxStateStore.load(app)
        if (!persisted.activeOwned && !persisted.pendingRestore) return
        restoreSamsungCursor(app, reason = reason, forceRestore = true, disablePersistent = false)
    }

    suspend fun onDexDisconnected(context: Context) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val leaseSid = activeLeaseSessionId
        activeLeaseSessionId = null
        CursorFxEffectOverlay.stop()
        _uiState.update { it.copy(overlayRunning = false) }
        if (leaseSid != null && ShizukuAccess.status() == ShizukuStatus.READY) {
            runCatching { CursorFxClient.endFullOverlayLease(app, leaseSid, "dex_disconnected") }
        }
        val persisted = CursorFxStateStore.load(app)
        val shouldRestore = _uiState.value.settings.restoreOnDisconnect || _uiState.value.isTimedPreview || leaseSid != null
        if (!shouldRestore || (!persisted.activeOwned && _uiState.value.phase != CursorFxPhase.ACTIVE && _uiState.value.phase != CursorFxPhase.FULL_OVERLAY_ACTIVE)) return
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            restoreSamsungCursor(app, reason = "dex_disconnected", forceRestore = false, disablePersistent = false)
        } else {
            CursorFxStateStore.markPendingRestore(app, "dex_disconnected_no_shizuku")
            cancelCountdown()
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        }
    }

    suspend fun prepareForTeardown(context: Context, reason: String, clearAllData: Boolean) {
        val app = context.applicationContext ?: context
        cancelCountdown()
        val leaseSid = activeLeaseSessionId
        activeLeaseSessionId = null
        CursorFxEffectOverlay.stop()
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            if (leaseSid != null) {
                runCatching { CursorFxClient.endFullOverlayLease(app, leaseSid, reason) }
            }
            val persisted = CursorFxStateStore.load(app)
            if (persisted.activeOwned || persisted.pendingRestore || _uiState.value.phase == CursorFxPhase.ACTIVE || _uiState.value.phase == CursorFxPhase.FULL_OVERLAY_ACTIVE) {
                runCatching { CursorFxClient.emergencyRestoreAll(app, reason) }
            }
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxClient.releaseAndStop()
        if (clearAllData) {
            CursorFxStateStore.clearAll(app)
            CursorFxProfileStore.clearAllForRemoval(app)
            _uiState.update { CursorFxUiState() }
        } else {
            CursorFxStateStore.markRestored(app, reason, "TEARDOWN")
            _uiState.update {
                it.copy(busy = false, phase = CursorFxPhase.IDLE, isTimedPreview = false, remainingSeconds = 0, remainingFraction = 0f, overlayRunning = false)
            }
        }
    }

    fun releaseOnHostDestroy() {
        cancelCountdown()
        activeLeaseSessionId = null
        CursorFxEffectOverlay.stop()
        CursorFxClient.releaseAsync()
    }

    fun exportBackupJson(context: Context): JSONObject {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        return CursorFxProfileStore.serializeStore(_uiState.value.store)
    }

    fun applyBackupJson(context: Context, data: JSONObject) {
        val app = context.applicationContext ?: context
        val restored = CursorFxProfileStore.deserializeStore(data)
        CursorFxProfileStore.save(app, restored)
        _uiState.update { it.copy(initialized = true, store = restored) }
    }

    private fun startCountdown(app: Context, dexDisplayId: Int, durationMs: Long, isFullOverlay: Boolean) {
        cancelCountdown()
        val expiresAt = SystemClock.elapsedRealtime() + durationMs
        countdownJob = scope.launch {
            while (true) {
                val left = (expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                _uiState.update {
                    if ((it.phase != CursorFxPhase.ACTIVE && it.phase != CursorFxPhase.FULL_OVERLAY_ACTIVE) || !it.isTimedPreview) return@launch
                    it.copy(
                        remainingSeconds = CursorFxPolicy.remainingSeconds(left),
                        remainingFraction = (left.toFloat() / durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f),
                    )
                }
                if (left <= 0L) break
                delay(250L)
            }
            delay(350L)
            if (_uiState.value.isTimedPreview) {
                restoreSamsungCursor(app, reason = if (isFullOverlay) "full_overlay_timeout" else "auto_timeout_15s", forceRestore = isFullOverlay, disablePersistent = false)
            }
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
    }

    private fun formatBinderAndReadback(reply: CursorFxPolicy.ServiceReply): String = buildString {
        if (reply.binderStatus.isNotBlank()) append("binder=").append(reply.binderStatus)
        val rb = reply.readbackAfter.ifBlank { reply.readbackBefore }
        if (rb.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(rb)
        }
        if (reply.cursorPos.isNotBlank() && reply.cursorPos != "unavailable") {
            if (isNotEmpty()) append(" · pos=").append(reply.cursorPos)
        }
    }

    private fun readLayerStack(display: Display?): Int = runCatching {
        if (display == null) -1 else display.javaClass.getMethod("getLayerStack").invoke(display) as Int
    }.getOrDefault(-1)

    private fun readDisplayInt(display: Display, method: String, fallback: Int): Int = runCatching {
        display.javaClass.getMethod(method).invoke(display) as Int
    }.getOrDefault(fallback)

    private fun readDisplayString(display: Display, method: String): String = runCatching {
        display.javaClass.getMethod(method).invoke(display) as? String ?: ""
    }.getOrDefault("")
}
