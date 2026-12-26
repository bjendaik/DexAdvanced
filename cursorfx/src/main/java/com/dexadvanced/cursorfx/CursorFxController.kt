package com.dexadvanced.cursorfx

import android.content.Context
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.SystemClock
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
 * Coordinates Cursor Effects 0.1.0-dev.2:
 * - Persistent profiles, scheme slots, and imported assets surviving OTA updates
 * - Real system Bitmap / .ani PointerIcon apply & restore via Shizuku UID 2000
 * - Transparent non-interactive motion effect overlay on dynamically detected DeX display
 * - Safe ownership, DeX connect/disconnect auto-apply & auto-restore, Shizuku loss, and teardown
 */
object CursorFxController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _uiState = MutableStateFlow(CursorFxUiState())
    val uiState: StateFlow<CursorFxUiState> = _uiState.asStateFlow()

    @Volatile
    private var countdownJob: Job? = null

    fun ensureInitialized(context: Context) {
        if (_uiState.value.initialized) return
        val app = context.applicationContext ?: context
        val loaded = CursorFxProfileStore.load(app)
        _uiState.update { it.copy(initialized = true, store = loaded) }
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
        syncEffectOverlay(app, dexDisplayId, updated.effect, _uiState.value.phase == CursorFxPhase.ACTIVE || nextStore.settings.enabled)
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
        _uiState.update { it.copy(store = nextStore) }
        syncEffectOverlay(app, dexDisplayId, nextStore.activeProfile().effect, _uiState.value.phase == CursorFxPhase.ACTIVE || nextSettings.enabled)
    }

    fun selectProfile(context: Context, profileId: String, dexDisplayId: Int) {
        updateSettings(context, dexDisplayId) { it.copy(activeProfileId = profileId) }
    }

    fun setDefaultProfile(context: Context, profileId: String, dexDisplayId: Int) {
        updateSettings(context, dexDisplayId) { it.copy(defaultProfileId = profileId) }
    }

    fun createProfile(context: Context, name: String, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val clean = name.trim().ifBlank { "Cursor Profile" }
        val created = CursorProfile(
            id = "prof_${UUID.randomUUID().toString().take(8)}",
            name = clean,
        )
        val current = _uiState.value.store
        val nextStore = current.copy(
            settings = current.settings.copy(activeProfileId = created.id),
            profiles = current.profiles + created,
        )
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
        syncEffectOverlay(app, dexDisplayId, created.effect, false)
    }

    fun renameProfile(context: Context, profileId: String, newName: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val clean = newName.trim()
        if (clean.isEmpty()) return
        val current = _uiState.value.store
        val nextProfiles = current.profiles.map {
            if (it.id == profileId) it.copy(name = clean, updatedAtMs = System.currentTimeMillis()) else it
        }
        val nextStore = current.copy(profiles = nextProfiles)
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
        syncEffectOverlay(app, dexDisplayId, nextStore.activeProfile().effect, _uiState.value.phase == CursorFxPhase.ACTIVE)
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
            }.getOrElse { err ->
                "ERROR:${err.javaClass.simpleName}: ${err.message}"
            }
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
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.ERROR,
                    lastCode = "IMPORT_ERROR",
                    lastDetail = "${err.javaClass.simpleName}: ${err.message}",
                )
            }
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
            syncEffectOverlay(app, dexDisplayId, created.effect, false)
            "OK:${created.name}"
        }.getOrElse { err ->
            "ERROR:${err.javaClass.simpleName}: ${err.message}"
        }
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
            }.getOrElse { err ->
                "ERROR:${err.javaClass.simpleName}: ${err.message}"
            }
        }

    suspend fun probeCurrentState(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        _uiState.update { it.copy(busy = true) }
        val reply = CursorFxClient.probeStatus(app, dexDisplayId)
        val binderText = formatBinderAndReadback(reply)
        _uiState.update { current ->
            val phase = when {
                !reply.ok -> CursorFxPhase.ERROR
                reply.active -> CursorFxPhase.ACTIVE
                else -> current.phase.takeIf { it == CursorFxPhase.RESTORED } ?: CursorFxPhase.IDLE
            }
            current.copy(
                busy = false,
                phase = phase,
                remainingSeconds = CursorFxPolicy.remainingSeconds(reply.remainingMs),
                remainingFraction = if (reply.remainingMs > 0L) {
                    (reply.remainingMs.toFloat() / CursorFxPolicy.AUTO_RESTORE_MS).coerceIn(0f, 1f)
                } else {
                    0f
                },
                overlayRunning = CursorFxEffectOverlay.isRunning(),
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = binderText,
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
                binderSummary = formatBinderAndReadback(reply).ifBlank { current.binderSummary },
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
    }

    /**
     * Applies the active (or specified) profile's real system Bitmap/.ani PointerIcon and motion effects.
     * - [timed15s] = true: 15-second safe trial preview.
     * - [timed15s] = false: persistent while DeX is active until user restores, disables, or disconnects DeX.
     */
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
        val profile = _uiState.value.activeProfile
        val appearance = profile.appearance.clamped()
        _uiState.update { it.copy(busy = true) }

        val leaseConflict = CoreServices.resources().acquire(
            CursorFxPolicy.MODULE_ID,
            setOf(CursorFxPolicy.RESOURCE_POINTER_ICON),
        )
        if (leaseConflict != null) {
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.BLOCKED,
                    lastCode = "RESOURCE_CONFLICT",
                    lastDetail = leaseConflict,
                    diagnosticReport = "Resource lease conflict: $leaseConflict",
                )
            }
            DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "apply.blocked", "ResourceConflict", leaseConflict)
            return
        }

        val timeoutMs = if (timed15s) CursorFxPolicy.AUTO_RESTORE_MS else 0L
        val reply: CursorFxPolicy.ServiceReply = withContext(Dispatchers.IO) {
            if (appearance.sourceKind == CursorSourceKind.IMPORTED_ANI && !appearance.assetFile.isNullOrBlank()) {
                val aniBytes = CursorFxProfileStore.readAssetBytes(app, appearance.assetFile)
                if (aniBytes != null) {
                    CursorFxClient.applyAnimatedCursor(
                        context = app,
                        aniBytes = aniBytes,
                        appearanceJson = appearance.toJson().toString(),
                        toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                        dexDisplayId = dexDisplayId,
                        autoRestoreMs = timeoutMs,
                    )
                } else {
                    CursorFxPolicy.ServiceReply(
                        ok = false,
                        code = "ASSET_MISSING",
                        detail = "Imported .ani asset not found.",
                    )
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
                CursorFxClient.applyCustomCursor(
                    context = app,
                    pngBytes = pngBytes,
                    hotspotX = rendered.hotspotX,
                    hotspotY = rendered.hotspotY,
                    toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                    dexDisplayId = dexDisplayId,
                    autoRestoreMs = timeoutMs,
                )
            }
        }

        val binderText = formatBinderAndReadback(reply)
        if (reply.ok && reply.active) {
            CursorFxStateStore.markApplied(app, reply.apiUsed, reply.code)
            if (!timed15s) {
                updateSettings(app, dexDisplayId) { it.copy(enabled = true) }
            }
            syncEffectOverlay(app, dexDisplayId, profile.effect, activeEnabled = true)
            val durationMs = if (timed15s) {
                if (reply.remainingMs > 0L) reply.remainingMs else CursorFxPolicy.AUTO_RESTORE_MS
            } else {
                0L
            }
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
            if (timed15s) {
                startCountdown(app, dexDisplayId, durationMs)
            } else {
                cancelCountdown()
            }
            DiagnosticLog.detail(
                app,
                CursorFxPolicy.MODULE_ID,
                "apply.ok",
                reply.code,
                "profile=${profile.name} timed=$timed15s api=${reply.apiUsed} verified=${reply.bitmapVerified}",
            )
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
            DiagnosticLog.detail(
                app,
                CursorFxPolicy.MODULE_ID,
                if (isBlocked) "apply.blocked" else "apply.error",
                reply.code,
                reply.detail,
            )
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
        CursorFxEffectOverlay.stop()
        _uiState.update { it.copy(busy = true, overlayRunning = false) }

        val reply = CursorFxClient.restoreOriginalCursor(app, reason, forceRestore)
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)

        if (disablePersistent) {
            updateSettings(app, -1) { it.copy(enabled = false) }
        }
        if (reply.ok) {
            CursorFxStateStore.markRestored(app, reason, reply.code)
        } else if (ShizukuAccess.status() != ShizukuStatus.READY) {
            CursorFxStateStore.markPendingRestore(app, reason)
        }

        val binderText = formatBinderAndReadback(reply)
        _uiState.update { current ->
            current.copy(
                busy = false,
                phase = if (reply.ok) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
                isTimedPreview = false,
                remainingSeconds = 0,
                remainingFraction = 0f,
                overlayRunning = false,
                apiUsed = reply.apiUsed.ifBlank { current.apiUsed },
                binderSummary = binderText,
                lastCode = reply.code,
                lastDetail = reply.detail,
                diagnosticReport = reply.diagnostics.ifBlank { reply.detail },
            )
        }
        DiagnosticLog.detail(
            app,
            CursorFxPolicy.MODULE_ID,
            if (reply.ok) "restore.ok" else "restore.error",
            reply.code,
            "reason=$reason ${reply.detail}",
        )
        return reply
    }

    fun syncEffectOverlay(
        context: Context,
        dexDisplayId: Int,
        config: MotionEffectConfig,
        activeEnabled: Boolean,
    ) {
        CursorFxEffectOverlay.sync(context, dexDisplayId, config, activeEnabled)
        _uiState.update { it.copy(overlayRunning = CursorFxEffectOverlay.isRunning()) }
    }

    fun onShizukuLost(context: Context) {
        val app = context.applicationContext ?: context
        cancelCountdown()
        CursorFxEffectOverlay.stop()
        val state = CursorFxStateStore.load(app)
        if (state.activeOwned || _uiState.value.phase == CursorFxPhase.ACTIVE) {
            CursorFxStateStore.markPendingRestore(app, "shizuku_lost")
        }
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        CursorFxClient.invalidateLocalCache()
        _uiState.update {
            if (it.phase == CursorFxPhase.ACTIVE) {
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.IDLE,
                    isTimedPreview = false,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    overlayRunning = false,
                    lastCode = "SHIZUKU_LOST",
                    lastDetail = "Shizuku disconnected; pending restore check when Shizuku reconnects.",
                )
            } else {
                it.copy(overlayRunning = false)
            }
        }
    }

    suspend fun onDexConnected(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (dexDisplayId <= 0 || ShizukuAccess.status() != ShizukuStatus.READY) return
        val settings = _uiState.value.settings
        if (settings.autoApplyOnDexConnect) {
            val targetId = settings.defaultProfileId
            applyProfile(app, dexDisplayId, timed15s = false, profileId = targetId)
        } else if (settings.enabled && _uiState.value.phase == CursorFxPhase.ACTIVE) {
            syncEffectOverlay(app, dexDisplayId, _uiState.value.activeProfile.effect, activeEnabled = true)
        }
    }

    suspend fun reconcilePendingRestoreIfNeeded(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val persisted = CursorFxStateStore.load(app)
        if (!persisted.activeOwned && !persisted.pendingRestore) return
        restoreSamsungCursor(app, reason = reason, forceRestore = false, disablePersistent = false)
    }

    suspend fun onDexDisconnected(context: Context) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        CursorFxEffectOverlay.stop()
        _uiState.update { it.copy(overlayRunning = false) }
        val persisted = CursorFxStateStore.load(app)
        val shouldRestore = _uiState.value.settings.restoreOnDisconnect || _uiState.value.isTimedPreview
        if (!shouldRestore || (!persisted.activeOwned && _uiState.value.phase != CursorFxPhase.ACTIVE)) return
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
        CursorFxEffectOverlay.stop()
        val persisted = CursorFxStateStore.load(app)
        if (persisted.activeOwned || persisted.pendingRestore || _uiState.value.phase == CursorFxPhase.ACTIVE) {
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                runCatching { CursorFxClient.restoreOriginalCursor(app, reason, forceRestore = false) }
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
                it.copy(
                    busy = false,
                    phase = CursorFxPhase.IDLE,
                    isTimedPreview = false,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    overlayRunning = false,
                )
            }
        }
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

    private fun startCountdown(app: Context, dexDisplayId: Int, durationMs: Long) {
        cancelCountdown()
        val expiresAt = SystemClock.elapsedRealtime() + durationMs
        countdownJob = scope.launch {
            while (true) {
                val left = (expiresAt - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                _uiState.update {
                    if (it.phase != CursorFxPhase.ACTIVE || !it.isTimedPreview) return@launch
                    it.copy(
                        remainingSeconds = CursorFxPolicy.remainingSeconds(left),
                        remainingFraction = (left.toFloat() / CursorFxPolicy.AUTO_RESTORE_MS).coerceIn(0f, 1f),
                    )
                }
                if (left <= 0L) break
                delay(250L)
            }
            delay(350L)
            if (_uiState.value.phase == CursorFxPhase.ACTIVE && _uiState.value.isTimedPreview) {
                CursorFxEffectOverlay.stop()
                if (ShizukuAccess.status() == ShizukuStatus.READY) {
                    val activeReply = CursorFxClient.readActiveState(app)
                    if (activeReply.active) {
                        restoreSamsungCursor(app, reason = "auto_timeout_15s_client", forceRestore = false, disablePersistent = false)
                    } else {
                        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
                        CursorFxStateStore.markRestored(app, "auto_timeout_15s", activeReply.code)
                        _uiState.update { current ->
                            current.copy(
                                busy = false,
                                phase = CursorFxPhase.RESTORED,
                                isTimedPreview = false,
                                remainingSeconds = 0,
                                remainingFraction = 0f,
                                overlayRunning = false,
                                binderSummary = formatBinderAndReadback(activeReply),
                                lastCode = "AUTO_RESTORED_15S",
                                lastDetail = "Auto-restored after 15s (${activeReply.readbackAfter})",
                            )
                        }
                    }
                }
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
