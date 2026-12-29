package com.dexadvanced.dexwallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.Settings
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface WallpaperApplyResult {
    data class Applied(val sizeBytes: Long, val alreadyActive: Boolean) : WallpaperApplyResult
    data object Restored : WallpaperApplyResult
    data object Skipped : WallpaperApplyResult
    data class Error(val code: String, val detail: String) : WallpaperApplyResult
}

/** Compact non-error runtime diagnostics exported via BugReport observations (no private user paths). */
data class WallpaperRuntimeDiagnostics(
    val apiProfile: String = "unknown",
    val wallpaperState: String = "unknown",
    val lastAction: String = "idle",
    val lastLifecycleEvent: String = "init",
    val hostResumeCount: Int = 0,
    val policySummary: String = "",
    val manualRecoveryBefore: String = "none",
    val manualRecoveryAfter: String = "none",
    val manualRecoveryReason: String = "none",
    val lastFailureReason: String = "none",
)

/**
 * Coordinates scaling (Fit/Stretch video via GPU MediaCodec), multi-image smooth-crossfade
 * slideshow rendering, atomic handoff to Shizuku UID 2000, One UI version-gated guard lifecycle,
 * auto-apply on DeX connect, and safe restoration.
 */
object DexWallpaperController {
    private const val STAGING_FILENAME = "dexwallpaper_staging.mp4"
    private const val LEGACY_CACHE_FILENAME = "dexwp_poc.mp4"
    private const val BASELINE_FILENAME = "dwp_freeze_baseline.txt"
    private const val VERIFY_COOLDOWN_MS = 5_000L

    private val mutex = Mutex()
    private val legacyWatchdogChecked = AtomicBoolean(false)
    private val watchdogMayBeRunning = AtomicBoolean(false)
    private val resumeCounter = AtomicInteger(0)

    @Volatile
    private var lastVerifiedDisplayId: Int = -1

    @Volatile
    private var lastVerifyAttemptMs: Long = 0L

    @Volatile
    var lastErrorDetail: String? = null

    @Volatile
    var runtimeDiagnostics: WallpaperRuntimeDiagnostics = WallpaperRuntimeDiagnostics()
        private set

    fun resetSessionCache() {
        lastVerifiedDisplayId = -1
        lastVerifyAttemptMs = 0L
    }

    fun resetLegacyWatchdogCheck() {
        legacyWatchdogChecked.set(false)
    }

    fun recordLifecycleEvent(event: String, displayId: Int, isResume: Boolean = false) {
        val count = if (isResume) resumeCounter.incrementAndGet() else resumeCounter.get()
        updateDiagnostics {
            copy(
                lastLifecycleEvent = "$event(d=$displayId)",
                hostResumeCount = count,
            )
        }
    }

    fun onShizukuLost() {
        watchdogMayBeRunning.set(false)
        DexWallpaperGuardClient.clearCachedStatus()
    }

    /**
     * Reads the real live `Settings.Global.stay_awake_demo_enabled` value directly from Android Settings.
     * Never substitutes `StayAwakeJournal.lastKnownValue` when unreadable.
     */
    fun readLiveStayAwakeGlobal(context: Context): String = runCatching {
        val raw = Settings.Global.getString(
            (context.applicationContext ?: context).contentResolver,
            StayAwakeDemoPolicy.SETTING_KEY,
        )
        StayAwakeDemoPolicy.normalizeSettingValue(raw)
    }.getOrElse { "unreadable(${it.javaClass.simpleName})" }

    /**
     * Stops lingering legacy `:dwp_guard` processes (and on One UI 9+, any leftover `:dwp_guard_v2`
     * process from 0.2.4-dev.1) without spawning a new guard daemon.
     */
    private fun stopLegacyWatchdogOnceUsing(context: Context, service: IDexWallpaperProbe) {
        if (!legacyWatchdogChecked.compareAndSet(false, true)) return
        val hostPkg = (context.applicationContext ?: context).packageName
        val resp = runCatching { service.stopLegacyWatchdog(hostPkg) }
            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
        if (resp.startsWith("ERROR:") || resp.startsWith("BIND_") || resp.startsWith("IPC_") || resp.startsWith("SHIZUKU_")) {
            legacyWatchdogChecked.set(false)
            DiagnosticLog.detail(context, "dexwallpaper", "watchdog.stop-legacy-error", "LegacyWatchdog", resp)
        } else if (resp.startsWith("OK:STOPPED")) {
            DiagnosticLog.event("dexwallpaper", "watchdog.stop-legacy.ok")
            updateDiagnostics { copy(lastAction = "legacy_watchdog_stopped") }
        }
    }

    suspend fun stopLegacyWatchdogOnce(context: Context) = mutex.withLock {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock
        if (legacyWatchdogChecked.get()) return@withLock
        DexWallpaperProbeClient.withSession(context) { svc ->
            stopLegacyWatchdogOnceUsing(context, svc)
        }
    }

    /**
     * Safely stops the active `:dwp_guard_v2` daemon (270s periodic reset + fallback watchdog) before any
     * wallpaper change, disable, disconnect, package change, or uninstall.
     * On One UI 9+ (`>= 180000`) or unknown platform (`<= 0`), skips binding if no guard was started.
     */
    private suspend fun stopWatchdogSafely(context: Context, force: Boolean = false) {
        if (!WallpaperLogic.WATCHDOG_ENABLED) return
        val policy = OneUiPlaybackPolicy.resolveCurrent()
        if (!policy.shouldRunGuardDaemon && !watchdogMayBeRunning.get()) {
            return
        }
        if (!force && !watchdogMayBeRunning.get()) return
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            watchdogMayBeRunning.set(false)
            return
        }
        val resp = runCatching { DexWallpaperGuardClient.stop(context) }
            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
        watchdogMayBeRunning.set(false)
        if (resp.startsWith("OK:")) {
            DiagnosticLog.event("dexwallpaper", "watchdog.stop.ok")
        }
    }

    private suspend fun startWatchdogSafely(context: Context, dexDisplayId: Int) {
        val policy = OneUiPlaybackPolicy.resolveCurrent()
        updateDiagnostics { copy(policySummary = policy.toCompactSummary()) }
        if (!WallpaperLogic.WATCHDOG_ENABLED || !policy.shouldRunGuardDaemon || dexDisplayId <= 0) {
            watchdogMayBeRunning.set(false)
            return
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) return
        val resp = runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
        if (resp.startsWith("OK:")) {
            watchdogMayBeRunning.set(true)
            DiagnosticLog.event("dexwallpaper", "watchdog.start.ok")
            DexWallpaperGuardClient.lastStatusSnapshot()?.let { snap ->
                if (snap.api.isNotBlank() && snap.api != "unknown") {
                    updateDiagnostics { copy(apiProfile = snap.api) }
                }
            }
        } else if (resp.startsWith("SKIPPED:")) {
            watchdogMayBeRunning.set(false)
            updateDiagnostics { copy(lastFailureReason = resp) }
        } else if (resp.startsWith("ERROR:") || resp.startsWith("BIND_") || resp.startsWith("IPC_")) {
            watchdogMayBeRunning.set(false)
            updateDiagnostics { copy(lastFailureReason = resp) }
            DiagnosticLog.detail(context, "dexwallpaper", "watchdog.start-error", "WatchdogStart", "$resp | displayId=$dexDisplayId")
        }
    }

    suspend fun refreshWatchdogStatus(context: Context): GuardStatusSnapshot? {
        val policy = OneUiPlaybackPolicy.resolveCurrent()
        if (!WallpaperLogic.WATCHDOG_ENABLED || !policy.shouldRunGuardDaemon) {
            return null
        }
        if (!watchdogMayBeRunning.get()) {
            return DexWallpaperGuardClient.lastStatusSnapshot()
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return DexWallpaperGuardClient.lastStatusSnapshot()
        }
        val raw = runCatching { DexWallpaperGuardClient.readStatus(context) }.getOrNull()
        val parsed = GuardStatusSnapshot.parse(raw)
        if (parsed != null) {
            watchdogMayBeRunning.set(parsed.running)
            if (parsed.api.isNotBlank() && parsed.api != "unknown") {
                updateDiagnostics { copy(apiProfile = parsed.api) }
            }
        }
        return parsed ?: DexWallpaperGuardClient.lastStatusSnapshot()
    }

    private fun ensureStayAwakeEnabledUsing(
        context: Context,
        service: IDexWallpaperProbe,
    ): Pair<Boolean, String> {
        val existing = StayAwakeJournalStore.load(context)
        val rawRead = runCatching { service.readGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY) }
            .getOrElse { "ERROR:IPC:${it.javaClass.simpleName}:${it.message}" }
        val currentGlobal = StayAwakeDemoPolicy.parseReadResult(rawRead)
        if (currentGlobal == null) {
            StayAwakeJournalStore.save(
                context,
                existing.copy(
                    lastWriteResult = "error:read_failed($rawRead)",
                    recoveryStatus = if (existing.isPendingRestore) "pending_restore" else existing.recoveryStatus,
                ),
            )
            DiagnosticLog.detail(context, "dexwallpaper", "stay_awake.read-error", "StayAwakeDemo", rawRead)
            return false to "error:read_failed($rawRead)"
        }

        val plan = StayAwakeDemoPolicy.planEnable(existing, currentGlobal)
        if (!plan.shouldWrite) {
            StayAwakeJournalStore.save(context, plan.updatedJournal)
            return false to plan.updatedJournal.lastWriteResult
        }

        // Persist original value synchronously BEFORE writing Settings.Global so crash/reboot recovery is guaranteed.
        val savedBackup = StayAwakeJournalStore.save(context, plan.updatedJournal)
        if (!savedBackup) {
            return false to "error:journal_save_failed"
        }

        val writeResp = runCatching {
            service.writeGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY, StayAwakeDemoPolicy.TARGET_VALUE)
        }.getOrElse { "ERROR:IPC:${it.javaClass.simpleName}:${it.message}" }
        return if (writeResp.startsWith("OK:VERIFIED=${StayAwakeDemoPolicy.TARGET_VALUE}")) {
            StayAwakeJournalStore.save(
                context,
                plan.updatedJournal.copy(
                    lastKnownValue = StayAwakeDemoPolicy.TARGET_VALUE,
                    lastWriteResult = "ok:verified=1",
                    recoveryStatus = "active_owned",
                ),
            )
            DiagnosticLog.event("dexwallpaper", "stay_awake.enable.ok")
            plan.newlyClaimedOwnership to writeResp
        } else {
            val actualAfter = Regex("actual=([^|\\s]+)").find(writeResp)?.groupValues?.getOrNull(1)
                ?: StayAwakeDemoPolicy.parseReadResult(
                    runCatching { service.readGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY) }.getOrNull(),
                )
            val confirmedUnchanged = plan.newlyClaimedOwnership &&
                actualAfter != null &&
                actualAfter != StayAwakeDemoPolicy.TARGET_VALUE
            val failedJournal = if (confirmedUnchanged) {
                StayAwakeJournal(
                    hasBackup = false,
                    originalValue = "",
                    owned = false,
                    lastKnownValue = actualAfter.orEmpty(),
                    lastWriteResult = "error:$writeResp",
                    recoveryStatus = "write_failed",
                )
            } else {
                plan.updatedJournal.copy(
                    lastKnownValue = actualAfter ?: plan.updatedJournal.lastKnownValue,
                    lastWriteResult = "error:$writeResp",
                    recoveryStatus = "pending_restore",
                )
            }
            StayAwakeJournalStore.save(context, failedJournal)
            DiagnosticLog.detail(
                context,
                "dexwallpaper",
                "stay_awake.enable-error",
                "StayAwakeDemo",
                "orig=${plan.updatedJournal.originalValue} | $writeResp | actual=$actualAfter",
            )
            (plan.newlyClaimedOwnership && !confirmedUnchanged) to "error:$writeResp"
        }
    }

    private fun restoreStayAwakeIfOwnedUsing(
        context: Context,
        service: IDexWallpaperProbe,
        reason: String,
    ): String {
        val existing = StayAwakeJournalStore.load(context)
        if (!existing.isPendingRestore) {
            if (existing.hasBackup && !existing.owned) {
                StayAwakeJournalStore.save(
                    context,
                    StayAwakeJournal(
                        hasBackup = false,
                        originalValue = existing.originalValue,
                        owned = false,
                        lastKnownValue = existing.lastKnownValue,
                        lastWriteResult = "noop:not_owned",
                        recoveryStatus = "idle",
                    ),
                )
            }
            return "OK:NOT_OWNED"
        }

        val rawRead = runCatching { service.readGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY) }
            .getOrElse { "ERROR:IPC:${it.javaClass.simpleName}:${it.message}" }
        val currentGlobal = StayAwakeDemoPolicy.parseReadResult(rawRead)
        if (currentGlobal == null) {
            StayAwakeJournalStore.save(
                context,
                existing.copy(
                    lastWriteResult = "error:restore_read_failed($reason)",
                    recoveryStatus = "pending_restore",
                ),
            )
            DiagnosticLog.detail(context, "dexwallpaper", "stay_awake.restore-read-error", "StayAwakeDemo", "$reason | $rawRead")
            return "ERROR:READ_FAILED:$rawRead"
        }

        val plan = StayAwakeDemoPolicy.planRestore(existing, currentGlobal)
        return when (val action = plan.action) {
            StayAwakeRestoreAction.ClearJournalOnly -> {
                StayAwakeJournalStore.save(context, plan.updatedJournal)
                if (plan.reason == "external_change") {
                    DiagnosticLog.event("dexwallpaper", "stay_awake.restore.skipped-external")
                }
                "OK:${plan.reason}"
            }
            StayAwakeRestoreAction.DeleteGlobal -> {
                val resp = runCatching { service.deleteGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY) }
                    .getOrElse { "ERROR:IPC:${it.javaClass.simpleName}:${it.message}" }
                if (resp.startsWith("OK:DELETED")) {
                    StayAwakeJournalStore.save(
                        context,
                        StayAwakeJournal(
                            hasBackup = false,
                            originalValue = existing.originalValue,
                            owned = false,
                            lastKnownValue = StayAwakeDemoPolicy.NULL_SENTINEL,
                            lastWriteResult = "restored:deleted($reason)",
                            recoveryStatus = "restored",
                        ),
                    )
                    DiagnosticLog.event("dexwallpaper", "stay_awake.restore.ok")
                } else {
                    StayAwakeJournalStore.save(
                        context,
                        existing.copy(
                            lastWriteResult = "error:$resp($reason)",
                            recoveryStatus = "restore_failed",
                        ),
                    )
                    DiagnosticLog.detail(
                        context,
                        "dexwallpaper",
                        "stay_awake.restore-error",
                        "StayAwakeDemo",
                        "reason=$reason | orig=null | $resp",
                    )
                }
                resp
            }
            is StayAwakeRestoreAction.PutGlobal -> {
                val resp = runCatching { service.writeGlobalSetting(StayAwakeDemoPolicy.SETTING_KEY, action.value) }
                    .getOrElse { "ERROR:IPC:${it.javaClass.simpleName}:${it.message}" }
                if (resp.startsWith("OK:VERIFIED=${action.value}")) {
                    StayAwakeJournalStore.save(
                        context,
                        StayAwakeJournal(
                            hasBackup = false,
                            originalValue = existing.originalValue,
                            owned = false,
                            lastKnownValue = action.value,
                            lastWriteResult = "restored:put=${action.value}($reason)",
                            recoveryStatus = "restored",
                        ),
                    )
                    DiagnosticLog.event("dexwallpaper", "stay_awake.restore.ok")
                } else {
                    StayAwakeJournalStore.save(
                        context,
                        existing.copy(
                            lastWriteResult = "error:$resp($reason)",
                            recoveryStatus = "restore_failed",
                        ),
                    )
                    DiagnosticLog.detail(
                        context,
                        "dexwallpaper",
                        "stay_awake.restore-error",
                        "StayAwakeDemo",
                        "reason=$reason | orig=${action.value} | $resp",
                    )
                }
                resp
            }
        }
    }

    suspend fun restoreStayAwakeIfOwned(context: Context, reason: String): String = mutex.withLock {
        val existing = StayAwakeJournalStore.load(context)
        if (!existing.isPendingRestore) {
            if (existing.hasBackup && !existing.owned) {
                StayAwakeJournalStore.save(
                    context,
                    StayAwakeJournal(
                        hasBackup = false,
                        originalValue = existing.originalValue,
                        owned = false,
                        lastKnownValue = existing.lastKnownValue,
                        lastWriteResult = "noop:not_owned",
                        recoveryStatus = "idle",
                    ),
                )
            }
            return@withLock "OK:NOT_OWNED"
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            StayAwakeJournalStore.save(
                context,
                existing.copy(
                    lastWriteResult = "pending:no_shizuku($reason)",
                    recoveryStatus = "pending_restore",
                ),
            )
            return@withLock "ERROR:NO_SHIZUKU"
        }
        return@withLock when (val res = DexWallpaperProbeClient.withSession(context) { svc ->
            restoreStayAwakeIfOwnedUsing(context, svc, reason)
        }) {
            is ProbeSessionResult.Ok -> res.value
            is ProbeSessionResult.Error -> {
                StayAwakeJournalStore.save(
                    context,
                    existing.copy(
                        lastWriteResult = "error:${res.message}($reason)",
                        recoveryStatus = "pending_restore",
                    ),
                )
                "ERROR:${res.message}"
            }
        }
    }

    suspend fun onDexDisconnected(context: Context) = mutex.withLock {
        lastVerifiedDisplayId = -1
        val settingsEnabled = WallpaperPrefs.load(context).enabled
        val needsStopLegacy = !legacyWatchdogChecked.get()
        val needsRestore = StayAwakeJournalStore.load(context).isPendingRestore
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            watchdogMayBeRunning.set(false)
            if (needsRestore) markPendingRestoreIfOwned(context, "dex_disconnect_no_shizuku")
            return@withLock
        }
        if (watchdogMayBeRunning.get() || settingsEnabled || needsRestore) {
            stopWatchdogSafely(context, force = settingsEnabled || needsRestore)
        }
        if (needsStopLegacy || needsRestore) {
            DexWallpaperProbeClient.withSession(context) { svc ->
                stopLegacyWatchdogOnceUsing(context, svc)
                if (needsRestore) {
                    restoreStayAwakeIfOwnedUsing(context, svc, reason = "dex_disconnect")
                }
            }
        }
        DiagnosticLog.event("dexwallpaper", "dex.disconnected")
        updateDiagnostics { copy(lastAction = "dex_disconnected") }
    }

    suspend fun reconcileRecoveryIfNeeded(context: Context, dexDisplayId: Int, enabled: Boolean) = mutex.withLock {
        val pendingRestore = StayAwakeJournalStore.load(context).isPendingRestore
        val shouldRestore = pendingRestore && (!enabled || dexDisplayId <= 0)
        val shouldStopWatchdog = (!enabled || dexDisplayId <= 0) && (watchdogMayBeRunning.get() || pendingRestore)
        val needsLegacyStop = !legacyWatchdogChecked.get()
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            if (shouldRestore) {
                markPendingRestoreIfOwned(context, if (dexDisplayId <= 0) "dex_idle_no_shizuku" else "disabled_no_shizuku")
            }
            return@withLock
        }
        if (shouldStopWatchdog) {
            stopWatchdogSafely(context, force = pendingRestore)
        }
        if (!needsLegacyStop && !shouldRestore) return@withLock
        DexWallpaperProbeClient.withSession(context) { svc ->
            stopLegacyWatchdogOnceUsing(context, svc)
            if (shouldRestore) {
                val reason = if (dexDisplayId <= 0) "dex_idle_or_reboot" else "disabled_recovery"
                restoreStayAwakeIfOwnedUsing(context, svc, reason)
            }
        }
    }

    suspend fun prepareForPackageChange(context: Context) = mutex.withLock {
        resetSessionCache()
        val pendingRestore = StayAwakeJournalStore.load(context).isPendingRestore
        if (ShizukuAccess.status() == ShizukuStatus.READY) {
            stopWatchdogSafely(context, force = true)
            DexWallpaperProbeClient.withSession(context) { svc ->
                stopLegacyWatchdogOnceUsing(context, svc)
                if (pendingRestore) {
                    restoreStayAwakeIfOwnedUsing(context, svc, reason = "package_change")
                }
            }
        } else if (pendingRestore) {
            watchdogMayBeRunning.set(false)
            markPendingRestoreIfOwned(context, "package_change_no_shizuku")
        }
        resetLegacyWatchdogCheck()
        DexWallpaperProbeClient.releaseAndStop()
        DiagnosticLog.event("dexwallpaper", "package.prepare-change")
    }

    fun markPendingRestoreIfOwned(context: Context, reason: String) {
        val existing = StayAwakeJournalStore.load(context)
        if (existing.isPendingRestore) {
            StayAwakeJournalStore.save(
                context,
                existing.copy(
                    lastWriteResult = "pending:$reason",
                    recoveryStatus = "pending_restore",
                ),
            )
        }
    }

    fun cacheStagingFile(context: Context): File =
        File(context.externalCacheDir ?: context.cacheDir, STAGING_FILENAME)

    private fun baselineFile(context: Context): File =
        File(context.cacheDir, BASELINE_FILENAME)

    fun saveBaseline(context: Context, snapshot: FreezeSnapshot) {
        runCatching {
            baselineFile(context).writeText(FreezeDiagnostics.serializeSnapshot(snapshot))
        }
    }

    fun loadBaseline(context: Context): FreezeSnapshot? = runCatching {
        val f = baselineFile(context)
        if (!f.isFile || f.length() <= 0L) null else FreezeDiagnostics.deserializeSnapshot(f.readText())
    }.getOrNull()

    fun deleteLocalCacheFiles(context: Context) {
        val dir = context.externalCacheDir ?: context.cacheDir
        runCatching { File(dir, STAGING_FILENAME).delete() }
        runCatching { File(dir, LEGACY_CACHE_FILENAME).delete() }
        runCatching { baselineFile(context).delete() }
        StaticPreviewCache.clearAll()
    }

    fun hasSelectedMedia(settings: WallpaperSettings): Boolean = when (settings.mediaMode) {
        WallpaperMediaMode.VIDEO -> !settings.videoUri.isNullOrBlank()
        WallpaperMediaMode.IMAGES -> settings.imageUris.isNotEmpty()
    }

    suspend fun readState(context: Context): ActiveVideoState? {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return null
        val raw = DexWallpaperProbeClient.readActiveVideoState(context)
        if (!raw.contains("dexType=")) return null
        val parsed = WallpaperLogic.parseActiveVideoState(raw)
        recordStateDiagnostics(parsed)
        return parsed
    }

    suspend fun applySelectedVideo(
        context: Context,
        dexDisplayId: Int,
        settings: WallpaperSettings,
        forceReapply: Boolean = false,
        onProgress: ((Float?) -> Unit)? = null,
    ): WallpaperApplyResult = mutex.withLock {
        if (!hasSelectedMedia(settings)) {
            return@withLock WallpaperApplyResult.Error("NO_MEDIA", "No video or image selected")
        }
        if (dexDisplayId <= 0) {
            return@withLock WallpaperApplyResult.Error("NO_DEX", "DeX display not connected")
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return@withLock WallpaperApplyResult.Error("NO_SHIZUKU", "Shizuku is not ready")
        }

        val dexSnap = DexWallpaperAppProbe.activeDexDisplay(context)
        val targetW = dexSnap?.width?.takeIf { it > 0 } ?: 1920
        val targetH = dexSnap?.height?.takeIf { it > 0 } ?: 1080
        val aspectKey = WallpaperLogic.displayAspectKey(targetW, targetH)
        val mode = settings.scaleMode
        val signature = when (settings.mediaMode) {
            WallpaperMediaMode.VIDEO -> WallpaperLogic.videoCacheSignature(settings.videoUri!!, mode, aspectKey)
            WallpaperMediaMode.IMAGES -> WallpaperLogic.slideshowCacheSignature(
                settings.imageUris,
                mode,
                settings.slideIntervalSec,
                aspectKey,
            )
        }

        val remoteState = readState(context)
        val hadActiveManaged = remoteState?.isManagedActive == true
        val existingJournal = StayAwakeJournalStore.load(context)
        val matchesPrev = settings.appliedSignature == signature ||
            (settings.mediaMode == WallpaperMediaMode.VIDEO &&
                settings.appliedSignature == null &&
                settings.appliedVideoUri == settings.videoUri &&
                settings.appliedScaleMode == mode.key &&
                settings.appliedAspectKey == aspectKey)
        val canReuseRemote = remoteState?.stagedExists == true &&
            remoteState.stagedSize > 0L &&
            matchesPrev

        // Only take the alreadyActive shortcut when this session already recorded stay_awake_demo_enabled backup.
        // On DeX reconnect or upgrade from 0.2.2, we must set stay_awake_demo_enabled=1 before play() runs again.
        if (canReuseRemote && hadActiveManaged && !forceReapply && existingJournal.hasBackup) {
            lastVerifiedDisplayId = dexDisplayId
            startWatchdogSafely(context, dexDisplayId)
            DiagnosticLog.event("dexwallpaper", "media.apply.already-active")
            updateDiagnostics { copy(lastAction = "already_active(display=$dexDisplayId)") }
            return@withLock WallpaperApplyResult.Applied(remoteState?.stagedSize ?: 0L, alreadyActive = true)
        }

        val effectiveForceReapply = forceReapply || (canReuseRemote && hadActiveManaged && !existingJournal.hasBackup)
        val stagingFile = cacheStagingFile(context)
        var stagedPath = ""
        var wroteLocalStaging = false
        var copiedSize = remoteState?.stagedSize ?: 0L
        var newlyClaimedStayAwake = false
        try {
            // Stop active watchdog before mutating or replacing the video file/wallpaper.
            stopWatchdogSafely(context, force = hadActiveManaged)

            if (!canReuseRemote) {
                wroteLocalStaging = true
                copiedSize = withContext(Dispatchers.IO) {
                    when (settings.mediaMode) {
                        WallpaperMediaMode.IMAGES -> {
                            onProgress?.invoke(0f)
                            SlideshowRenderer.renderSlideshowMp4(
                                context = context,
                                imageUris = settings.imageUris.map { Uri.parse(it) },
                                outputFile = stagingFile,
                                targetWidth = targetW,
                                targetHeight = targetH,
                                scaleMode = mode,
                                intervalSec = settings.slideIntervalSec,
                                cancelled = AtomicBoolean(false),
                                onProgress = { frac -> onProgress?.invoke(frac) },
                            )
                        }
                        WallpaperMediaMode.VIDEO -> {
                            val uri = Uri.parse(settings.videoUri!!)
                            val needsTranscode = mode != WallpaperScaleMode.FILL &&
                                !isVideoAspectClose(context, uri, targetW, targetH)
                            if (needsTranscode) {
                                onProgress?.invoke(0f)
                                VideoScaleRenderer.renderScaledMp4(
                                    context = context,
                                    inputUri = uri,
                                    outputFile = stagingFile,
                                    targetWidth = targetW,
                                    targetHeight = targetH,
                                    mode = mode,
                                    cancelled = AtomicBoolean(false),
                                    onProgress = { frac -> onProgress?.invoke(frac) },
                                )
                            } else {
                                onProgress?.invoke(null)
                                context.contentResolver.openInputStream(uri)?.use { input ->
                                    stagingFile.outputStream().use { output -> input.copyTo(output) }
                                } ?: error("Cannot open video URI")
                                require(stagingFile.isFile && stagingFile.length() > 0L) { "Staged video is empty" }
                                stagingFile.length()
                            }
                        }
                    }
                }
                stagedPath = stagingFile.absolutePath
            }

            onProgress?.invoke(null)
            val sessionOutcome = DexWallpaperProbeClient.withSession(context) { svc ->
                // Stop any lingering legacy 0.2.2 watchdog (:dwp_guard) without touching :dwp_guard_v2.
                stopLegacyWatchdogOnceUsing(context, svc)

                // Set stay_awake_demo_enabled=1 and verify BEFORE initializing Samsung native video wallpaper.
                val (claimed, _) = ensureStayAwakeEnabledUsing(context, svc)
                newlyClaimedStayAwake = claimed

                val resp = svc.applyActiveVideo(dexDisplayId, stagedPath, effectiveForceReapply)
                if (!resp.startsWith("OK:ALREADY_ACTIVE") && !resp.startsWith("OK:APPLIED")) {
                    if (newlyClaimedStayAwake || !hadActiveManaged) {
                        restoreStayAwakeIfOwnedUsing(context, svc, reason = "apply_failed")
                    }
                }
                resp
            }
            val response = when (sessionOutcome) {
                is ProbeSessionResult.Ok -> sessionOutcome.value
                is ProbeSessionResult.Error -> {
                    if (newlyClaimedStayAwake) {
                        markPendingRestoreIfOwned(context, "apply_session_error")
                    }
                    sessionOutcome.message
                }
            }

            extractField(response, "api")?.let { api ->
                updateDiagnostics { copy(apiProfile = api) }
            }

            if (response.startsWith("OK:ALREADY_ACTIVE") || response.startsWith("OK:APPLIED")) {
                lastVerifiedDisplayId = dexDisplayId
                lastErrorDetail = null
                val sizeFromResp = Regex("size=(\\d+)").find(response)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: copiedSize
                val applyMode = extractField(response, "mode") ?: if (response.startsWith("OK:ALREADY_ACTIVE")) "already_active" else "direct"
                val afterType = extractField(response, "type").orEmpty()
                val afterTypeStatus = extractField(response, "typeStatus").orEmpty()
                val afterTypeSig = extractField(response, "typeSig").orEmpty()
                WallpaperPrefs.save(
                    context,
                    settings.copy(
                        enabled = true,
                        appliedVideoUri = if (settings.mediaMode == WallpaperMediaMode.VIDEO) settings.videoUri else null,
                        appliedVideoSize = sizeFromResp,
                        appliedScaleMode = mode.key,
                        appliedAspectKey = aspectKey,
                        appliedSignature = signature,
                    ),
                )
                DiagnosticLog.event("dexwallpaper", "media.apply.ok.$applyMode")
                updateDiagnostics {
                    copy(
                        wallpaperState = "ownership=MANAGED_ACTIVE,type=$afterType($afterTypeStatus:$afterTypeSig),apply=$applyMode",
                        lastAction = "apply_ok($applyMode,media=${settings.mediaMode.key},mode=${mode.key},aspect=$aspectKey)",
                    )
                }
                startWatchdogSafely(context, dexDisplayId)
                WallpaperApplyResult.Applied(sizeFromResp, alreadyActive = response.startsWith("OK:ALREADY_ACTIVE"))
            } else {
                val errSummary = "$response | media=${settings.mediaMode.key} count=${settings.imageUris.size} mode=${mode.key} aspect=$aspectKey | watchdog=${WallpaperLogic.WATCHDOG_ENABLED} | bind=${DexWallpaperProbeClient.lastBindDiagnostic()}"
                lastErrorDetail = "APPLY_FAILED: $errSummary"
                updateDiagnostics { copy(lastAction = "apply_failed(${response.substringBefore('|').take(48)})") }
                DiagnosticLog.detail(context, "dexwallpaper", "media.apply-error", "ApplyActiveMedia", errSummary)
                WallpaperApplyResult.Error("APPLY_FAILED", response)
            }
        } catch (t: Throwable) {
            if ((newlyClaimedStayAwake || !hadActiveManaged) && ShizukuAccess.status() == ShizukuStatus.READY) {
                runCatching {
                    DexWallpaperProbeClient.withSession(context) { svc ->
                        restoreStayAwakeIfOwnedUsing(context, svc, reason = "apply_exception")
                    }
                }
            }
            val msg = "${t.javaClass.simpleName}: ${t.message} | media=${settings.mediaMode.key} count=${settings.imageUris.size} mode=${mode.key} aspect=$aspectKey"
            lastErrorDetail = "RENDER_FAILED: $msg"
            updateDiagnostics { copy(lastAction = "render_failed(${t.javaClass.simpleName})") }
            DiagnosticLog.detail(context, "dexwallpaper", "media.render-error", "RenderError", msg)
            WallpaperApplyResult.Error("RENDER_FAILED", msg)
        } finally {
            onProgress?.invoke(null)
            if (wroteLocalStaging) {
                runCatching { stagingFile.delete() }
            }
        }
    }

    suspend fun restoreDefaultDexWallpaper(
        context: Context,
        onlyIfOwned: Boolean,
    ): WallpaperApplyResult = mutex.withLock {
        lastVerifiedDisplayId = -1
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            watchdogMayBeRunning.set(false)
            markPendingRestoreIfOwned(context, "disable_no_shizuku")
            return@withLock WallpaperApplyResult.Error("NO_SHIZUKU", "Shizuku is not ready")
        }
        stopWatchdogSafely(context, force = true)
        val sessionOutcome = DexWallpaperProbeClient.withSession(context) { svc ->
            stopLegacyWatchdogOnceUsing(context, svc)
            val clearResp = svc.clearActiveVideo(onlyIfOwned)
            if (clearResp.startsWith("OK:")) {
                DiagnosticLog.event("dexwallpaper", "media.clear.ok")
                updateDiagnostics { copy(wallpaperState = "cleared", lastAction = clearResp.substringBefore('|')) }
            } else {
                DiagnosticLog.detail(context, "dexwallpaper", "media.clear-error", "ClearActiveMedia", clearResp)
                updateDiagnostics { copy(lastAction = "clear_failed(${clearResp.substringBefore('|').take(48)})") }
            }
            restoreStayAwakeIfOwnedUsing(context, svc, reason = "disable")
            clearResp
        }
        val response = when (sessionOutcome) {
            is ProbeSessionResult.Ok -> sessionOutcome.value
            is ProbeSessionResult.Error -> {
                markPendingRestoreIfOwned(context, "disable_session_error")
                DiagnosticLog.detail(context, "dexwallpaper", "media.clear-error", "ClearActiveMedia", sessionOutcome.message)
                sessionOutcome.message
            }
        }
        deleteLocalCacheFiles(context)
        if (response.startsWith("OK:")) {
            WallpaperApplyResult.Restored
        } else {
            WallpaperApplyResult.Error("CLEAR_FAILED", response)
        }
    }

    suspend fun recoverActiveVideo(
        context: Context,
        dexDisplayId: Int,
        preferNoClear: Boolean = true,
        reason: String = "manual_or_resume",
    ): String = mutex.withLock {
        val policy = OneUiPlaybackPolicy.resolveCurrent()
        if (!WallpaperLogic.WATCHDOG_ENABLED || policy.mode != OneUiPlaybackMode.PRE_ONE_UI_9_COMPAT) {
            return@withLock "SKIPPED:${policy.reason}"
        }
        if (dexDisplayId <= 0) return@withLock "ERROR:NO_DEX_DISPLAY"
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock "ERROR:NO_SHIZUKU"

        val beforeState = readState(context)
        val guardBefore = DexWallpaperGuardClient.lastStatusSnapshot()
        stopWatchdogSafely(context, force = true)

        val response = DexWallpaperProbeClient.recoverActiveVideo(
            context = context,
            dexDisplayId = dexDisplayId,
            preferNoClear = preferNoClear,
        )
        val beforeDesc = "type=${beforeState?.dexType ?: -1}(${beforeState?.dexTypeStatus ?: "unknown"}),layer=${guardBefore?.layer.orEmpty()},frames=${guardBefore?.frames ?: 0},ns=${guardBefore?.presentNs ?: "none"}"
        if (response.startsWith("OK:")) {
            lastVerifiedDisplayId = dexDisplayId
            lastVerifyAttemptMs = System.currentTimeMillis()
            lastErrorDetail = null
            val afterType = extractField(response, "afterType").orEmpty()
            val afterStatus = extractField(response, "typeStatus").orEmpty()
            val confirmed = extractField(response, "confirmed") ?: "false"
            val afterLayer = extractField(response, "layer").orEmpty()
            val afterFrames = extractField(response, "frames").orEmpty()
            val afterNs = extractField(response, "ns").orEmpty()
            extractField(response, "api")?.let { api -> updateDiagnostics { copy(apiProfile = api) } }
            DiagnosticLog.event("dexwallpaper", "media.recover.ok")
            updateDiagnostics {
                copy(
                    manualRecoveryReason = reason,
                    manualRecoveryBefore = beforeDesc,
                    manualRecoveryAfter = "${response.substringBefore('|')},confirmed=$confirmed,type=$afterType($afterStatus),layer=$afterLayer,frames=$afterFrames,ns=$afterNs",
                    lastFailureReason = "none",
                    lastAction = "recover_ok($reason)",
                )
            }
            startWatchdogSafely(context, dexDisplayId)
        } else {
            lastErrorDetail = "RECOVER_FAILED: $response"
            updateDiagnostics {
                copy(
                    manualRecoveryReason = reason,
                    manualRecoveryBefore = beforeDesc,
                    manualRecoveryAfter = "failed:${response.substringBefore('|')}",
                    lastFailureReason = response.substringBefore('|'),
                    lastAction = "recover_failed($reason)",
                )
            }
            DiagnosticLog.detail(
                context,
                "dexwallpaper",
                "media.recover-error",
                "RecoverActiveMedia",
                "$response | reason=$reason preferNoClear=$preferNoClear displayId=$dexDisplayId",
            )
            startWatchdogSafely(context, dexDisplayId)
        }
        response
    }

    suspend fun ensureAppliedIfNeeded(
        context: Context,
        dexDisplayId: Int,
        forceVerify: Boolean = false,
    ): WallpaperApplyResult {
        if (dexDisplayId <= 0) {
            resetSessionCache()
            return WallpaperApplyResult.Skipped
        }
        val settings = WallpaperPrefs.load(context)
        val shouldRun = WallpaperLogic.shouldAutoApply(
            enabled = settings.enabled,
            autoApply = settings.autoApply,
            hasVideo = hasSelectedMedia(settings),
            dexDisplayId = dexDisplayId,
            shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY,
            alreadyActiveOnDeX = false,
        )
        if (!shouldRun) return WallpaperApplyResult.Skipped

        if (dexDisplayId == lastVerifiedDisplayId) {
            if (!forceVerify) return WallpaperApplyResult.Skipped
            val now = System.currentTimeMillis()
            if (now - lastVerifyAttemptMs < VERIFY_COOLDOWN_MS) {
                return WallpaperApplyResult.Skipped
            }
            lastVerifyAttemptMs = now
            val remote = readState(context) ?: return WallpaperApplyResult.Skipped
            when (remote.ownership) {
                WallpaperOwnership.MANAGED_ACTIVE -> {
                    val policy = OneUiPlaybackPolicy.resolveCurrent()
                    if (!policy.shouldRunGuardDaemon) {
                        // One UI 9+ (or unknown platform): preserve continuous native playback with zero restarts or watchdog.
                        return WallpaperApplyResult.Skipped
                    }
                    val guardSnap = refreshWatchdogStatus(context)
                    if (guardSnap == null || !guardSnap.running) {
                        startWatchdogSafely(context, dexDisplayId)
                    } else if (shouldRecoverOnHostResume(guardSnap)) {
                        // On One UI < 9, recover via CLEAR + REAPPLY if watchdog reported a stall or hit its cap.
                        val res = recoverActiveVideo(
                            context = context,
                            dexDisplayId = dexDisplayId,
                            preferNoClear = false,
                            reason = "host_resume:${guardSnap.note}",
                        )
                        if (res.startsWith("OK:")) {
                            return WallpaperApplyResult.Applied(remote.stagedSize, alreadyActive = false)
                        }
                    }
                    return WallpaperApplyResult.Skipped
                }
                WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE -> {
                    // Never loop re-applying on every host resume if the firmware API cannot verify ownership.
                    return WallpaperApplyResult.Skipped
                }
                WallpaperOwnership.NOT_MANAGED -> {
                    // Fall through to re-apply cleanly.
                }
            }
        }
        lastVerifyAttemptMs = System.currentTimeMillis()
        return applySelectedVideo(context, dexDisplayId, settings, forceReapply = false)
    }

    internal fun shouldRecoverOnHostResume(
        guardSnap: GuardStatusSnapshot?,
        policy: PlaybackPolicyDecision = OneUiPlaybackPolicy.resolveCurrent(),
    ): Boolean {
        if (!policy.shouldRunGuardDaemon || guardSnap == null) return false
        return guardSnap.playback.equals(PlaybackCheckStatus.STALLED.name, ignoreCase = true) ||
            guardSnap.note.startsWith("paused:max_unconfirmed") ||
            guardSnap.note.startsWith("paused:max_reset_failures") ||
            guardSnap.note.startsWith("recovered:ERROR:") ||
            guardSnap.note.startsWith("recovered_unconfirmed:")
    }

    suspend fun cleanupForRemoval(context: Context) {
        mutex.withLock {
            lastVerifiedDisplayId = -1
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                stopWatchdogSafely(context, force = true)
                runCatching {
                    DexWallpaperProbeClient.withSession(context) { svc ->
                        stopLegacyWatchdogOnceUsing(context, svc)
                        val response = runCatching { svc.clearActiveVideo(true) }
                            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
                        if (response.startsWith("OK:")) {
                            DiagnosticLog.event("dexwallpaper", "media.uninstall-cleanup.ok")
                        } else {
                            DiagnosticLog.detail(context, "dexwallpaper", "media.uninstall-cleanup-error", "UninstallCleanup", response)
                        }
                        restoreStayAwakeIfOwnedUsing(context, svc, reason = "uninstall")
                    }
                }
            } else {
                watchdogMayBeRunning.set(false)
                markPendingRestoreIfOwned(context, "uninstall_no_shizuku")
            }
            DexWallpaperProbeClient.releaseAndStop()
            deleteLocalCacheFiles(context)
            if (!StayAwakeJournalStore.load(context).isPendingRestore) {
                StayAwakeJournalStore.clearAll(context)
            }
            WallpaperPrefs.clearAll(context)
        }
    }

    private fun recordStateDiagnostics(state: ActiveVideoState) {
        val pathTag = when {
            WallpaperLogic.isManagedVideoPath(state.videoPath) -> "managed"
            state.videoPath.isNullOrBlank() -> "empty"
            else -> "other"
        }
        updateDiagnostics {
            copy(
                apiProfile = state.apiProfile.ifBlank { apiProfile },
                wallpaperState = "ownership=${state.ownership.name},type=${state.dexType}(${state.dexTypeStatus}:${state.dexTypeSignature}),path=$pathTag(${state.videoPathStatus})",
            )
        }
    }

    private fun updateDiagnostics(transform: WallpaperRuntimeDiagnostics.() -> WallpaperRuntimeDiagnostics) {
        runtimeDiagnostics = runtimeDiagnostics.transform()
    }

    private fun extractField(response: String, key: String): String? {
        for (part in response.split('|')) {
            val idx = part.indexOf('=')
            if (idx > 0 && part.substring(0, idx).trim() == key) {
                return part.substring(idx + 1).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun isVideoAspectClose(context: Context, uri: Uri, targetW: Int, targetH: Int): Boolean {
        if (targetW <= 0 || targetH <= 0) return false
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context.applicationContext, uri)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return false
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return false
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) return false
            val effW = if (((rot % 360) + 360) % 360 in setOf(90, 270)) h.toFloat() else w.toFloat()
            val effH = if (((rot % 360) + 360) % 360 in setOf(90, 270)) w.toFloat() else h.toFloat()
            val videoAspect = effW / effH
            val targetAspect = targetW.toFloat() / targetH.toFloat()
            abs(videoAspect - targetAspect) / targetAspect <= 0.02f
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { retriever.release() }
        }
    }
}
