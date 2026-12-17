package com.dexadvanced.camera

import android.content.Context
import android.content.SharedPreferences

/** Persisted user selections for Camera Viewer inline panel and free-resize floating overlay. */
class CameraPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun selectedSourceId(): String? = prefs.getString(KEY_SELECTED_SOURCE, null)

    fun sourceSettingsKey(sourceId: String): String? = prefs.getString("source_settings_$sourceId", null)

    fun setSourceSettingsKey(sourceId: String, key: String) {
        prefs.edit().putString("source_settings_$sourceId", key).apply()
    }

    fun setSelectedSourceId(sourceId: String) {
        prefs.edit().putString(KEY_SELECTED_SOURCE, sourceId).apply()
    }

    fun savedResolution(sourceId: String): CameraResolution? {
        val raw = prefs.getString(KEY_RESOLUTION_PREFIX + sourceId, null) ?: return null
        val parts = raw.split('x')
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        return if (w > 0 && h > 0) CameraResolution(w, h) else null
    }

    fun saveResolution(sourceId: String, resolution: CameraResolution) {
        prefs.edit().putString(KEY_RESOLUTION_PREFIX + sourceId, "${resolution.width}x${resolution.height}").apply()
    }

    fun savedFormat(sourceId: String): CameraStreamFormat? =
        CameraStreamFormat.parse(prefs.getString(KEY_FORMAT_PREFIX + sourceId, null))

    fun saveFormat(sourceId: String, format: CameraStreamFormat) {
        prefs.edit().putString(KEY_FORMAT_PREFIX + sourceId, format.name).apply()
    }

    fun savedFps(sourceId: String): CameraFpsRange? =
        CameraFpsRange.parse(prefs.getString(KEY_FPS_PREFIX + sourceId, null))

    fun saveFps(sourceId: String, fps: CameraFpsRange) {
        prefs.edit().putString(KEY_FPS_PREFIX + sourceId, fps.serialize()).apply()
    }

    fun rotationDegrees(sourceId: String): Int =
        CameraGeometry.normalizeRotation(prefs.getInt(KEY_ROTATION_PREFIX + sourceId, 0))

    fun saveRotationDegrees(sourceId: String, degrees: Int) {
        prefs.edit().putInt(KEY_ROTATION_PREFIX + sourceId, CameraGeometry.normalizeRotation(degrees)).apply()
    }

    fun flipHorizontal(sourceId: String, defaultFlip: Boolean): Boolean {
        val key = KEY_FLIP_H_PREFIX + sourceId
        return if (prefs.contains(key)) prefs.getBoolean(key, defaultFlip) else defaultFlip
    }

    fun saveFlipHorizontal(sourceId: String, flip: Boolean) {
        prefs.edit().putBoolean(KEY_FLIP_H_PREFIX + sourceId, flip).apply()
    }

    fun flipVertical(sourceId: String): Boolean =
        prefs.getBoolean(KEY_FLIP_V_PREFIX + sourceId, false)

    fun saveFlipVertical(sourceId: String, flip: Boolean) {
        prefs.edit().putBoolean(KEY_FLIP_V_PREFIX + sourceId, flip).apply()
    }

    fun scaleMode(): CameraScaleMode =
        CameraScaleMode.parse(prefs.getString(KEY_SCALE_MODE, CameraScaleMode.FIT.name))

    fun saveScaleMode(mode: CameraScaleMode) {
        prefs.edit().putString(KEY_SCALE_MODE, mode.name).apply()
    }

    fun hasFreeOverlaySize(): Boolean =
        prefs.contains(KEY_OVERLAY_WIDTH_DP) && prefs.contains(KEY_OVERLAY_HEIGHT_DP)

    fun overlayWidthDp(): Int = prefs.getInt(KEY_OVERLAY_WIDTH_DP, 0)

    fun overlayHeightDp(): Int = prefs.getInt(KEY_OVERLAY_HEIGHT_DP, 0)

    fun saveOverlaySizeDp(widthDp: Int, heightDp: Int) {
        prefs.edit()
            .putInt(KEY_OVERLAY_WIDTH_DP, widthDp.coerceAtLeast(1))
            .putInt(KEY_OVERLAY_HEIGHT_DP, heightDp.coerceAtLeast(1))
            .apply()
    }

    fun hasTopLeftOverlayPosition(): Boolean =
        prefs.contains(KEY_OVERLAY_WIN_X_DP) && prefs.contains(KEY_OVERLAY_WIN_Y_DP)

    fun overlayWinXDp(): Int = prefs.getInt(KEY_OVERLAY_WIN_X_DP, 0)

    fun overlayWinYDp(): Int = prefs.getInt(KEY_OVERLAY_WIN_Y_DP, 0)

    fun saveOverlayBoundsDp(xDp: Int, yDp: Int, widthDp: Int, heightDp: Int) {
        prefs.edit()
            .putInt(KEY_OVERLAY_WIN_X_DP, xDp.coerceAtLeast(0))
            .putInt(KEY_OVERLAY_WIN_Y_DP, yDp.coerceAtLeast(0))
            .putInt(KEY_OVERLAY_WIDTH_DP, widthDp.coerceAtLeast(1))
            .putInt(KEY_OVERLAY_HEIGHT_DP, heightDp.coerceAtLeast(1))
            .apply()
    }

    // Legacy DEV 1 keys preserved for seamless upgrade migration.
    fun legacyOverlayLongEdgeDp(): Int = prefs.getInt(KEY_OVERLAY_LONG_EDGE_DP, 0)

    fun hasLegacyOverlayPosition(): Boolean =
        prefs.contains(KEY_OVERLAY_X_PX) && prefs.contains(KEY_OVERLAY_Y_PX)

    fun legacyOverlayOffsetXPx(defaultPx: Int): Int = prefs.getInt(KEY_OVERLAY_X_PX, defaultPx)

    fun legacyOverlayOffsetYPx(defaultPx: Int): Int = prefs.getInt(KEY_OVERLAY_Y_PX, defaultPx)

    companion object {
        const val PREFS_NAME = "camera_viewer_prefs"
        private const val KEY_SELECTED_SOURCE = "selected_source_id"
        private const val KEY_RESOLUTION_PREFIX = "resolution_"
        private const val KEY_FORMAT_PREFIX = "format_"
        private const val KEY_FPS_PREFIX = "fps_"
        private const val KEY_ROTATION_PREFIX = "rotation_"
        private const val KEY_FLIP_H_PREFIX = "flip_h_"
        private const val KEY_FLIP_V_PREFIX = "flip_v_"
        private const val KEY_SCALE_MODE = "scale_mode"
        private const val KEY_OVERLAY_WIDTH_DP = "overlay_win_width_dp"
        private const val KEY_OVERLAY_HEIGHT_DP = "overlay_win_height_dp"
        private const val KEY_OVERLAY_WIN_X_DP = "overlay_win_x_dp"
        private const val KEY_OVERLAY_WIN_Y_DP = "overlay_win_y_dp"
        private const val KEY_OVERLAY_LONG_EDGE_DP = "overlay_long_edge_dp"
        private const val KEY_OVERLAY_X_PX = "overlay_x_px"
        private const val KEY_OVERLAY_Y_PX = "overlay_y_px"
    }
}
