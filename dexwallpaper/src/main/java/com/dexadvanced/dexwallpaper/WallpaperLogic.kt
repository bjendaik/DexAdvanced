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

data class TransformRect(
    val scaleX: Float,
    val scaleY: Float,
    val translateX: Float,
    val translateY: Float,
)

/** Pure math helpers for video scaling and FPS selection (JVM-testable). */
object WallpaperLogic {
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
}
