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
        val matchesPrev = settings.appliedSignature == signature ||
            (settings.mediaMode == WallpaperMediaMode.VIDEO &&
                settings.appliedSignature == null &&
                settings.appliedVideoUri == settings.videoUri &&
                settings.appliedScaleMode == mode.key &&
                settings.appliedAspectKey == aspectKey)
        val canReuseRemote = remoteState?.stagedExists == true &&
            remoteState.stagedSize > 0L &&
            matchesPrev

        if (canReuseRemote && remoteState.isManagedActive && !forceReapply) {
            lastVerifiedDisplayId = dexDisplayId
            return@withLock WallpaperApplyResult.Applied(remoteState.stagedSize, alreadyActive = true)
        }

        val stagingFile = cacheStagingFile(context)
        var stagedPath = ""
        var wroteLocalStaging = false
        var copiedSize = remoteState?.stagedSize ?: 0L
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
            val response = DexWallpaperProbeClient.applyActiveVideo(
                context = context,
                dexDisplayId = dexDisplayId,
                stagingPath = stagedPath,
                forceReapply = forceReapply,
            )
            DiagnosticLog.detail(
                context,
                "dexwallpaper",
                "media.apply",
                "ApplyActiveMedia",
                "$response | media=${settings.mediaMode.key} mode=${mode.key} aspect=$aspectKey",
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
                runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
                WallpaperApplyResult.Applied(sizeFromResp, alreadyActive = response.startsWith("OK:ALREADY_ACTIVE"))
            } else {
                lastErrorDetail = "APPLY_FAILED: $response | media=${settings.mediaMode.key} count=${settings.imageUris.size} mode=${mode.key} aspect=$aspectKey"
                WallpaperApplyResult.Error("APPLY_FAILED", response)
            }
        } catch (t: Throwable) {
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
            return@withLock WallpaperApplyResult.Error("NO_SHIZUKU", "Shizuku is not ready")
        }
        runCatching { DexWallpaperGuardClient.stop(context) }
        val response = DexWallpaperProbeClient.clearActiveVideo(context, onlyIfOwned)
        DiagnosticLog.detail(context, "dexwallpaper", "media.clear", "ClearActiveMedia", response)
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
                runCatching { DexWallpaperGuardClient.start(context, dexDisplayId) }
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
                runCatching { DexWallpaperGuardClient.stop(context) }
                runCatching {
                    val response = DexWallpaperProbeClient.clearActiveVideo(context, onlyIfOwned = true)
                    DiagnosticLog.detail(context, "dexwallpaper", "media.uninstall-cleanup", "UninstallCleanup", response)
                }
            }
            deleteLocalCacheFiles(context)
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
