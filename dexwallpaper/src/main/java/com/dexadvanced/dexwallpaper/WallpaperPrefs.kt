package com.dexadvanced.dexwallpaper

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject

data class WallpaperSettings(
    val videoUri: String? = null,
    val videoName: String = "",
    val scaleMode: WallpaperScaleMode = WallpaperScaleMode.FILL,
    val fpsCap: WallpaperFpsCap = WallpaperFpsCap.FPS_30,
    val muted: Boolean = true,
    val autoApply: Boolean = true,
    val enabled: Boolean = false,
    val appliedVideoUri: String? = null,
    val appliedVideoSize: Long = 0L,
    val appliedScaleMode: String? = null,
    val appliedAspectKey: String? = null,
)

/** Module-scoped SharedPreferences storage; wiped on uninstall in prepareForRemoval(). */
object WallpaperPrefs {
    const val PREFS_NAME = "dexwallpaper_prefs"
    private const val KEY_VIDEO_URI = "video_uri"
    private const val KEY_VIDEO_NAME = "video_name"
    private const val KEY_SCALE_MODE = "scale_mode"
    private const val KEY_FPS_CAP = "fps_cap"
    private const val KEY_MUTED = "muted"
    private const val KEY_AUTO_APPLY = "auto_apply"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_APPLIED_VIDEO_URI = "applied_video_uri"
    private const val KEY_APPLIED_VIDEO_SIZE = "applied_video_size"
    private const val KEY_APPLIED_SCALE_MODE = "applied_scale_mode"
    private const val KEY_APPLIED_ASPECT_KEY = "applied_aspect_key"

    fun load(context: Context): WallpaperSettings {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WallpaperSettings(
            videoUri = p.getString(KEY_VIDEO_URI, null)?.takeIf { it.isNotBlank() },
            videoName = p.getString(KEY_VIDEO_NAME, "") ?: "",
            scaleMode = WallpaperScaleMode.fromKey(p.getString(KEY_SCALE_MODE, null)),
            fpsCap = WallpaperFpsCap.fromFps(p.getInt(KEY_FPS_CAP, WallpaperFpsCap.FPS_30.fps)),
            muted = p.getBoolean(KEY_MUTED, true),
            autoApply = p.getBoolean(KEY_AUTO_APPLY, true),
            enabled = p.getBoolean(KEY_ENABLED, false),
            appliedVideoUri = p.getString(KEY_APPLIED_VIDEO_URI, null)?.takeIf { it.isNotBlank() },
            appliedVideoSize = p.getLong(KEY_APPLIED_VIDEO_SIZE, 0L),
            appliedScaleMode = p.getString(KEY_APPLIED_SCALE_MODE, null)?.takeIf { it.isNotBlank() },
            appliedAspectKey = p.getString(KEY_APPLIED_ASPECT_KEY, null)?.takeIf { it.isNotBlank() },
        )
    }

    fun save(context: Context, settings: WallpaperSettings) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_VIDEO_URI, settings.videoUri)
            .putString(KEY_VIDEO_NAME, WallpaperLogic.sanitizeDisplayName(settings.videoName))
            .putString(KEY_SCALE_MODE, settings.scaleMode.key)
            .putInt(KEY_FPS_CAP, settings.fpsCap.fps)
            .putBoolean(KEY_MUTED, settings.muted)
            .putBoolean(KEY_AUTO_APPLY, settings.autoApply)
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_APPLIED_VIDEO_URI, settings.appliedVideoUri)
            .putLong(KEY_APPLIED_VIDEO_SIZE, settings.appliedVideoSize)
            .putString(KEY_APPLIED_SCALE_MODE, settings.appliedScaleMode)
            .putString(KEY_APPLIED_ASPECT_KEY, settings.appliedAspectKey)
            .apply()
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        runCatching { context.deleteSharedPreferences(PREFS_NAME) }
    }

    fun exportJson(context: Context): JSONObject {
        val s = load(context)
        return JSONObject()
            .put("scaleMode", s.scaleMode.key)
            .put("fpsCap", s.fpsCap.fps)
            .put("muted", s.muted)
            .put("autoApply", s.autoApply)
    }

    fun applyRestoreJson(context: Context, data: JSONObject) {
        val current = load(context)
        save(
            context,
            current.copy(
                scaleMode = WallpaperScaleMode.fromKey(data.optString("scaleMode", current.scaleMode.key)),
                fpsCap = WallpaperFpsCap.fromFps(data.optInt("fpsCap", current.fpsCap.fps)),
                muted = data.optBoolean("muted", current.muted),
                autoApply = data.optBoolean("autoApply", current.autoApply),
            ),
        )
    }

    fun resolveDisplayName(context: Context, uri: Uri): String {
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return WallpaperLogic.sanitizeDisplayName(name)
                    }
                }
            }
        }
        return WallpaperLogic.sanitizeDisplayName(uri.lastPathSegment ?: "video")
    }
}
