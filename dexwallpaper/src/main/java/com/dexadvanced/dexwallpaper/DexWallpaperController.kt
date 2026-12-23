package com.dexadvanced.dexwallpaper

import android.content.Context
import android.net.Uri
import com.dexadvanced.shizuku.DiagnosticLog
import com.dexadvanced.shizuku.ShizukuAccess
import com.dexadvanced.shizuku.ShizukuStatus
import java.io.File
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
 * Coordinates staging, atomic handoff to Shizuku UID 2000, auto-apply on DeX connect,
 * and safe restoration on disable or module removal.
 */
object DexWallpaperController {
    private const val STAGING_FILENAME = "dexwallpaper_staging.mp4"
    private const val LEGACY_CACHE_FILENAME = "dexwp_poc.mp4"

    private val mutex = Mutex()

    @Volatile
    private var lastVerifiedDisplayId: Int = -1

    fun resetSessionCache() {
        lastVerifiedDisplayId = -1
    }

    fun cacheStagingFile(context: Context): File =
        File(context.externalCacheDir ?: context.cacheDir, STAGING_FILENAME)

    fun deleteLocalCacheFiles(context: Context) {
        val dir = context.externalCacheDir ?: context.cacheDir
        runCatching { File(dir, STAGING_FILENAME).delete() }
        runCatching { File(dir, LEGACY_CACHE_FILENAME).delete() }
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
    ): WallpaperApplyResult = mutex.withLock {
        val uriStr = settings.videoUri?.takeIf { it.isNotBlank() }
            ?: return@withLock WallpaperApplyResult.Error("NO_VIDEO", "No video selected")
        if (dexDisplayId <= 0) {
            return@withLock WallpaperApplyResult.Error("NO_DEX", "DeX display not connected")
        }
        if (ShizukuAccess.status() != ShizukuStatus.READY) {
            return@withLock WallpaperApplyResult.Error("NO_SHIZUKU", "Shizuku is not ready")
        }

        val remoteState = readState(context)
        val canReuseRemote = remoteState?.stagedExists == true &&
            remoteState.stagedSize > 0L &&
            settings.appliedVideoUri == uriStr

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
                    val uri = Uri.parse(uriStr)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        stagingFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: error("Cannot open video URI")
                    require(stagingFile.isFile && stagingFile.length() > 0L) { "Staged video is empty" }
                    stagingFile.length()
                }
                stagedPath = stagingFile.absolutePath
            }

            val response = DexWallpaperProbeClient.applyActiveVideo(
                context = context,
                dexDisplayId = dexDisplayId,
                stagingPath = stagedPath,
                forceReapply = forceReapply,
            )
            DiagnosticLog.detail(context, "dexwallpaper", "video.apply", "ApplyActiveVideo", response)

            if (response.startsWith("OK:ALREADY_ACTIVE")) {
                lastVerifiedDisplayId = dexDisplayId
                val updated = settings.copy(
                    enabled = true,
                    appliedVideoUri = uriStr,
                    appliedVideoSize = copiedSize,
                )
                WallpaperPrefs.save(context, updated)
                WallpaperApplyResult.Applied(copiedSize, alreadyActive = true)
            } else if (response.startsWith("OK:APPLIED")) {
                lastVerifiedDisplayId = dexDisplayId
                val sizeFromResp = Regex("size=(\\d+)").find(response)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: copiedSize
                val updated = settings.copy(
                    enabled = true,
                    appliedVideoUri = uriStr,
                    appliedVideoSize = sizeFromResp,
                )
                WallpaperPrefs.save(context, updated)
                WallpaperApplyResult.Applied(sizeFromResp, alreadyActive = false)
            } else {
                WallpaperApplyResult.Error("APPLY_FAILED", response)
            }
        } catch (t: Throwable) {
            WallpaperApplyResult.Error("COPY_FAILED", "${t.javaClass.simpleName}: ${t.message}")
        } finally {
            // Avoid keeping a duplicate or partial copy of large videos in app cache.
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
        val response = DexWallpaperProbeClient.clearActiveVideo(context, onlyIfOwned)
        DiagnosticLog.detail(context, "dexwallpaper", "video.clear", "ClearActiveVideo", response)
        deleteLocalCacheFiles(context)
        if (response.startsWith("OK:")) {
            WallpaperApplyResult.Restored
        } else {
            WallpaperApplyResult.Error("CLEAR_FAILED", response)
        }
    }

    suspend fun ensureAppliedIfNeeded(context: Context, dexDisplayId: Int): WallpaperApplyResult {
        if (dexDisplayId <= 0) {
            lastVerifiedDisplayId = -1
            return WallpaperApplyResult.Skipped
        }
        if (dexDisplayId == lastVerifiedDisplayId) {
            return WallpaperApplyResult.Skipped
        }
        val settings = WallpaperPrefs.load(context)
        val shouldRun = WallpaperLogic.shouldAutoApply(
            enabled = settings.enabled,
            autoApply = settings.autoApply,
            hasVideo = !settings.videoUri.isNullOrBlank(),
            dexDisplayId = dexDisplayId,
            shizukuReady = ShizukuAccess.status() == ShizukuStatus.READY,
            alreadyActiveOnDeX = false,
        )
        if (!shouldRun) return WallpaperApplyResult.Skipped
        return applySelectedVideo(context, dexDisplayId, settings, forceReapply = false)
    }

    suspend fun cleanupForRemoval(context: Context) {
        mutex.withLock {
            lastVerifiedDisplayId = -1
            if (ShizukuAccess.status() == ShizukuStatus.READY) {
                runCatching {
                    val response = DexWallpaperProbeClient.clearActiveVideo(context, onlyIfOwned = true)
                    DiagnosticLog.detail(context, "dexwallpaper", "video.uninstall-cleanup", "UninstallCleanup", response)
                }
            }
            deleteLocalCacheFiles(context)
            WallpaperPrefs.clearAll(context)
        }
    }
}
