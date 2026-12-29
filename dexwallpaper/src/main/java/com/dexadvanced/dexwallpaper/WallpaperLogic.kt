package com.dexadvanced.dexwallpaper

/** Display scaling modes for video wallpaper preview and rendering. */
enum class WallpaperScaleMode(val key: String) {
    FIT("fit"),
    FILL("fill"),
    STRETCH("stretch");

    companion object {
        fun fromKey(key: String?): WallpaperScaleMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: FILL
    }
}

/** Supported frame-rate cap preferences. */
enum class WallpaperFpsCap(val fps: Int) {
    FPS_24(24),
    FPS_30(30),
    FPS_60(60);

    companion object {
        fun fromFps(value: Int): WallpaperFpsCap =
            entries.firstOrNull { it.fps == value } ?: FPS_30
    }
}

/** Source media mode for DeX wallpaper. */
enum class WallpaperMediaMode(val key: String) {
    VIDEO("video"),
    IMAGES("images");

    companion object {
        fun fromKey(key: String?): WallpaperMediaMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: VIDEO
    }
}

data class TransformRect(
    val scaleX: Float,
    val scaleY: Float,
    val translateX: Float,
    val translateY: Float,
)

/** Pure math helpers for video scaling and FPS selection (JVM-testable). */
object WallpaperLogic {
    const val MAX_SLIDESHOW_IMAGES = 30
    val SLIDESHOW_INTERVALS = listOf(5, 10, 15, 30)

    fun smoothstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    fun computeSampleSize(srcW: Int, srcH: Int, maxEdge: Int): Int {
        if (srcW <= 0 || srcH <= 0 || maxEdge <= 0) return 1
        var sample = 1
        while (srcW / (sample * 2) >= maxEdge || srcH / (sample * 2) >= maxEdge) {
            sample *= 2
        }
        return sample
    }

    fun normalizeSlideInterval(seconds: Int): Int =
        if (seconds in SLIDESHOW_INTERVALS) seconds else 10

    fun slideshowCacheSignature(
        uris: List<String>,
        mode: WallpaperScaleMode,
        intervalSec: Int,
        aspectKey: String,
    ): String {
        val raw = "img|${mode.key}|$intervalSec|$aspectKey|${uris.joinToString("\n")}"
        var h = 1125899906842597L
        for (c in raw) {
            h = 31L * h + c.code.toLong()
        }
        return "img:${uris.size}:${mode.key}:$intervalSec:$aspectKey:${java.lang.Long.toHexString(h)}"
    }

    fun videoCacheSignature(uri: String, mode: WallpaperScaleMode, aspectKey: String): String =
        "vid:${mode.key}:$aspectKey:${uri.hashCode()}"
    fun computeTextureTransform(
        viewWidth: Float,
        viewHeight: Float,
        videoWidth: Float,
        videoHeight: Float,
        mode: WallpaperScaleMode,
    ): TransformRect {
        if (viewWidth <= 0f || viewHeight <= 0f || videoWidth <= 0f || videoHeight <= 0f) {
            return TransformRect(1f, 1f, 0f, 0f)
        }
        return when (mode) {
            WallpaperScaleMode.STRETCH -> TransformRect(1f, 1f, 0f, 0f)
            WallpaperScaleMode.FIT -> {
                val videoAspect = videoWidth / videoHeight
                val viewAspect = viewWidth / viewHeight
                val sx: Float
                val sy: Float
                if (videoAspect > viewAspect) {
                    sx = 1f
                    sy = viewAspect / videoAspect
                } else {
                    sx = videoAspect / viewAspect
                    sy = 1f
                }
                TransformRect(
                    scaleX = sx,
                    scaleY = sy,
                    translateX = (viewWidth * (1f - sx)) * 0.5f,
                    translateY = (viewHeight * (1f - sy)) * 0.5f,
                )
            }
            WallpaperScaleMode.FILL -> {
                val videoAspect = videoWidth / videoHeight
                val viewAspect = viewWidth / viewHeight
                val sx: Float
                val sy: Float
                if (videoAspect > viewAspect) {
                    sx = videoAspect / viewAspect
                    sy = 1f
                } else {
                    sx = 1f
                    sy = viewAspect / videoAspect
                }
                TransformRect(
                    scaleX = sx,
                    scaleY = sy,
                    translateX = (viewWidth * (1f - sx)) * 0.5f,
                    translateY = (viewHeight * (1f - sy)) * 0.5f,
                )
            }
        }
    }

    fun isSupportedVideoMime(mimeType: String?): Boolean {
        val low = mimeType?.trim()?.lowercase() ?: return true
        return low.startsWith("video/")
    }

    fun sanitizeDisplayName(raw: String?): String {
        val clean = raw?.trim().orEmpty()
        return if (clean.length > 80) clean.take(77) + "..." else clean
    }

    fun shouldPlayOnDisplay(displayId: Int, defaultDisplayId: Int = 0): Boolean =
        displayId != defaultDisplayId

    fun displayAspectKey(width: Int, height: Int): String =
        if (width > 0 && height > 0) "${width}x${height}" else "1920x1080"

    fun computeEncodedDimensions(
        displayWidth: Int,
        displayHeight: Int,
        maxLongEdge: Int = 1920,
        align: Int = 8,
    ): Pair<Int, Int> {
        val srcW = if (displayWidth > 0) displayWidth else 1920
        val srcH = if (displayHeight > 0) displayHeight else 1080
        val longEdge = maxOf(srcW, srcH).toFloat()
        val scale = if (longEdge > maxLongEdge) maxLongEdge / longEdge else 1f
        val safeAlign = align.coerceAtLeast(2)
        val w = (((srcW * scale) / safeAlign).toInt().coerceAtLeast(1)) * safeAlign
        val h = (((srcH * scale) / safeAlign).toInt().coerceAtLeast(1)) * safeAlign
        return w to h
    }

    /** Normalized OpenGL quad scale [-1..1] for an oriented video frame inside targetWidth x targetHeight. */
    fun computeQuadScale(
        videoWidth: Int,
        videoHeight: Int,
        rotationDegrees: Int,
        targetWidth: Int,
        targetHeight: Int,
        mode: WallpaperScaleMode,
    ): Pair<Float, Float> {
        if (videoWidth <= 0 || videoHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) {
            return 1f to 1f
        }
        val rotated = ((rotationDegrees % 360) + 360) % 360
        val effW = if (rotated == 90 || rotated == 270) videoHeight.toFloat() else videoWidth.toFloat()
        val effH = if (rotated == 90 || rotated == 270) videoWidth.toFloat() else videoHeight.toFloat()
        val videoAspect = effW / effH
        val targetAspect = targetWidth.toFloat() / targetHeight.toFloat()
        return when (mode) {
            WallpaperScaleMode.STRETCH -> 1f to 1f
            WallpaperScaleMode.FIT -> {
                if (videoAspect > targetAspect) {
                    1f to (targetAspect / videoAspect)
                } else {
                    (videoAspect / targetAspect) to 1f
                }
            }
            WallpaperScaleMode.FILL -> {
                if (videoAspect > targetAspect) {
                    (videoAspect / targetAspect) to 1f
                } else {
                    1f to (targetAspect / videoAspect)
                }
            }
        }
    }

    const val WATCHDOG_ENABLED = true
    const val ACTIVE_VIDEO_PATH = "/data/local/tmp/dexwallpaper_active.mp4"
    const val ACTIVE_VIDEO_TMP_PATH = "/data/local/tmp/dexwallpaper_active.mp4.tmp"
    const val LEGACY_POC_VIDEO_PATH = "/data/local/tmp/dexwp_poc.mp4"
    const val GUARD_LOG_PATH = "/data/local/tmp/dexwallpaper_guard.log"

    fun isManagedVideoPath(path: String?): Boolean {
        val clean = path?.trim().orEmpty()
        return clean.startsWith("/data/local/tmp/dexwallpaper_") ||
            clean.startsWith("/data/local/tmp/dexwp_")
    }

    fun shouldAutoApply(
        enabled: Boolean,
        autoApply: Boolean,
        hasVideo: Boolean,
        dexDisplayId: Int,
        shizukuReady: Boolean,
        alreadyActiveOnDeX: Boolean,
    ): Boolean = enabled && autoApply && hasVideo && shouldPlayOnDisplay(dexDisplayId) && dexDisplayId > 0 && shizukuReady && !alreadyActiveOnDeX

    fun parseActiveVideoState(raw: String?): ActiveVideoState {
        if (raw.isNullOrBlank()) return ActiveVideoState()
        val map = mutableMapOf<String, String>()
        for (part in raw.trim().split('|')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                map[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
            }
        }
        val dexType = map["dexType"]?.toIntOrNull() ?: -1
        val inferredTypeStatus = when {
            map.containsKey("dexTypeStatus") -> map["dexTypeStatus"].orEmpty().ifBlank { "unknown" }
            map.containsKey("dexType") && dexType >= 0 -> ApiCallStatus.OK.wire
            else -> "unknown"
        }
        val inferredPathStatus = when {
            map.containsKey("videoPathStatus") -> map["videoPathStatus"].orEmpty().ifBlank { "unknown" }
            map.containsKey("videoPath") -> ApiCallStatus.OK.wire
            else -> "unknown"
        }
        return ActiveVideoState(
            dexType = dexType,
            dexTypeStatus = inferredTypeStatus,
            dexTypeSignature = map["dexTypeSig"].orEmpty(),
            videoPath = map["videoPath"]?.takeIf { it.isNotBlank() && it != "null" },
            videoPathStatus = inferredPathStatus,
            stagedExists = map["stagedExists"]?.toBooleanStrictOrNull() ?: false,
            stagedSize = map["stagedSize"]?.toLongOrNull() ?: 0L,
            phoneSummary = map["phone"].orEmpty(),
            apiProfile = map["api"].orEmpty(),
        )
    }

    /**
     * Classifies DeX wallpaper (`which=9`) ownership without conflating ownership with active playback.
     *
     * Rules:
     * - Distinguishes verified module ownership, verified non-module wallpaper, and unknown API incompatibility.
     * - If `dexType == -1` (firmware returned -1 or `semGetWallpaperType` failed/missing) AND `getVideoFilePath(9)`
     *   points to our managed DeX video path AND the staged video file exists, treat as [WallpaperOwnership.MANAGED_ACTIVE].
     * - If `semGetWallpaperType(9)` succeeded with a non-video type (e.g., 0=image, 7=live) or `getVideoFilePath(9)`
     *   points to a different non-managed path, treat as [WallpaperOwnership.NOT_MANAGED].
     * - If both APIs failed/missing or cannot verify ownership, return [WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE].
     */
    fun evaluateOwnership(state: ActiveVideoState): WallpaperOwnership {
        val hasManagedPath = isManagedVideoPath(state.videoPath)
        val hasNonManagedPath = !state.videoPath.isNullOrBlank() && !hasManagedPath
        val typeOk = state.dexTypeStatus.equals(ApiCallStatus.OK.wire, ignoreCase = true) ||
            (state.dexTypeStatus == "unknown" && state.dexType >= 0)
        val pathOk = state.videoPathStatus.equals(ApiCallStatus.OK.wire, ignoreCase = true)
        val typeUnavailable = state.dexTypeStatus.equals(ApiCallStatus.API_MISSING.wire, ignoreCase = true) ||
            state.dexTypeStatus.equals(ApiCallStatus.CALL_ERROR.wire, ignoreCase = true) ||
            state.dexTypeStatus == "unknown"
        val pathUnavailable = state.videoPathStatus.equals(ApiCallStatus.API_MISSING.wire, ignoreCase = true) ||
            state.videoPathStatus.equals(ApiCallStatus.CALL_ERROR.wire, ignoreCase = true) ||
            state.videoPathStatus == "unknown"

        if (hasNonManagedPath) {
            return WallpaperOwnership.NOT_MANAGED
        }
        if (typeOk && state.dexType != SamsungWallpaperCompat.WALLPAPER_TYPE_VIDEO && state.dexType != -1) {
            return WallpaperOwnership.NOT_MANAGED
        }
        if (typeOk && state.dexType == SamsungWallpaperCompat.WALLPAPER_TYPE_VIDEO && hasManagedPath) {
            return WallpaperOwnership.MANAGED_ACTIVE
        }
        if (hasManagedPath && (state.dexType == -1 || typeUnavailable)) {
            return if (state.stagedExists) WallpaperOwnership.MANAGED_ACTIVE else WallpaperOwnership.NOT_MANAGED
        }
        if (pathOk && state.videoPath.isNullOrBlank()) {
            return WallpaperOwnership.NOT_MANAGED
        }
        if (typeOk && state.dexType == SamsungWallpaperCompat.WALLPAPER_TYPE_VIDEO && pathUnavailable) {
            return WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE
        }
        if (typeUnavailable && pathUnavailable) {
            return WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE
        }
        return WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE
    }
}

enum class WallpaperOwnership {
    MANAGED_ACTIVE,
    NOT_MANAGED,
    UNKNOWN_API_INCOMPATIBLE,
}

data class ActiveVideoState(
    val dexType: Int = -1,
    val dexTypeStatus: String = "unknown",
    val dexTypeSignature: String = "",
    val videoPath: String? = null,
    val videoPathStatus: String = "unknown",
    val stagedExists: Boolean = false,
    val stagedSize: Long = 0L,
    val phoneSummary: String = "",
    val apiProfile: String = "",
) {
    val ownership: WallpaperOwnership
        get() = WallpaperLogic.evaluateOwnership(this)

    val isManagedActive: Boolean
        get() = ownership == WallpaperOwnership.MANAGED_ACTIVE

    val isNotManaged: Boolean
        get() = ownership == WallpaperOwnership.NOT_MANAGED

    val isOwnershipUnknown: Boolean
        get() = ownership == WallpaperOwnership.UNKNOWN_API_INCOMPATIBLE
}
