package com.dexadvanced.dexwallpaper

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONArray
import org.json.JSONObject

data class WallpaperSettings(
    val mediaMode: WallpaperMediaMode = WallpaperMediaMode.VIDEO,
    val videoUri: String? = null,
    val videoName: String = "",
    val imageUris: List<String> = emptyList(),
    val slideIntervalSec: Int = 10,
    val scaleMode: WallpaperScaleMode = WallpaperScaleMode.FILL,
    val fpsCap: WallpaperFpsCap = WallpaperFpsCap.FPS_30,
    val muted: Boolean = true,
    val autoApply: Boolean = true,
    val enabled: Boolean = false,
    val appliedVideoUri: String? = null,
    val appliedVideoSize: Long = 0L,
    val appliedScaleMode: String? = null,
    val appliedAspectKey: String? = null,
    val appliedSignature: String? = null,
)

/** Module-scoped SharedPreferences storage; wiped on uninstall in prepareForRemoval(). */
object WallpaperPrefs {
    const val PREFS_NAME = "dexwallpaper_prefs"
    private const val KEY_MEDIA_MODE = "media_mode"
    private const val KEY_VIDEO_URI = "video_uri"
    private const val KEY_VIDEO_NAME = "video_name"
    private const val KEY_IMAGE_URIS = "image_uris"
    private const val KEY_SLIDE_INTERVAL = "slide_interval_sec"
    private const val KEY_SCALE_MODE = "scale_mode"
    private const val KEY_FPS_CAP = "fps_cap"
    private const val KEY_MUTED = "muted"
    private const val KEY_AUTO_APPLY = "auto_apply"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_APPLIED_VIDEO_URI = "applied_video_uri"
    private const val KEY_APPLIED_VIDEO_SIZE = "applied_video_size"
    private const val KEY_APPLIED_SCALE_MODE = "applied_scale_mode"
    private const val KEY_APPLIED_ASPECT_KEY = "applied_aspect_key"
    private const val KEY_APPLIED_SIGNATURE = "applied_signature"

    fun load(context: Context): WallpaperSettings {
        val p = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return WallpaperSettings(
            mediaMode = WallpaperMediaMode.fromKey(p.getString(KEY_MEDIA_MODE, null)),
            videoUri = p.getString(KEY_VIDEO_URI, null)?.takeIf { it.isNotBlank() },
            videoName = p.getString(KEY_VIDEO_NAME, "") ?: "",
            imageUris = decodeUriList(p.getString(KEY_IMAGE_URIS, null)),
            slideIntervalSec = WallpaperLogic.normalizeSlideInterval(p.getInt(KEY_SLIDE_INTERVAL, 10)),
            scaleMode = WallpaperScaleMode.fromKey(p.getString(KEY_SCALE_MODE, null)),
            fpsCap = WallpaperFpsCap.fromFps(p.getInt(KEY_FPS_CAP, WallpaperFpsCap.FPS_30.fps)),
            muted = p.getBoolean(KEY_MUTED, true),
            autoApply = p.getBoolean(KEY_AUTO_APPLY, true),
            enabled = p.getBoolean(KEY_ENABLED, false),
            appliedVideoUri = p.getString(KEY_APPLIED_VIDEO_URI, null)?.takeIf { it.isNotBlank() },
            appliedVideoSize = p.getLong(KEY_APPLIED_VIDEO_SIZE, 0L),
            appliedScaleMode = p.getString(KEY_APPLIED_SCALE_MODE, null)?.takeIf { it.isNotBlank() },
            appliedAspectKey = p.getString(KEY_APPLIED_ASPECT_KEY, null)?.takeIf { it.isNotBlank() },
            appliedSignature = p.getString(KEY_APPLIED_SIGNATURE, null)?.takeIf { it.isNotBlank() },
        )
    }

    fun save(context: Context, settings: WallpaperSettings) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_MEDIA_MODE, settings.mediaMode.key)
            .putString(KEY_VIDEO_URI, settings.videoUri)
            .putString(KEY_VIDEO_NAME, WallpaperLogic.sanitizeDisplayName(settings.videoName))
            .putString(KEY_IMAGE_URIS, encodeUriList(settings.imageUris))
            .putInt(KEY_SLIDE_INTERVAL, WallpaperLogic.normalizeSlideInterval(settings.slideIntervalSec))
            .putString(KEY_SCALE_MODE, settings.scaleMode.key)
            .putInt(KEY_FPS_CAP, settings.fpsCap.fps)
            .putBoolean(KEY_MUTED, settings.muted)
            .putBoolean(KEY_AUTO_APPLY, settings.autoApply)
            .putBoolean(KEY_ENABLED, settings.enabled)
            .putString(KEY_APPLIED_VIDEO_URI, settings.appliedVideoUri)
            .putLong(KEY_APPLIED_VIDEO_SIZE, settings.appliedVideoSize)
            .putString(KEY_APPLIED_SCALE_MODE, settings.appliedScaleMode)
            .putString(KEY_APPLIED_ASPECT_KEY, settings.appliedAspectKey)
            .putString(KEY_APPLIED_SIGNATURE, settings.appliedSignature)
            .apply()
    }

    fun clearAll(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        runCatching { context.deleteSharedPreferences(PREFS_NAME) }
    }

    fun exportJson(context: Context): JSONObject {
        val s = load(context)
        return JSONObject()
            .put("mediaMode", s.mediaMode.key)
            .put("slideIntervalSec", s.slideIntervalSec)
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
                mediaMode = WallpaperMediaMode.fromKey(data.optString("mediaMode", current.mediaMode.key)),
                slideIntervalSec = WallpaperLogic.normalizeSlideInterval(data.optInt("slideIntervalSec", current.slideIntervalSec)),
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
        return WallpaperLogic.sanitizeDisplayName(uri.lastPathSegment ?: "media")
    }

    private fun encodeUriList(uris: List<String>): String {
        val arr = JSONArray()
        uris.take(WallpaperLogic.MAX_SLIDESHOW_IMAGES).forEach { if (it.isNotBlank()) arr.put(it) }
        return arr.toString()
    }

    private fun decodeUriList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optString(i).trim()
                    if (item.isNotBlank()) add(item)
                }
            }.distinct().take(WallpaperLogic.MAX_SLIDESHOW_IMAGES)
        }.getOrDefault(emptyList())
    }
}
