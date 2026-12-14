package com.dexadvanced.camera

import android.content.Context
import android.content.SharedPreferences

/** Persisted user selections for Camera Viewer inline panel and floating DeX overlay. */
class CameraPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun selectedSourceId(): String? = prefs.getString(KEY_SELECTED_SOURCE, null)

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

    fun overlayLongEdgeDp(): Int = prefs.getInt(KEY_OVERLAY_LONG_EDGE_DP, 0)

    fun saveOverlayLongEdgeDp(dp: Int) {
        prefs.edit().putInt(KEY_OVERLAY_LONG_EDGE_DP, dp.coerceAtLeast(0)).apply()
    }

    fun overlayCompact(): Boolean = prefs.getBoolean(KEY_OVERLAY_COMPACT, true)

    fun saveOverlayCompact(compact: Boolean) {
        prefs.edit().putBoolean(KEY_OVERLAY_COMPACT, compact).apply()
    }

    fun overlayOffsetX(defaultPx: Int): Int = prefs.getInt(KEY_OVERLAY_X_PX, defaultPx)

    fun overlayOffsetY(defaultPx: Int): Int = prefs.getInt(KEY_OVERLAY_Y_PX, defaultPx)

    fun hasOverlayPosition(): Boolean = prefs.contains(KEY_OVERLAY_X_PX) && prefs.contains(KEY_OVERLAY_Y_PX)

    fun saveOverlayPosition(xPx: Int, yPx: Int) {
        prefs.edit()
            .putInt(KEY_OVERLAY_X_PX, xPx.coerceAtLeast(0))
            .putInt(KEY_OVERLAY_Y_PX, yPx.coerceAtLeast(0))
            .apply()
    }

    companion object {
        const val PREFS_NAME = "camera_viewer_prefs"
        private const val KEY_SELECTED_SOURCE = "selected_source_id"
        private const val KEY_RESOLUTION_PREFIX = "resolution_"
        private const val KEY_ROTATION_PREFIX = "rotation_"
        private const val KEY_FLIP_H_PREFIX = "flip_h_"
        private const val KEY_FLIP_V_PREFIX = "flip_v_"
        private const val KEY_OVERLAY_LONG_EDGE_DP = "overlay_long_edge_dp"
        private const val KEY_OVERLAY_COMPACT = "overlay_compact"
        private const val KEY_OVERLAY_X_PX = "overlay_x_px"
        private const val KEY_OVERLAY_Y_PX = "overlay_y_px"
    }
}
