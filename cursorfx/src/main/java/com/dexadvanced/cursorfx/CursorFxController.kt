package com.dexadvanced.cursorfx

import android.content.Context
import android.database.ContentObserver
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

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
    val samsungSizeSyncSupported: Boolean = false,
    val observedSamsungRawStep: Int = SamsungPointerSizeSync.DEFAULT_STEP,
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
    val isActive: Boolean get() = phase == CursorFxPhase.ACTIVE || phase == CursorFxPhase.FULL_OVERLAY_ACTIVE
}

/**
 * Coordinates CursorFX 0.1.0-dev.9 using **Automatic Hybrid Cursor Mode** as the single default
 * engine, completely decoupled from Activity/Compose UI lifecycle via [CursorFxRuntimeService]
 * with controlled independent background recovery.
 */
object CursorFxController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimeMutex = Mutex()
    private val sessionGeneration = AtomicLong(0L)
    private val recoveryPolicy = CursorFrameScheduler.SessionRecoveryPolicy()
    private val _uiState = MutableStateFlow(CursorFxUiState())
    val uiState: StateFlow<CursorFxUiState> = _uiState.asStateFlow()

    private val sizeSyncGuard = SamsungPointerSizeSync.TwoWaySyncGuard()
    private sealed class SizeSyncRequest {
        data class FromSamsung(val rawStep: Int) : SizeSyncRequest()
        data class FromCursorFx(val preset: OverlaySizePreset) : SizeSyncRequest()
    }

    @Volatile private var countdownJob: Job? = null
    @Volatile private var recoveryJob: Job? = null
    @Volatile private var sizeLimitJob: Job? = null
    @Volatile private var pendingSizeSync: SizeSyncRequest? = null
    @Volatile private var activeLeaseSessionId: String? = null
    @Volatile private var activeSessionDisplayId: Int = -1
    @Volatile private var lastHealthySessionStartedAtMs: Long = 0L
    @Volatile private var manualStopInEffect: Boolean = false
    @Volatile private var sizeObserver: ContentObserver? = null
    @Volatile private var sizeObserverContext: Context? = null
    @Volatile private var observedSamsungRawStep: Int = SamsungPointerSizeSync.DEFAULT_STEP

    private val sizeLimitMutex = Mutex()
    private val maxSizeLimitRetries = 2

    private fun currentObservedSamsungRawStep(app: Context): Int {
        val raw = SamsungPointerSizeSync.readRawSystemStepOrNull(app)
        if (raw != null) {
            observedSamsungRawStep = raw
        }
        return observedSamsungRawStep
    }

    private fun currentOverlayTargetSizePx(): Int =
        _uiState.value.settings.overlaySizePreset.targetSizePx()

    private fun cancelSizeLimitJob() {
        pendingSizeSync = null
        sizeLimitJob?.cancel()
        sizeLimitJob = null
    }

    private fun logSizeLimit(message: String, warning: Boolean = false) {
        if (warning) {
            android.util.Log.w(SamsungPointerSizeSync.SIZE_LIMIT_LOG_TAG, message)
        } else {
            android.util.Log.i(SamsungPointerSizeSync.SIZE_LIMIT_LOG_TAG, message)
        }
    }

    /** Saves [preset] in `CursorFxSettings` without redundant overlay sync calls. */
    private fun persistOverlayPresetOnly(app: Context, preset: OverlaySizePreset): Boolean {
        val current = _uiState.value.store
        if (current.settings.overlaySizePreset == preset) return false
        val nextSettings = current.settings.copy(overlaySizePreset = preset)
        val nextStore = current.copy(settings = nextSettings)
        CursorFxProfileStore.save(app, nextStore)
        _uiState.update { it.copy(store = nextStore) }
        return true
    }

    /**
     * DEV.7 Two-Way Cursor Size Selection (`NORMAL` <-> Samsung `1`, `LARGE` <-> Samsung `2`):
     * - When CursorFX is OFF: updates preview/local preset only, NEVER writes Samsung Settings.
     * - When CursorFX is ON: enqueues a serialized Shizuku Shell write via DEV6's verified
     *   executor, verifies readback, suppresses echo, and syncs Overlay + Native Fallback to the
     *   verified real state (never assumes success if write failed).
     */
    fun setOverlaySizePreset(context: Context, dexDisplayId: Int, preset: OverlaySizePreset) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val isCursorFxEnabled = !manualStopInEffect && (_uiState.value.settings.enabled || _uiState.value.isActive)
        if (!isCursorFxEnabled) {
            persistOverlayPresetOnly(app, preset)
            logSizeLimit(
                "source=CursorFX preset=${preset.name} overlayTargetPx=${preset.targetSizePx()} enabled=false previewOnly=true",
            )
            return
        }
        val desiredStep = SamsungPointerSizeSync.samsungStepForPreset(preset)
        logSizeLimit(
            "source=CursorFX preset=${preset.name} targetStep=$desiredStep overlayTargetPx=${preset.targetSizePx()} queued=true",
        )
        enqueueSizeSyncRequest(app, dexDisplayId, SizeSyncRequest.FromCursorFx(preset))
    }

    /** Serialized coalescing worker guaranteeing at most one Shell process at a time and never losing the final event. */
    private fun enqueueSizeSyncRequest(app: Context, dexDisplayId: Int, request: SizeSyncRequest) {
        pendingSizeSync = request
        if (sizeLimitJob?.isActive == true) return
        val expectedGen = sessionGeneration.get()
        sizeLimitJob = scope.launch {
            try {
                while (true) {
                    val req = pendingSizeSync ?: break
                    pendingSizeSync = null
                    if (manualStopInEffect || sessionGeneration.get() != expectedGen) break
                    if (!(_uiState.value.settings.enabled || _uiState.value.isActive)) break
                    when (req) {
                        is SizeSyncRequest.FromSamsung -> {
                            val verifiedRaw = if (req.rawStep > SamsungPointerSizeSync.MAX_SAMSUNG_STEP_WHILE_ACTIVE) {
                                enforceSamsungSizeLimitIfNeeded(app, "observer")
                            } else {
                                val clean = SamsungPointerSizeSync.clampRawStep(req.rawStep)
                                observedSamsungRawStep = clean
                                _uiState.update { it.copy(observedSamsungRawStep = clean) }
                                clean
                            }
                            if (manualStopInEffect || sessionGeneration.get() != expectedGen) break
                            if (!(_uiState.value.settings.enabled || _uiState.value.isActive)) break
                            syncPresetAndCachesForSamsungStep(app, dexDisplayId, verifiedRaw, source = "Samsung")
                        }
                        is SizeSyncRequest.FromCursorFx -> {
                            applyCursorFxPresetWithSamsungSync(app, dexDisplayId, req.preset)
                        }
                    }
                }
            } finally {
                sizeLimitJob = null
            }
        }
    }

    /**
     * Writes Samsung step `1` (`NORMAL`) or `2` (`LARGE`) using DEV6's verified Shell executor.
     * Skips Shell if Samsung already matches. Syncs UI & Overlay strictly to the verified readback.
     */
    private suspend fun applyCursorFxPresetWithSamsungSync(
        app: Context,
        dexDisplayId: Int,
        preset: OverlaySizePreset,
    ) = sizeLimitMutex.withLock {
        val desiredStep = SamsungPointerSizeSync.samsungStepForPreset(preset)
        val actual = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app)
        val cursorFxEnabled = !manualStopInEffect && (_uiState.value.settings.enabled || _uiState.value.isActive)
        if (!cursorFxEnabled) {
            logSizeLimit("source=CursorFX preset=${preset.name} cancelled=true manualStop=$manualStopInEffect")
            return@withLock
        }

        if (!SamsungPointerSizeSync.shouldWriteSamsungStep(cursorFxEnabled, manualStopInEffect, actual, desiredStep)) {
            val verifiedRaw = SamsungPointerSizeSync.clampRawStep(actual ?: desiredStep)
            observedSamsungRawStep = verifiedRaw
            _uiState.update { it.copy(observedSamsungRawStep = verifiedRaw) }
            logSizeLimit(
                "source=CursorFX preset=${preset.name} targetStep=$desiredStep verifiedStep=${actual ?: desiredStep} " +
                    "overlayTargetPx=${preset.targetSizePx()} skippedShell=true success=true",
            )
            syncPresetAndCachesForSamsungStep(app, dexDisplayId, verifiedRaw, source = "CursorFX")
            return@withLock
        }

        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            val fallbackRaw = SamsungPointerSizeSync.clampRawStep(actual ?: observedSamsungRawStep)
            logSizeLimit(
                "source=CursorFX preset=${preset.name} targetStep=$desiredStep shizuku=${ShizukuAccess.status()} " +
                    "verifiedStep=${actual ?: "null"} success=false",
                warning = true,
            )
            syncPresetAndCachesForSamsungStep(app, dexDisplayId, fallbackRaw, source = "CursorFX_fallback")
            return@withLock
        }

        var lastOk = false
        var verified: Int? = null
        val totalAttempts = 1 + maxSizeLimitRetries
        for (attempt in 1..totalAttempts) {
            if (manualStopInEffect || !(_uiState.value.settings.enabled || _uiState.value.isActive)) {
                logSizeLimit("source=CursorFX preset=${preset.name} cancelled=true attempt=$attempt")
                return@withLock
            }
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                logSizeLimit("source=CursorFX preset=${preset.name} aborted_shizuku attempt=$attempt", warning = true)
                break
            }
            sizeSyncGuard.recordLocalWrite(desiredStep, SystemClock.elapsedRealtime())
            lastOk = runCatching { CursorFxClient.setSamsungPointerSizeStep(app, desiredStep) }.getOrDefault(false)
            verified = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app)
            val success = lastOk && verified == desiredStep
            logSizeLimit(
                "source=CursorFX preset=${preset.name} attempt=$attempt/$totalAttempts targetStep=$desiredStep " +
                    "verifiedStep=${verified ?: "null"} overlayTargetPx=${preset.targetSizePx()} echoGuard=armed success=$success",
                warning = !success,
            )
            if (success) break
            if (attempt < totalAttempts) delay(250L * attempt)
        }

        val effectiveRaw = SamsungPointerSizeSync.clampRawStep(verified ?: actual ?: observedSamsungRawStep)
        observedSamsungRawStep = effectiveRaw
        _uiState.update { it.copy(observedSamsungRawStep = effectiveRaw) }
        syncPresetAndCachesForSamsungStep(app, dexDisplayId, effectiveRaw, source = "CursorFX")
    }

    /**
     * Syncs CursorFX preset (`NORMAL` / `LARGE`) to verified Samsung step (`1` / `2`+) and rebuilds
     * Overlay cache (only when preset changed) or Native Fallback (DEV.3 pipeline, strictly from Samsung step).
     */
    private suspend fun syncPresetAndCachesForSamsungStep(
        app: Context,
        dexDisplayId: Int,
        verifiedRawStep: Int,
        source: String,
    ) {
        val syncedPreset = SamsungPointerSizeSync.presetForSamsungStep(verifiedRawStep)
        val overlayPx = syncedPreset.targetSizePx()
        val presetChanged = persistOverlayPresetOnly(app, syncedPreset)
        logSizeLimit(
            "source=$source rawStep=$verifiedRawStep overlayPreset=${syncedPreset.name} " +
                "overlayTargetPx=$overlayPx presetChanged=$presetChanged",
        )
        if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            if (presetChanged) {
                CursorFxEffectOverlay.updatePointerSizePx(overlayPx)
                val activeProf = _uiState.value.activeProfile
                val rebuilt = CursorRenderCache.build(app, activeProf, overlayPx, verifiedRawStep)
                CursorFxEffectOverlay.updateRenderCache(rebuilt)
                if (rebuilt.hasCustomNormalCursor && ShizukuAccess.status() == ShizukuStatus.READY) {
                    CursorFxClient.setHybridNativeFallbackIcon(
                        context = app,
                        pngBytes = rebuilt.nativeFallbackPngBytes,
                        hotspotX = rebuilt.nativeFallbackHotspotX,
                        hotspotY = rebuilt.nativeFallbackHotspotY,
                        toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                        dexDisplayId = dexDisplayId,
                    )
                }
            } else {
                applyNativeFallbackOnlyForSamsungStep(app, dexDisplayId, verifiedRawStep)
            }
        } else if (_uiState.value.phase == CursorFxPhase.ACTIVE && ShizukuAccess.status() == ShizukuStatus.READY) {
            applyNativeMode(app, dexDisplayId, timed15s = false)
        }
    }

    /**
     * DEV.6 Samsung 2-Step Limit (Shell via Shizuku UID 2000):
     * - Serialized under [sizeLimitMutex] so multiple Shell processes never run concurrently.
     * - Leaves Samsung steps `1..2` untouched (zero Shell calls).
     * - Clamps steps `3..9` back to `2` via `/system/bin/settings put system mouse_pointer_size_step 2`,
     *   verifies readback, and retries at most [maxSizeLimitRetries] times if Samsung overwrites.
     * - Cancels cleanly when CursorFX turns OFF or Shizuku disconnects.
     */
    private suspend fun enforceSamsungSizeLimitIfNeeded(app: Context, trigger: String): Int =
        sizeLimitMutex.withLock {
            val preset = _uiState.value.settings.overlaySizePreset
            val overlayPx = preset.targetSizePx()
            val actual = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app)
            val cursorFxEnabled = !manualStopInEffect && (_uiState.value.settings.enabled || _uiState.value.isActive || trigger == "apply")
            if (!SamsungPointerSizeSync.shouldEnforceUiMax(cursorFxEnabled, manualStopInEffect, actual)) {
                val raw = currentObservedSamsungRawStep(app)
                logSizeLimit("skip trigger=$trigger rawStep=${actual ?: raw} enabled=$cursorFxEnabled overlayPreset=${preset.name} overlayTargetPx=$overlayPx")
                return@withLock raw
            }
            val target = SamsungPointerSizeSync.clampTargetIfExceedsUiMax(actual!!) ?: return@withLock currentObservedSamsungRawStep(app)
            if (ShizukuAccess.status() != ShizukuStatus.READY) {
                val raw = SamsungPointerSizeSync.clampRawStep(actual)
                observedSamsungRawStep = raw
                _uiState.update { it.copy(observedSamsungRawStep = raw) }
                logSizeLimit("skip_shizuku trigger=$trigger rawStep=$actual shizuku=${ShizukuAccess.status()} enabled=$cursorFxEnabled", warning = true)
                return@withLock raw
            }

            var currentActual: Int = actual!!
            var lastWriteOk = false
            var verified: Int? = null
            val totalAttempts = 1 + maxSizeLimitRetries
            for (attempt in 1..totalAttempts) {
                if (manualStopInEffect || (trigger != "apply" && !_uiState.value.settings.enabled && !_uiState.value.isActive)) {
                    logSizeLimit("cancelled trigger=$trigger attempt=$attempt manualStop=$manualStopInEffect")
                    return@withLock currentObservedSamsungRawStep(app)
                }
                if (ShizukuAccess.status() != ShizukuStatus.READY) {
                    logSizeLimit("aborted_shizuku trigger=$trigger attempt=$attempt", warning = true)
                    break
                }
                sizeSyncGuard.recordLocalWrite(target, SystemClock.elapsedRealtime())
                lastWriteOk = runCatching { CursorFxClient.setSamsungPointerSizeStep(app, target) }.getOrDefault(false)
                verified = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app)
                val success = lastWriteOk && verified == target
                logSizeLimit(
                    "trigger=$trigger attempt=$attempt/$totalAttempts rawStep=$currentActual enabled=$cursorFxEnabled " +
                        "targetStep=$target verifiedStep=${verified ?: "null"} overlayPreset=${preset.name} " +
                        "overlayTargetPx=$overlayPx success=$success",
                    warning = !success,
                )
                if (success || (verified != null && verified <= SamsungPointerSizeSync.MAX_SAMSUNG_STEP_WHILE_ACTIVE)) {
                    break
                }
                currentActual = verified ?: currentActual
                if (attempt < totalAttempts) {
                    delay(250L * attempt)
                }
            }

            val effectiveRaw = SamsungPointerSizeSync.clampRawStep(verified ?: currentActual)
            observedSamsungRawStep = effectiveRaw
            _uiState.update { it.copy(observedSamsungRawStep = effectiveRaw) }
            DiagnosticLog.detail(
                app,
                CursorFxPolicy.MODULE_ID,
                "size_limit",
                trigger,
                "from=$actual target=$target ok=$lastWriteOk verified=${verified ?: -1}",
            )
            effectiveRaw
        }

    private val TRANSIENT_IPC_CODES = setOf(
        "BINDER_DEAD",
        "BIND_DEAD",
        "BIND_DISCONNECTED",
        "BIND_TIMEOUT",
        "IPC_ERROR",
        "NO_INPUT_MANAGER",
        "SHIZUKU_NOT_READY",
    )

    /** True when a live CursorFX runtime session (Full Hybrid or Native) is currently active & healthy. */
    fun isRuntimeSessionHealthy(): Boolean {
        val phase = _uiState.value.phase
        return when (phase) {
            CursorFxPhase.FULL_OVERLAY_ACTIVE ->
                activeLeaseSessionId != null &&
                    CursorFxEffectOverlay.isFullCursorOverlayActive() &&
                    CursorFxEffectOverlay.isSamplerAlive() &&
                    CursorFxClient.isBinderAlive()
            CursorFxPhase.ACTIVE ->
                ShizukuAccess.status() == ShizukuStatus.READY &&
                    CursorFxClient.isBinderAlive()
            else -> false
        }
    }

    /** True if the active runtime session is already running cleanly for [dexDisplayId] with [profileId]. */
    fun isSessionAlreadyActiveOn(dexDisplayId: Int, profileId: String? = null): Boolean {
        if (dexDisplayId <= 0 || !isRuntimeSessionHealthy()) return false
        if (activeSessionDisplayId != dexDisplayId) return false
        if (profileId != null && _uiState.value.activeProfile.id != profileId) return false
        return true
    }

    /** Pure JVM-testable guard deciding whether an Activity destroy should keep runtime alive. */
    fun shouldKeepRuntimeAliveOnUiDestroy(runtimeActive: Boolean, runtimeServiceRunning: Boolean): Boolean =
        runtimeActive || runtimeServiceRunning

    /** Pure JVM-testable guard deciding whether an async fault callback belongs to the current session. */
    fun isCallbackForCurrentSession(
        callbackGeneration: Long,
        currentGeneration: Long,
        callbackSessionId: String,
        activeSessionId: String?,
    ): Boolean = callbackGeneration == currentGeneration && activeSessionId != null && activeSessionId == callbackSessionId

    fun ensureInitialized(context: Context) {
        if (_uiState.value.initialized) return
        val app = context.applicationContext ?: context
        val loaded = CursorFxProfileStore.load(app)
        val sysSupported = SamsungPointerSizeSync.isSettingSupported(app)
        val sysStep = SamsungPointerSizeSync.readRawSystemStepOrNull(app)
        if (sysStep != null) {
            // Read-only observation strictly for Samsung limit check & DEV.3 Native Bitmap sizing.
            observedSamsungRawStep = sysStep
        }
        val cachedCap = CursorCompatibilityEngine.loadCachedIfMatchingFingerprint(app, Build.FINGERPRINT)
        val selection = cachedCap?.let {
            CursorCompatibilityEngine.selectBackend(it, "auto")
        }
        _uiState.update {
            it.copy(
                initialized = true,
                store = loaded,
                samsungSizeSyncSupported = sysSupported,
                observedSamsungRawStep = observedSamsungRawStep,
                capabilityProfile = cachedCap,
                backendSelection = selection,
                multiControlAvailable = cachedCap?.let { p ->
                    p.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.SUPPORTED ||
                        p.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED
                },
            )
        }
    }

    fun startSamsungSizeObserver(context: Context) {
        val app = context.applicationContext ?: context
        if (sizeObserver != null) return
        val obs = SamsungPointerSizeSync.registerObserver(app) { observedRawStep ->
            val unclamped = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app) ?: observedRawStep
            val isCursorFxEnabled = !manualStopInEffect && (_uiState.value.settings.enabled || _uiState.value.isActive)
            if (SamsungPointerSizeSync.shouldEnforceUiMax(isCursorFxEnabled, manualStopInEffect, unclamped)) {
                val dexId = detectActiveDexDisplayId(app)
                onSamsungPointerSizeChanged(app, dexId, unclamped)
                return@registerObserver
            }
            if (!sizeSyncGuard.shouldAcceptExternalChange(unclamped, observedSamsungRawStep, SystemClock.elapsedRealtime())) {
                return@registerObserver
            }
            val cleanRaw = SamsungPointerSizeSync.clampRawStep(unclamped)
            val dexId = detectActiveDexDisplayId(app)
            onSamsungPointerSizeChanged(app, dexId, cleanRaw)
        }
        logSizeLimit("observerRegistered=${obs != null} rawStep=$observedSamsungRawStep")
        if (obs != null) {
            sizeObserver = obs
            sizeObserverContext = app
        }
    }

    fun stopSamsungSizeObserver() {
        cancelSizeLimitJob()
        val ctx = sizeObserverContext
        val obs = sizeObserver
        sizeObserver = null
        sizeObserverContext = null
        if (ctx != null && obs != null) {
            SamsungPointerSizeSync.unregisterObserver(ctx, obs)
            logSizeLimit("observerUnregistered=true")
        }
    }

    /**
     * Retained for API compatibility: enforces Samsung max 2-step limit while CursorFX is active
     * and refreshes ONLY Native Bitmap (never alters Overlay preset).
     */
    fun setPointerSizeStep(context: Context, dexDisplayId: Int, step: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val raw = SamsungPointerSizeSync.readUnclampedSystemStepOrNull(app) ?: currentObservedSamsungRawStep(app)
        onSamsungPointerSizeChanged(app, dexDisplayId, raw)
    }

    /**
     * Reacts to Samsung Settings `mouse_pointer_size_step` via zero-polling `ContentObserver`:
     * - While CursorFX is ON and Samsung > 2: coalesces events into a single serialized Shizuku
     *   Shell job enforcing step `2`, verifies readback, and updates ONLY Native Bitmap.
     * - While CursorFX is ON and Samsung is `1..2`: zero Shell writes; updates ONLY Native Bitmap.
     * - While CursorFX is OFF: zero limits, zero Shell writes.
     * - NEVER changes `overlaySizePreset` or Full Overlay target size!
     */
    private fun onSamsungPointerSizeChanged(
        app: Context,
        dexDisplayId: Int,
        rawSamsungStep: Int,
    ) {
        val isCursorFxEnabled = !manualStopInEffect && (_uiState.value.settings.enabled || _uiState.value.isActive)
        if (!isCursorFxEnabled) {
            val cleanRaw = SamsungPointerSizeSync.clampRawStep(rawSamsungStep)
            observedSamsungRawStep = cleanRaw
            _uiState.update { it.copy(observedSamsungRawStep = cleanRaw) }
            logSizeLimit(
                "source=Samsung rawStep=$rawSamsungStep enabled=false ignored=true " +
                    "overlayPreset=${_uiState.value.settings.overlaySizePreset.name}",
            )
            return
        }
        if (rawSamsungStep > SamsungPointerSizeSync.MAX_SAMSUNG_STEP_WHILE_ACTIVE &&
            ShizukuAccess.status() != ShizukuStatus.READY
        ) {
            val clean = SamsungPointerSizeSync.clampRawStep(rawSamsungStep)
            observedSamsungRawStep = clean
            _uiState.update { it.copy(observedSamsungRawStep = clean) }
            logSizeLimit("source=Samsung observer_skip_shizuku rawStep=$rawSamsungStep shizuku=${ShizukuAccess.status()}", warning = true)
            return
        }
        logSizeLimit("source=Samsung rawStep=$rawSamsungStep enabled=true queued=true")
        enqueueSizeSyncRequest(app, dexDisplayId, SizeSyncRequest.FromSamsung(rawSamsungStep))
    }

    /**
     * Updates ONLY the DEV.3 Native Bitmap fallback (or Native Mode) when Samsung step changes.
     * NEVER rebuilds Full Overlay or alters `overlaySizePreset`!
     */
    private suspend fun applyNativeFallbackOnlyForSamsungStep(
        app: Context,
        dexDisplayId: Int,
        cleanRaw: Int,
    ) {
        if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            val encoded = CursorFxEffectOverlay.encodeNativeFallbackForSamsungStep(cleanRaw)
            if (encoded != null && ShizukuAccess.status() == ShizukuStatus.READY) {
                logSizeLimit("native_fb_updated samsungRawStep=$cleanRaw input=${encoded.width}x${encoded.height}")
                CursorFxClient.setHybridNativeFallbackIcon(
                    context = app,
                    pngBytes = encoded.pngBytes,
                    hotspotX = encoded.hotspotX,
                    hotspotY = encoded.hotspotY,
                    toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                    dexDisplayId = dexDisplayId,
                )
            }
        } else if (_uiState.value.phase == CursorFxPhase.ACTIVE && ShizukuAccess.status() == ShizukuStatus.READY) {
            applyNativeMode(app, dexDisplayId, timed15s = false)
        }
    }

    /** Reads target DeX display densityDpi (falls back to 160 dpi if disconnected) for 1:1 real-size preview. */
    fun detectDexDisplayDensityDpi(context: Context, dexDisplayId: Int): Int {
        if (dexDisplayId <= 0) return 160
        val dm = context.getSystemService(DisplayManager::class.java) ?: return 160
        val d = dm.getDisplay(dexDisplayId) ?: return 160
        return runCatching {
            val ctx = context.createDisplayContext(d)
            ctx.resources.displayMetrics.densityDpi.takeIf { it in 72..640 } ?: 160
        }.getOrDefault(160)
    }

    /** Master ON/OFF toggle for Automatic Hybrid CursorFX (never resets Samsung pointer size). */
    suspend fun setCursorFxEnabled(context: Context, dexDisplayId: Int, enabled: Boolean) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (enabled) {
            applyProfile(app, dexDisplayId, timed15s = false)
        } else {
            restoreSamsungCursor(app, reason = "user_disabled", forceRestore = true, disablePersistent = true)
        }
    }

    fun detectAllEligibleDexDisplayIds(context: Context): List<Int> {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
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
            .sortedByDescending { it.second }
            .map { it.first }
    }

    fun detectActiveDexDisplayId(context: Context): Int =
        detectAllEligibleDexDisplayIds(context).firstOrNull() ?: -1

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
            // Hot-swap pre-decoded Bitmap/ANI cache + cached Native fallback icon without recreating overlay!
            scope.launch {
                val rawStep = currentObservedSamsungRawStep(app)
                val effectiveSize = currentOverlayTargetSizePx()
                val rebuilt = CursorRenderCache.build(app, updated, effectiveSize, rawStep)
                CursorFxEffectOverlay.updateRenderCache(rebuilt)
                if (rebuilt.hasCustomNormalCursor && ShizukuAccess.status() == ShizukuStatus.READY) {
                    CursorFxClient.setHybridNativeFallbackIcon(
                        context = app,
                        pngBytes = rebuilt.nativeFallbackPngBytes,
                        hotspotX = rebuilt.nativeFallbackHotspotX,
                        hotspotY = rebuilt.nativeFallbackHotspotY,
                        toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                        dexDisplayId = dexDisplayId,
                    )
                }
                CursorFxEffectOverlay.sync(
                    context = app,
                    dexDisplayId = dexDisplayId,
                    effectConfig = updated.effect,
                    activeEnabled = true,
                    coordSpace = nextStore.settings.coordinateSpace,
                    backend = nextStore.settings.renderBackend,
                    samplingTargetHz = nextStore.settings.samplingTargetHz,
                    autoSystemRegionFallback = true,
                    calibrationDebug = false,
                    effectivePointerSizePx = effectiveSize,
                )
            }
        } else {
            syncEffectOverlay(app, dexDisplayId, updated.effect, _uiState.value.phase == CursorFxPhase.ACTIVE || nextStore.settings.enabled, nextStore.settings)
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
            CursorCompatibilityEngine.selectBackend(it, "auto")
        }
        _uiState.update { it.copy(store = nextStore, backendSelection = refreshedSel ?: it.backendSelection) }
        if (!CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            syncEffectOverlay(
                app,
                dexDisplayId,
                nextStore.activeProfile().effect,
                _uiState.value.phase == CursorFxPhase.ACTIVE || nextSettings.enabled,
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
                autoSystemRegionFallback = true,
                calibrationDebug = false,
                effectivePointerSizePx = nextSettings.overlaySizePreset.targetSizePx(),
            )
        }
    }

    fun selectProfile(context: Context, profileId: String, dexDisplayId: Int) {
        updateSettings(context, dexDisplayId) { it.copy(activeProfileId = profileId) }
        if (CursorFxEffectOverlay.isFullCursorOverlayActive()) {
            val app = context.applicationContext ?: context
            val prof = _uiState.value.activeProfile
            scope.launch {
                val rawStep = currentObservedSamsungRawStep(app)
                val effectiveSize = currentOverlayTargetSizePx()
                val rebuilt = CursorRenderCache.build(app, prof, effectiveSize, rawStep)
                CursorFxEffectOverlay.updateRenderCache(rebuilt)
                if (rebuilt.hasCustomNormalCursor && ShizukuAccess.status() == ShizukuStatus.READY) {
                    CursorFxClient.setHybridNativeFallbackIcon(
                        context = app,
                        pngBytes = rebuilt.nativeFallbackPngBytes,
                        hotspotX = rebuilt.nativeFallbackHotspotX,
                        hotspotY = rebuilt.nativeFallbackHotspotY,
                        toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                        dexDisplayId = dexDisplayId,
                    )
                }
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
                val rawStep = currentObservedSamsungRawStep(app)
                val effectiveSize = currentOverlayTargetSizePx()
                val rebuilt = CursorRenderCache.build(app, created, effectiveSize, rawStep)
                CursorFxEffectOverlay.updateRenderCache(rebuilt)
                if (rebuilt.hasCustomNormalCursor && ShizukuAccess.status() == ShizukuStatus.READY) {
                    CursorFxClient.setHybridNativeFallbackIcon(
                        context = app,
                        pngBytes = rebuilt.nativeFallbackPngBytes,
                        hotspotX = rebuilt.nativeFallbackHotspotX,
                        hotspotY = rebuilt.nativeFallbackHotspotY,
                        toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                        dexDisplayId = dexDisplayId,
                    )
                }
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
        val existingCached = CursorCompatibilityEngine.loadCachedIfMatchingFingerprint(app, Build.FINGERPRINT)
            ?: _uiState.value.capabilityProfile
        if (CursorCompatibilityEngine.shouldOverwriteCachedProfile(existingCached, profile)) {
            CursorCompatibilityEngine.saveCached(app, profile)
        }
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

    // ---- Apply Dispatch: Automatic Hybrid Cursor Mode (DEV.5 single default) ----

    suspend fun applyProfile(
        context: Context,
        dexDisplayId: Int,
        timed15s: Boolean = false,
        profileId: String? = null,
    ) = runtimeMutex.withLock {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        manualStopInEffect = false
        cancelRecoveryJob()
        startSamsungSizeObserver(app)
        if (profileId != null) {
            selectProfile(app, profileId, dexDisplayId)
        }
        // Idempotency guard: if already healthy on this exact display and profile (e.g. Activity recreated),
        // avoid rebuilding cache or recreating the renderer!
        if (!timed15s && isSessionAlreadyActiveOn(dexDisplayId, _uiState.value.activeProfile.id)) {
            CursorFxRuntimeService.ensureRunning(app)
            return@withLock
        }

        val settings = _uiState.value.settings
        _uiState.update { it.copy(busy = true) }

        val shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY
        val overlayPerm = Settings.canDrawOverlays(app)
        val capReply = if (shizukuReady) {
            CursorFxClient.probeCapabilities(app, dexDisplayId)
        } else {
            CursorFxPolicy.ServiceReply(ok = false, code = "SHIZUKU_NOT_READY", detail = "Shizuku not ready")
        }
        val capProfile = CursorCompatibilityEngine.buildProfileFromProbe(
            probeReply = capReply,
            shizukuAvailable = shizukuReady,
            dexDisplayAvailable = dexDisplayId > 0,
            overlayPermissionGranted = overlayPerm,
            fallbackManufacturer = Build.MANUFACTURER,
            fallbackModel = Build.MODEL,
            fallbackAndroid = Build.VERSION.RELEASE,
            fallbackSdk = Build.VERSION.SDK_INT,
            fallbackFingerprint = Build.FINGERPRINT,
        )
        val existingCached = CursorCompatibilityEngine.loadCachedIfMatchingFingerprint(app, Build.FINGERPRINT)
            ?: _uiState.value.capabilityProfile
        val canOverwriteProfile = CursorCompatibilityEngine.shouldOverwriteCachedProfile(existingCached, capProfile)
        if (canOverwriteProfile) {
            CursorCompatibilityEngine.saveCached(app, capProfile)
        }
        val selection = CursorCompatibilityEngine.selectBackend(capProfile, "auto")
        _uiState.update {
            if (canOverwriteProfile) {
                it.copy(
                    capabilityProfile = capProfile,
                    backendSelection = selection,
                    multiControlAvailable = capProfile.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.SUPPORTED ||
                        capProfile.forceHideCursor == CursorCompatibilityEngine.CapabilityStatus.PARTIALLY_SUPPORTED,
                    capabilitySummary = "${selection.selected.enLabel} · ${selection.reason}",
                )
            } else {
                it.copy(
                    capabilitySummary = "${selection.selected.enLabel} · ${selection.reason}",
                )
            }
        }

        when (selection.selected) {
            CursorCompatibilityEngine.CursorBackend.FULL_CURSOR_OVERLAY -> {
                applyHybridOverlayModeLocked(app, dexDisplayId, timed15s)
            }
            CursorCompatibilityEngine.CursorBackend.NATIVE_BITMAP_EFFECTS -> {
                applyNativeModeLocked(app, dexDisplayId, timed15s)
            }
            CursorCompatibilityEngine.CursorBackend.EFFECTS_ONLY -> {
                val activeProf = _uiState.value.activeProfile
                syncEffectOverlay(app, dexDisplayId, activeProf.effect, activeEnabled = true, settings = settings)
                val running = CursorFxEffectOverlay.isRunning()
                if (running) {
                    activeSessionDisplayId = dexDisplayId
                    recoveryPolicy.reset()
                    CursorFxRuntimeService.ensureRunning(app)
                }
                _uiState.update {
                    it.copy(
                        busy = false,
                        phase = if (running) CursorFxPhase.ACTIVE else CursorFxPhase.BLOCKED,
                        overlayRunning = running,
                        lastCode = if (running) "EFFECTS_ONLY_ACTIVE" else "EFFECTS_ONLY_BLOCKED",
                        lastDetail = selection.reason,
                    )
                }
            }
            CursorCompatibilityEngine.CursorBackend.UNSUPPORTED -> {
                if (selection.isTransientFailure) {
                    val failTag = capProfile.failureCode.ifBlank { "transient_probe_failed" }
                    val backoffMs = recoveryPolicy.consumeNextBackoffDelayMs(
                        userEnabled = _uiState.value.settings.enabled,
                        manualStopOrRestore = manualStopInEffect,
                        teardownOrUpdate = CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID),
                        dexDisplayId = dexDisplayId,
                        shizukuReady = shizukuReady,
                        overlayPermissionGranted = overlayPerm,
                        faultReason = failTag,
                    )
                    if (backoffMs != null) {
                        CursorFxRuntimeService.ensureRunning(app)
                        scheduleControlledRecoveryLocked(app, failTag, backoffMs, expectedGen = sessionGeneration.get())
                    }
                    DiagnosticLog.detail(
                        app,
                        CursorFxPolicy.MODULE_ID,
                        "probe.transient",
                        failTag,
                        "nextRecoveryMs=${backoffMs ?: -1} attempt=${recoveryPolicy.consecutiveFailures()}",
                    )
                    _uiState.update {
                        it.copy(
                            busy = false,
                            phase = if (backoffMs != null) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
                            overlayRunning = false,
                            lastCode = if (backoffMs != null) "TRANSIENT_API_RETRY" else "TRANSIENT_API_UNAVAILABLE",
                            lastDetail = if (backoffMs != null) {
                                "Cursor APIs temporarily unavailable ($failTag); retrying automatically in ${backoffMs}ms."
                            } else {
                                selection.reason
                            },
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            busy = false,
                            phase = CursorFxPhase.BLOCKED,
                            overlayRunning = false,
                            lastCode = "UNSUPPORTED",
                            lastDetail = selection.reason,
                        )
                    }
                }
            }
        }
    }

    /**
     * Strict Automatic Hybrid safety sequence (runs under [runtimeMutex]):
     * 1. Increment [sessionGeneration] and cleanly stop any previous session before starting new one.
     * 2. Pre-build unified `CursorRenderCache` at Samsung-synced size (`mouse_pointer_size_step`).
     * 3. Start Low Latency Overlay Engine and await layout + transform + valid sample + first frame.
     * 4. Pre-cache theme NORMAL static `PointerIcon` in Shizuku RAM (applied ONLY in system regions!).
     * 5. Acquire Shizuku 4s Lease Watchdog and invoke `forceHideCursor(true)`.
     * 6. Start [CursorFxRuntimeService] so runtime survives closing DexAdvanced with X.
     */
    private suspend fun applyHybridOverlayModeLocked(
        app: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
    ) {
        val profile = _uiState.value.activeProfile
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

        val myGen = sessionGeneration.incrementAndGet()

        // End any previous lease cleanly before starting a new session
        activeLeaseSessionId?.let { prev ->
            runCatching { CursorFxClient.endFullOverlayLease(app, prev, "replaced_by_new_session") }
            activeLeaseSessionId = null
        }
        CursorFxEffectOverlay.stop()

        val sessionId = "cfx_${UUID.randomUUID().toString().take(8)}"
        val rawSamsungStep = enforceSamsungSizeLimitIfNeeded(app, "apply")
        val syncedPreset = SamsungPointerSizeSync.presetForSamsungStep(rawSamsungStep)
        persistOverlayPresetOnly(app, syncedPreset)
        val overlayTargetSizePx = syncedPreset.targetSizePx()
        logSizeLimit(
            "source=Samsung trigger=apply rawStep=$rawSamsungStep overlayPreset=${syncedPreset.name} overlayTargetPx=$overlayTargetSizePx",
        )
        val cache = withContext(Dispatchers.IO) {
            CursorRenderCache.build(app, profile, overlayTargetSizePx, rawSamsungStep)
        }

        // DEV.11 Rework: if multiple external DeX displays are connected, prefer whichever display
        // currently holds the pointer so startup succeeds cleanly without 3s timeout.
        val startupDisplayId = withContext(Dispatchers.IO) {
            val allDex = detectAllEligibleDexDisplayIds(app)
            if (allDex.size >= 2 && CursorFxClient.ensureConnected(app)) {
                for (candId in allDex) {
                    val s = CursorFxClient.readCursorFrameBlocking(candId, usePhysical = false)
                    if (s?.validPos == true) return@withContext candId
                }
            }
            dexDisplayId
        }

        // Start Overlay Engine & wait until layout + transform + coordinates + first frame are confirmed ready!
        val ready = CursorFxEffectOverlay.startFullOverlayAndAwaitReady(
            context = app,
            dexDisplayId = startupDisplayId,
            profile = profile,
            settings = settings,
            prebuiltCache = cache,
            overlaySizePx = overlayTargetSizePx,
            samsungRawStep = rawSamsungStep,
            onHealthFailure = { faultReason ->
                scope.launch {
                    handleFullOverlayHealthFault(app, sessionId, myGen, faultReason)
                }
            },
        )
        if (!ready) {
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            // Safe fallback to Native Mode instead of leaving user without custom cursor
            applyNativeModeLocked(app, startupDisplayId, timed15s)
            return
        }

        // Pre-cache theme NORMAL static PointerIcon in Shizuku RAM (zero decode when crossing taskbar/popups!)
        if (cache.hasCustomNormalCursor && cache.nativeFallbackPngBytes != null) {
            runCatching {
                CursorFxClient.setHybridNativeFallbackIcon(
                    context = app,
                    pngBytes = cache.nativeFallbackPngBytes,
                    hotspotX = cache.nativeFallbackHotspotX,
                    hotspotY = cache.nativeFallbackHotspotY,
                    toolType = CursorFxPolicy.TOOL_TYPE_MOUSE,
                    dexDisplayId = startupDisplayId,
                )
            }
        }

        // Overlay confirmed live & drawing -> acquire Shizuku lease watchdog & call forceHideCursor(true)!
        val hardMaxMs = if (timed15s) CursorFxPolicy.AUTO_RESTORE_MS else 0L
        val leaseReply = CursorFxClient.beginFullOverlayLease(
            context = app,
            sessionId = sessionId,
            leaseMs = CursorFxEffectOverlay.FULL_OVERLAY_LEASE_MS,
            hardMaxDurationMs = hardMaxMs,
            dexDisplayId = startupDisplayId,
        )
        if (!leaseReply.ok) {
            CursorFxEffectOverlay.stop()
            CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
            // Fall back safely to Native Mode if MultiControl hide fails at runtime
            applyNativeModeLocked(app, startupDisplayId, timed15s)
            return
        }

        activeLeaseSessionId = sessionId
        activeSessionDisplayId = startupDisplayId
        lastHealthySessionStartedAtMs = SystemClock.elapsedRealtime()
        recoveryPolicy.reset()
        CursorFxEffectOverlay.bindLeaseSession(sessionId, "healthy(hybrid,lease=4s)")
        CursorFxStateStore.markApplied(app, leaseReply.apiUsed, leaseReply.code)
        if (!timed15s) {
            updateSettings(app, dexDisplayId) { it.copy(enabled = true) }
        }
        CursorFxRuntimeService.ensureRunning(app)

        _uiState.update {
            it.copy(
                busy = false,
                phase = CursorFxPhase.FULL_OVERLAY_ACTIVE,
                isTimedPreview = timed15s,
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
        DiagnosticLog.detail(
            app,
            CursorFxPolicy.MODULE_ID,
            "hybrid.ok",
            leaseReply.code,
            "sid=$sessionId gen=$myGen preset=${syncedPreset.name} overlayPx=$overlayTargetSizePx rawStep=$rawSamsungStep",
        )
        logSizeLimit(
            "hybrid_started overlayPreset=${syncedPreset.name} overlayTargetPx=$overlayTargetSizePx " +
                "rawStep=$rawSamsungStep nativeFb=${cache.nativeFallbackWidth}x${cache.nativeFallbackHeight}",
        )
    }

    private suspend fun handleFullOverlayHealthFault(
        app: Context,
        sessionId: String,
        callbackGen: Long,
        faultReason: String,
    ) = runtimeMutex.withLock {
        if (!isCallbackForCurrentSession(callbackGen, sessionGeneration.get(), sessionId, activeLeaseSessionId)) {
            return@withLock
        }
        val nowMs = SystemClock.elapsedRealtime()
        recoveryPolicy.recordHealthySessionIfElapsed(lastHealthySessionStartedAtMs, nowMs)

        activeLeaseSessionId = null
        activeSessionDisplayId = -1
        cancelCountdown()
        CursorFxEffectOverlay.stop()
        val reply = CursorFxClient.endFullOverlayLease(app, sessionId, "health_fault:$faultReason")
        val finalReply = if (reply.ok) reply else CursorFxClient.emergencyRestoreAll(app, "health_fault_fallback:$faultReason")
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)
        if (finalReply.ok) {
            CursorFxStateStore.markRestored(app, "health_fault:$faultReason", finalReply.code)
        } else {
            CursorFxStateStore.markPendingRestore(app, "health_fault_restore_failed:$faultReason")
        }

        // DEV.9 Controlled Independent Background Recovery (does NOT require Activity to reopen!):
        // Re-applies the active theme within the same DeX session using bounded backoff if all safety
        // gates remain valid; otherwise stays safely on Samsung's native cursor (never infinite retries).
        val liveDexId = detectActiveDexDisplayId(app)
        val backoffMs = recoveryPolicy.consumeNextBackoffDelayMs(
            userEnabled = _uiState.value.settings.enabled,
            manualStopOrRestore = manualStopInEffect,
            teardownOrUpdate = CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID),
            dexDisplayId = liveDexId,
            shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY,
            overlayPermissionGranted = Settings.canDrawOverlays(app),
            faultReason = faultReason,
        )

        if (backoffMs != null) {
            CursorFxRuntimeService.ensureRunning(app)
            scheduleControlledRecoveryLocked(app, faultReason, backoffMs, expectedGen = sessionGeneration.get())
        } else if (!_uiState.value.settings.autoApplyOnDexConnect) {
            CursorFxRuntimeService.stop(app)
        }

        _uiState.update {
            it.copy(
                busy = false,
                phase = if (finalReply.ok) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
                isTimedPreview = false,
                remainingSeconds = 0,
                remainingFraction = 0f,
                overlayRunning = false,
                lastCode = "AUTO_RECOVERED_$faultReason",
                lastDetail = if (backoffMs != null) {
                    "CursorFX restored native cursor ($faultReason); scheduling background recovery in ${backoffMs}ms."
                } else {
                    "CursorFX recovered safely to Samsung cursor ($faultReason)."
                },
            )
        }
        DiagnosticLog.detail(
            app,
            CursorFxPolicy.MODULE_ID,
            "hybrid.fault",
            faultReason,
            "restoreOk=${finalReply.ok} nextRecoveryMs=${backoffMs ?: -1} attempt=${recoveryPolicy.consecutiveFailures()}",
        )
    }

    private fun scheduleControlledRecoveryLocked(
        app: Context,
        faultReason: String,
        delayMs: Long,
        expectedGen: Long,
    ) {
        cancelRecoveryJob()
        recoveryJob = scope.launch {
            delay(delayMs)
            if (sessionGeneration.get() != expectedGen) return@launch
            if (manualStopInEffect || CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID)) return@launch
            if (!_uiState.value.settings.enabled) return@launch
            if (isRuntimeSessionHealthy()) return@launch
            val liveDexId = detectActiveDexDisplayId(app)
            if (liveDexId <= 0 || ShizukuAccess.status() != ShizukuStatus.READY || !Settings.canDrawOverlays(app)) {
                return@launch
            }
            DiagnosticLog.detail(app, CursorFxPolicy.MODULE_ID, "hybrid.recovery_run", faultReason, "dex=$liveDexId gen=$expectedGen")
            applyProfile(app, liveDexId, timed15s = false)
        }
    }

    private suspend fun applyNativeMode(
        app: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
    ) = runtimeMutex.withLock {
        applyNativeModeLocked(app, dexDisplayId, timed15s)
    }

    private suspend fun applyNativeModeLocked(
        app: Context,
        dexDisplayId: Int,
        timed15s: Boolean,
    ) {
        sessionGeneration.incrementAndGet()
        activeLeaseSessionId?.let { sid ->
            activeLeaseSessionId = null
            CursorFxEffectOverlay.stop()
            runCatching { CursorFxClient.endFullOverlayLease(app, sid, "switch_to_native") }
        }

        val profile = _uiState.value.activeProfile
        val settings = _uiState.value.settings
        val rawSamsungStep = enforceSamsungSizeLimitIfNeeded(app, "apply")
        val syncedPreset = SamsungPointerSizeSync.presetForSamsungStep(rawSamsungStep)
        persistOverlayPresetOnly(app, syncedPreset)
        logSizeLimit(
            "source=Samsung trigger=apply_native rawStep=$rawSamsungStep overlayPreset=${syncedPreset.name} overlayTargetPx=${syncedPreset.targetSizePx()}",
        )
        val fullOverlayTarget = SamsungPointerSizeSync.effectiveSizePxForRawStep(rawSamsungStep).coerceIn(32, 128)
        val nativeInputSize = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(fullOverlayTarget, rawSamsungStep)
        val appearance = profile.appearance.normalizedForDev5(nativeInputSize)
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
            val importedBmp = if (appearance.sourceKind != CursorSourceKind.BUILTIN && !appearance.assetFile.isNullOrBlank()) {
                CursorFxProfileStore.decodeAssetStaticBitmap(app, appearance.assetFile, nativeInputSize)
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

        val binderText = formatBinderAndReadback(reply)
        if (reply.ok && reply.active) {
            activeSessionDisplayId = dexDisplayId
            recoveryPolicy.reset()
            CursorFxStateStore.markApplied(app, reply.apiUsed, reply.code)
            if (!timed15s) updateSettings(app, dexDisplayId) { it.copy(enabled = true) }
            CursorFxRuntimeService.ensureRunning(app)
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
            val isTransientIpc = reply.code in TRANSIENT_IPC_CODES
            val backoffMs = if (isTransientIpc) {
                recoveryPolicy.consumeNextBackoffDelayMs(
                    userEnabled = _uiState.value.settings.enabled,
                    manualStopOrRestore = manualStopInEffect,
                    teardownOrUpdate = CoreServices.packageChange().isPreparingFor(CursorFxPolicy.MODULE_ID),
                    dexDisplayId = dexDisplayId,
                    shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY,
                    overlayPermissionGranted = Settings.canDrawOverlays(app),
                    faultReason = reply.code,
                )
            } else {
                null
            }
            if (backoffMs != null) {
                CursorFxRuntimeService.ensureRunning(app)
                scheduleControlledRecoveryLocked(app, reply.code, backoffMs, expectedGen = sessionGeneration.get())
            }
            _uiState.update {
                it.copy(
                    busy = false,
                    phase = when {
                        isBlocked -> CursorFxPhase.BLOCKED
                        backoffMs != null -> CursorFxPhase.RESTORED
                        else -> CursorFxPhase.ERROR
                    },
                    isTimedPreview = false,
                    remainingSeconds = 0,
                    remainingFraction = 0f,
                    overlayRunning = CursorFxEffectOverlay.isRunning(),
                    apiUsed = reply.apiUsed,
                    binderSummary = binderText,
                    lastCode = if (backoffMs != null) "TRANSIENT_API_RETRY" else reply.code,
                    lastDetail = if (backoffMs != null) {
                        "Cursor APIs temporarily unavailable (${reply.code}); retrying automatically in ${backoffMs}ms."
                    } else {
                        reply.detail
                    },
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
    ): CursorFxPolicy.ServiceReply = runtimeMutex.withLock {
        val app = context.applicationContext ?: context
        sessionGeneration.incrementAndGet()
        cancelCountdown()
        cancelRecoveryJob()
        cancelSizeLimitJob()
        if (disablePersistent) {
            manualStopInEffect = true
            recoveryPolicy.reset()
        }
        val leaseSid = activeLeaseSessionId
        activeLeaseSessionId = null
        activeSessionDisplayId = -1
        CursorFxEffectOverlay.stop()
        _uiState.update { it.copy(busy = true, overlayRunning = false) }

        val leaseReply = if (leaseSid != null) {
            runCatching { CursorFxClient.endFullOverlayLease(app, leaseSid, reason) }.getOrNull()
        } else {
            null
        }
        val reply = if (forceRestore || leaseReply?.ok == false) {
            CursorFxClient.emergencyRestoreAll(app, reason)
        } else {
            CursorFxClient.restoreOriginalCursor(app, reason, forceRestore = false)
        }
        val overallOk = reply.ok && (leaseReply == null || leaseReply.ok || reply.code == "EMERGENCY_RESTORED")
        CoreServices.resources().release(CursorFxPolicy.MODULE_ID)

        if (disablePersistent) {
            updateSettings(app, -1) { it.copy(enabled = false) }
            CursorFxRuntimeService.stop(app)
            stopSamsungSizeObserver()
        }
        if (overallOk) {
            CursorFxStateStore.markRestored(app, reason, reply.code)
        } else {
            // DEV.8: NEVER silently ignore failed restore; preserve pending recovery state!
            CursorFxStateStore.markPendingRestore(app, "$reason:${reply.code}")
        }

        _uiState.update { current ->
            current.copy(
                busy = false,
                phase = if (overallOk) CursorFxPhase.RESTORED else CursorFxPhase.ERROR,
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
        reply.copy(ok = overallOk)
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
            effectivePointerSizePx = settings.overlaySizePreset.targetSizePx(),
        )
        _uiState.update { it.copy(overlayRunning = CursorFxEffectOverlay.isRunning()) }
    }

    fun onShizukuLost(context: Context) {
        val app = context.applicationContext ?: context
        sessionGeneration.incrementAndGet()
        cancelCountdown()
        cancelRecoveryJob()
        cancelSizeLimitJob()
        activeLeaseSessionId = null
        activeSessionDisplayId = -1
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
        // Never restart or recreate a healthy runtime session already running on this DeX display!
        if (isSessionAlreadyActiveOn(dexDisplayId)) {
            CursorFxRuntimeService.ensureRunning(app)
            return
        }
        val settings = _uiState.value.settings
        if (settings.autoApplyOnDexConnect) {
            applyProfile(app, dexDisplayId, timed15s = false, profileId = settings.defaultProfileId)
        }
    }

    /**
     * Called when Shizuku returns READY after a temporary disconnect. Recovers the active profile
     * if CursorFX was enabled (even when `autoApplyOnDexConnect == false`), while strictly
     * refusing to re-enable if the user manually turned CursorFX OFF.
     */
    suspend fun onShizukuReconnected(context: Context, dexDisplayId: Int) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (dexDisplayId <= 0 || ShizukuAccess.status() != ShizukuStatus.READY) return
        if (manualStopInEffect) return
        if (isSessionAlreadyActiveOn(dexDisplayId)) {
            val verifiedRaw = enforceSamsungSizeLimitIfNeeded(app, "shizuku_reconnected")
            syncPresetAndCachesForSamsungStep(app, dexDisplayId, verifiedRaw, source = "Samsung_reconnect")
            CursorFxRuntimeService.ensureRunning(app)
            return
        }
        val settings = _uiState.value.settings
        when {
            settings.enabled -> applyProfile(app, dexDisplayId, timed15s = false, profileId = settings.activeProfileId)
            settings.autoApplyOnDexConnect -> applyProfile(app, dexDisplayId, timed15s = false, profileId = settings.defaultProfileId)
        }
    }

    suspend fun reconcilePendingRestoreIfNeeded(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        // DEV.8: NEVER tear down a healthy live background runtime when Activity reopens!
        if (isRuntimeSessionHealthy()) return
        val persisted = CursorFxStateStore.load(app)
        if (!persisted.activeOwned && !persisted.pendingRestore) return
        restoreSamsungCursor(app, reason = reason, forceRestore = true, disablePersistent = false)
    }

    suspend fun onDexDisconnected(context: Context) {
        val app = context.applicationContext ?: context
        ensureInitialized(app)
        val leaseSid = activeLeaseSessionId
        sessionGeneration.incrementAndGet()
        cancelRecoveryJob()
        activeLeaseSessionId = null
        activeSessionDisplayId = -1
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

    suspend fun prepareForTeardown(context: Context, reason: String, clearAllData: Boolean) = runtimeMutex.withLock {
        val app = context.applicationContext ?: context
        sessionGeneration.incrementAndGet()
        manualStopInEffect = true
        recoveryPolicy.reset()
        cancelCountdown()
        cancelRecoveryJob()
        cancelSizeLimitJob()
        stopSamsungSizeObserver()
        CursorFxRuntimeService.stop(app)
        val leaseSid = activeLeaseSessionId
        activeLeaseSessionId = null
        activeSessionDisplayId = -1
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

    /**
     * DEV.8 UI-only detach called when `MainActivity` is closed with X or recreated:
     * NEVER stops the active CursorFX overlay, sampler, visibility monitor, Shizuku lease,
     * Samsung size observer, or [CursorFxRuntimeService]! Only releases idle Shizuku binding
     * if CursorFX is completely inactive.
     */
    fun onUiHostDetached() {
        if (shouldKeepRuntimeAliveOnUiDestroy(
                runtimeActive = isRuntimeSessionHealthy(),
                runtimeServiceRunning = CursorFxRuntimeService.isRunning(),
            )
        ) {
            return
        }
        cancelCountdown()
        stopSamsungSizeObserver()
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

    private fun cancelRecoveryJob() {
        recoveryJob?.cancel()
        recoveryJob = null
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
