package com.dexadvanced.dexwallpaper

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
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

/**
 * Coordinates scaling (Fit/Stretch video via GPU MediaCodec), multi-image smooth-crossfade
 * slideshow rendering, atomic handoff to Shizuku UID 2000, auto-apply on DeX connect, and safe restoration.
 */
object DexWallpaperController {
    private const val STAGING_FILENAME = "dexwallpaper_staging.mp4"
    private const val LEGACY_CACHE_FILENAME = "dexwp_poc.mp4"
    private const val BASELINE_FILENAME = "dwp_freeze_baseline.txt"
    private const val VERIFY_COOLDOWN_MS = 5_000L

    private val mutex = Mutex()
    private val legacyWatchdogChecked = AtomicBoolean(false)

    @Volatile
    private var lastVerifiedDisplayId: Int = -1

    @Volatile
    private var lastVerifyAttemptMs: Long = 0L

    @Volatile
    var lastErrorDetail: String? = null

    fun resetSessionCache() {
        lastVerifiedDisplayId = -1
        lastVerifyAttemptMs = 0L
    }

    fun resetLegacyWatchdogCheck() {
        legacyWatchdogChecked.set(false)
    }

    private fun stopLegacyWatchdogOnceUsing(context: Context, service: IDexWallpaperProbe) {
        if (!legacyWatchdogChecked.compareAndSet(false, true)) return
        val hostPkg = (context.applicationContext ?: context).packageName
        val resp = runCatching { service.stopLegacyWatchdog(hostPkg) }
            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
        if (resp.startsWith("ERROR:") || resp.startsWith("BIND_") || resp.startsWith("IPC_") || resp.startsWith("SHIZUKU_")) {
            legacyWatchdogChecked.set(false)
        } else if (resp.startsWith("OK:STOPPED")) {
            DiagnosticLog.detail(context, "dexwallpaper", "watchdog.stop-legacy", "LegacyWatchdog", resp)
        }
    }

    suspend fun stopLegacyWatchdogOnce(context: Context) = mutex.withLock {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock
        if (legacyWatchdogChecked.get()) return@withLock
        DexWallpaperProbeClient.withSession(context) { svc ->
            stopLegacyWatchdogOnceUsing(context, svc)
        }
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
            DiagnosticLog.detail(
                context,
                "dexwallpaper",
                "stay_awake.enable",
                "StayAwakeDemo",
                "orig=${plan.updatedJournal.originalValue} | $writeResp | owned=true",
            )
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
                    DiagnosticLog.detail(
                        context,
                        "dexwallpaper",
                        "stay_awake.restore-skipped",
                        "StayAwakeDemo",
                        "reason=$reason | orig=${existing.originalValue} | current=$currentGlobal | external_change",
                    )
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
                    DiagnosticLog.detail(
                        context,
                        "dexwallpaper",
                        "stay_awake.restore",
                        "StayAwakeDemo",
                        "reason=$reason | orig=null | $resp",
                    )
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
                    DiagnosticLog.detail(
                        context,
                        "dexwallpaper",
                        "stay_awake.restore",
                        "StayAwakeDemo",
                        "reason=$reason | orig=${action.value} | $resp",
                    )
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
        val needsStopWatchdog = !legacyWatchdogChecked.get()
        val needsRestore = StayAwakeJournalStore.load(context).isPendingRestore
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            if (needsRestore) markPendingRestoreIfOwned(context, "dex_disconnect_no_shizuku")
            return@withLock
        }
        if (needsStopWatchdog || needsRestore) {
            DexWallpaperProbeClient.withSession(context) { svc ->
                stopLegacyWatchdogOnceUsing(context, svc)
                if (needsRestore) {
                    restoreStayAwakeIfOwnedUsing(context, svc, reason = "dex_disconnect")
                }
            }
        }
    }

    suspend fun reconcileRecoveryIfNeeded(context: Context, dexDisplayId: Int, enabled: Boolean) = mutex.withLock {
        val pendingRestore = StayAwakeJournalStore.load(context).isPendingRestore
        val shouldRestore = pendingRestore && (!enabled || dexDisplayId <= 0)
        val needsWatchdogStop = !legacyWatchdogChecked.get()
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            if (shouldRestore) {
                markPendingRestoreIfOwned(context, if (dexDisplayId <= 0) "dex_idle_no_shizuku" else "disabled_no_shizuku")
            }
            return@withLock
        }
        if (!needsWatchdogStop && !shouldRestore) return@withLock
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
            DexWallpaperProbeClient.withSession(context) { svc ->
                stopLegacyWatchdogOnceUsing(context, svc)
                if (pendingRestore) {
                    restoreStayAwakeIfOwnedUsing(context, svc, reason = "package_change")
                }
            }
        } else if (pendingRestore) {
            markPendingRestoreIfOwned(context, "package_change_no_shizuku")
        }
        resetLegacyWatchdogCheck()
        DexWallpaperProbeClient.releaseAndStop()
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
    }

    fun hasSelectedMedia(settings: WallpaperSettings): Boolean = when (settings.mediaMode) {
        WallpaperMediaMode.VIDEO -> !settings.videoUri.isNullOrBlank()
        WallpaperMediaMode.IMAGES -> settings.imageUris.isNotEmpty()
    }

    suspend fun readState(context: Context): ActiveVideoState? {
        if (ShizukuAccess.status() != ShizukuStatus.READY) return null
        val raw = DexWallpaperProbeClient.readActiveVideoState(context)
        if (!raw.contains("dexType=")) return null
        return WallpaperLogic.parseActiveVideoState(raw)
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
            return@withLock WallpaperApplyResult.Applied(remoteState?.stagedSize ?: 0L, alreadyActive = true)
        }

        val effectiveForceReapply = forceReapply || (canReuseRemote && hadActiveManaged && !existingJournal.hasBackup)
        val stagingFile = cacheStagingFile(context)
        var stagedPath = ""
        var wroteLocalStaging = false
        var copiedSize = remoteState?.stagedSize ?: 0L
        var newlyClaimedStayAwake = false
        try {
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
                // Stop any lingering legacy 0.2.2 watchdog before applying, without spawning DexWallpaperGuardService.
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
            DiagnosticLog.detail(
                context,
                "dexwallpaper",
                "media.apply",
                "ApplyActiveMedia",
                "$response | media=${settings.mediaMode.key} mode=${mode.key} aspect=$aspectKey | watchdog=${WallpaperLogic.WATCHDOG_ENABLED} | bind=${DexWallpaperProbeClient.lastBindDiagnostic()}",
            )

            if (response.startsWith("OK:ALREADY_ACTIVE") || response.startsWith("OK:APPLIED")) {
                lastVerifiedDisplayId = dexDisplayId
                lastErrorDetail = null
                val sizeFromResp = Regex("size=(\\d+)").find(response)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: copiedSize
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
                if (WallpaperLogic.WATCHDOG_ENABLED) {
                    runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
                }
                WallpaperApplyResult.Applied(sizeFromResp, alreadyActive = response.startsWith("OK:ALREADY_ACTIVE"))
            } else {
                lastErrorDetail = "APPLY_FAILED: $response | media=${settings.mediaMode.key} count=${settings.imageUris.size} mode=${mode.key} aspect=$aspectKey | bind=${DexWallpaperProbeClient.lastBindDiagnostic()}"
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
            markPendingRestoreIfOwned(context, "disable_no_shizuku")
            return@withLock WallpaperApplyResult.Error("NO_SHIZUKU", "Shizuku is not ready")
        }
        val sessionOutcome = DexWallpaperProbeClient.withSession(context) { svc ->
            stopLegacyWatchdogOnceUsing(context, svc)
            val clearResp = svc.clearActiveVideo(onlyIfOwned)
            DiagnosticLog.detail(context, "dexwallpaper", "media.clear", "ClearActiveMedia", clearResp)
            restoreStayAwakeIfOwnedUsing(context, svc, reason = "disable")
            clearResp
        }
        val response = when (sessionOutcome) {
            is ProbeSessionResult.Ok -> sessionOutcome.value
            is ProbeSessionResult.Error -> {
                markPendingRestoreIfOwned(context, "disable_session_error")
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
    ): String = mutex.withLock {
        if (!WallpaperLogic.WATCHDOG_ENABLED) {
            return@withLock "SKIPPED:WATCHDOG_DISABLED"
        }
        if (dexDisplayId <= 0) return@withLock "ERROR:NO_DEX_DISPLAY"
        if (ShizukuAccess.status() != ShizukuStatus.READY) return@withLock "ERROR:NO_SHIZUKU"
        val response = DexWallpaperProbeClient.recoverActiveVideo(
            context = context,
            dexDisplayId = dexDisplayId,
            preferNoClear = preferNoClear,
        )
        DiagnosticLog.detail(
            context,
            "dexwallpaper",
            "media.recover",
            "RecoverActiveMedia",
            "$response | preferNoClear=$preferNoClear displayId=$dexDisplayId",
        )
        if (response.startsWith("OK:")) {
            lastVerifiedDisplayId = dexDisplayId
            lastVerifyAttemptMs = System.currentTimeMillis()
            lastErrorDetail = null
            runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
        } else {
            lastErrorDetail = "RECOVER_FAILED: $response"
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
            if (remote.isManagedActive) {
                if (WallpaperLogic.WATCHDOG_ENABLED) {
                    runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
                }
                // Never auto-restart/reapply when video is already managed (preserves frozen state for inspection).
                return WallpaperApplyResult.Skipped
            }
        }
        lastVerifyAttemptMs = System.currentTimeMillis()
        return applySelectedVideo(context, dexDisplayId, settings, forceReapply = false)
    }

    suspend fun cleanupForRemoval(context: Context) {
        mutex.withLock {
            lastVerifiedDisplayId = -1
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                runCatching {
                    DexWallpaperProbeClient.withSession(context) { svc ->
                        stopLegacyWatchdogOnceUsing(context, svc)
                        val response = runCatching { svc.clearActiveVideo(true) }
                            .getOrElse { "ERROR:${it.javaClass.simpleName}:${it.message}" }
                        DiagnosticLog.detail(context, "dexwallpaper", "media.uninstall-cleanup", "UninstallCleanup", response)
                        restoreStayAwakeIfOwnedUsing(context, svc, reason = "uninstall")
                    }
                }
            } else {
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
