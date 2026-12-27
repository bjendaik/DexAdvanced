package com.dexadvanced.cursorfx

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Windows + Android/Samsung cursor scheme states.
 * - [nativeApplySupported] = true ONLY for roles verified via native `setDefaultPointerIcon` (`NORMAL`).
 * - [overlayContextSupported] = true for roles mapped to verified Android/Samsung PointerIcon types
 *   in Full Cursor Overlay Mode.
 */
enum class CursorRole(
    val key: String,
    val windowsRegIndex: Int,
    val themeKey: String,
    val androidPointerType: Int,
    val applySupported: Boolean,
    val overlayContextSupported: Boolean,
    val enLabel: String,
    val viLabel: String,
) {
    NORMAL("normal", 0, "Arrow", 1000, true, true, "Normal Select", "Chọn thông thường"),
    HELP("help", 1, "Help", 1003, false, true, "Help Select", "Chọn trợ giúp"),
    WORKING_BG("working_bg", 2, "AppStarting", 1004, false, false, "Working in Background", "Đang chạy nền"),
    BUSY("busy", 3, "Wait", 1004, false, true, "Busy", "Đang bận"),
    PRECISION("precision", 4, "Crosshair", 1007, false, true, "Precision Select", "Chọn chính xác"),
    TEXT("text", 5, "IBeam", 1008, false, true, "Text Select", "Chọn văn bản"),
    VERTICAL_TEXT("vertical_text", -1, "VerticalText", 1009, false, true, "Vertical Text", "Văn bản dọc"),
    CELL("cell", -1, "Cell", 1006, false, true, "Cell Select", "Chọn ô bảng"),
    UNAVAILABLE("unavailable", 7, "No", 1012, false, true, "Unavailable", "Không khả dụng"),
    RESIZE_NS("resize_ns", 8, "SizeNS", 1015, false, true, "Vertical Resize", "Đổi cỡ dọc"),
    RESIZE_EW("resize_ew", 9, "SizeWE", 1014, false, true, "Horizontal Resize", "Đổi cỡ ngang"),
    RESIZE_NWSE("resize_nwse", 10, "SizeNWSE", 1017, false, true, "Diagonal Resize 1 (NW-SE)", "Đổi cỡ chéo 1 (NW-SE)"),
    RESIZE_NESW("resize_nesw", 11, "SizeNESW", 1016, false, true, "Diagonal Resize 2 (NE-SW)", "Đổi cỡ chéo 2 (NE-SW)"),
    MOVE("move", 12, "SizeAll", 1013, false, true, "Move", "Di chuyển"),
    LINK("link", 14, "Hand", 1002, false, true, "Link Select", "Chọn liên kết"),
    GRAB("grab", -1, "Grab", 1020, false, true, "Open Hand (Grab)", "Bàn tay mở (Grab)"),
    GRABBING("grabbing", -1, "Grabbing", 1021, false, true, "Closed Hand (Grabbing)", "Bàn tay nắm (Grabbing)"),
    CONTEXT_MENU("context_menu", -1, "ContextMenu", 1001, false, true, "Context Menu", "Menu ngữ cảnh"),
    ALIAS("alias", -1, "Alias", 1010, false, true, "Alias / Shortcut", "Lối tắt (Alias)"),
    COPY("copy", -1, "Copy", 1011, false, true, "Copy", "Sao chép"),
    ZOOM_IN("zoom_in", -1, "ZoomIn", 1018, false, true, "Zoom In", "Phóng to"),
    ZOOM_OUT("zoom_out", -1, "ZoomOut", 1019, false, true, "Zoom Out", "Thu nhỏ"),
    HANDWRITING("handwriting", -1, "Handwriting", 1022, false, true, "Handwriting", "Viết tay");

    companion object {
        fun fromKey(key: String?): CursorRole? = entries.firstOrNull { it.key.equals(key, ignoreCase = true) }

        fun fromWindowsRegIndex(index: Int): CursorRole? = entries.firstOrNull { it.windowsRegIndex == index }

        fun fromThemeKey(themeKey: String?): CursorRole? =
            entries.firstOrNull { it.themeKey.equals(themeKey?.trim(), ignoreCase = true) }
    }
}

enum class RenderingMode(val key: String) {
    NATIVE("native"),
    FULL_OVERLAY_EXPERIMENTAL("full_overlay_experimental");

    companion object {
        fun fromKey(key: String?): RenderingMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: NATIVE
    }
}

enum class RenderBackend(val key: String) {
    HARDWARE_VIEW("hardware_view"),
    HARDWARE_SURFACE_VIEW("hardware_surface_view");

    companion object {
        fun fromKey(key: String?): RenderBackend =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: HARDWARE_VIEW
    }
}

enum class EffectQualityMode(val key: String, val maxParticles: Int, val fpsCap: Int) {
    HIGH("high", 96, 60),
    BALANCED("balanced", 56, 45),
    LOW_OVERHEAD("low_overhead", 28, 30);

    companion object {
        fun fromKey(key: String?): EffectQualityMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: BALANCED
    }
}

enum class BuiltInCursorStyle(
    val key: String,
    val defaultHotspotNormX: Float,
    val defaultHotspotNormY: Float,
    val defaultFillArgb: Int,
) {
    NEON_ARROW("neon_arrow", 6f / 64f, 6f / 64f, 0xFF39FF14.toInt()),
    CYBER_ARROW("cyber_arrow", 7f / 64f, 6f / 64f, 0xFF00E5FF.toInt()),
    MINIMAL_TRIANGLE("minimal_triangle", 8f / 64f, 7f / 64f, 0xFFFFFFFF.toInt()),
    CROSSHAIR_TARGET("crosshair_target", 0.5f, 0.5f, 0xFFFF3D71.toInt()),
    RING_DOT("ring_dot", 0.5f, 0.5f, 0xFFFFD600.toInt()),
    PIXEL_RETRO("pixel_retro", 8f / 64f, 6f / 64f, 0xFFB388FF.toInt());

    companion object {
        fun fromKey(key: String?): BuiltInCursorStyle =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: NEON_ARROW
    }
}

enum class CursorSourceKind(val key: String) {
    BUILTIN("builtin"),
    IMPORTED_STATIC("imported_static"),
    IMPORTED_ANI("imported_ani");

    companion object {
        fun fromKey(key: String?): CursorSourceKind =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: BUILTIN
    }
}

enum class AniPlaybackMode(val key: String) {
    ANIMATED_SYSTEM("animated_system"),
    STATIC_FRAME("static_frame");

    companion object {
        fun fromKey(key: String?): AniPlaybackMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: ANIMATED_SYSTEM
    }
}

enum class MotionEffectType(val key: String) {
    NONE("none"),
    CLICK_HIGHLIGHT("click_highlight"),
    TRAIL("trail"),
    SPARKLES("sparkles"),
    NEON_GLOW("neon_glow"),
    RAINBOW("rainbow"),
    BUBBLES("bubbles"),
    HIGHLIGHT_RING("highlight_ring");

    companion object {
        val selectableEntries: List<MotionEffectType>
            get() = entries.filter { it != CLICK_HIGHLIGHT }

        fun fromKey(key: String?): MotionEffectType =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: NONE
    }
}

data class CursorAppearanceConfig(
    val sourceKind: CursorSourceKind = CursorSourceKind.BUILTIN,
    val builtInStyle: BuiltInCursorStyle = BuiltInCursorStyle.NEON_ARROW,
    val assetFile: String? = null,
    val sizePx: Int = 64,
    val keepAspectRatio: Boolean = true,
    val widthScale: Float = 1.0f,
    val heightScale: Float = 1.0f,
    val fillColorArgb: Int = 0xFF39FF14.toInt(),
    val tintImported: Boolean = false,
    val opacity: Float = 1.0f,
    val borderEnabled: Boolean = true,
    val borderColorArgb: Int = 0xFFFFFFFF.toInt(),
    val borderWidthPx: Float = 3.5f,
    val shadowEnabled: Boolean = false,
    val shadowRadiusPx: Float = 4f,
    val shadowColorArgb: Int = 0x99000000.toInt(),
    val rotationDegrees: Float = 0f,
    val hotspotNormX: Float = 6f / 64f,
    val hotspotNormY: Float = 6f / 64f,
    val aniPlaybackMode: AniPlaybackMode = AniPlaybackMode.ANIMATED_SYSTEM,
    val aniStaticFrameIndex: Int = 0,
    val aniMaxFps: Int = 12,
) {
    fun clamped(): CursorAppearanceConfig = copy(
        sizePx = sizePx.coerceIn(24, 128),
        widthScale = if (keepAspectRatio) 1.0f else widthScale.coerceIn(0.5f, 1.5f),
        heightScale = if (keepAspectRatio) 1.0f else heightScale.coerceIn(0.5f, 1.5f),
        opacity = opacity.coerceIn(0.15f, 1.0f),
        borderWidthPx = borderWidthPx.coerceIn(0f, 10f),
        shadowRadiusPx = shadowRadiusPx.coerceIn(0f, 12f),
        rotationDegrees = rotationDegrees.coerceIn(-180f, 180f),
        hotspotNormX = hotspotNormX.coerceIn(0f, 1f),
        hotspotNormY = hotspotNormY.coerceIn(0f, 1f),
        aniStaticFrameIndex = aniStaticFrameIndex.coerceAtLeast(0),
        aniMaxFps = aniMaxFps.coerceIn(4, 20),
    )

    /**
     * DEV.5 faithful original-artwork preset: preserves original imported cursor colors, borders,
     * shadows, aspect ratio, hotspots, and automatic ANI animation using the single Samsung-synced size.
     */
    fun normalizedForDev5(effectiveSizePx: Int): CursorAppearanceConfig = copy(
        sizePx = effectiveSizePx.coerceIn(32, 128),
        keepAspectRatio = true,
        widthScale = 1.0f,
        heightScale = 1.0f,
        tintImported = false,
        opacity = 1.0f,
        borderEnabled = sourceKind == CursorSourceKind.BUILTIN,
        shadowEnabled = false,
        rotationDegrees = 0f,
        aniPlaybackMode = AniPlaybackMode.ANIMATED_SYSTEM,
    ).clamped()

    fun toJson(): JSONObject = JSONObject()
        .put("sourceKind", sourceKind.key)
        .put("builtInStyle", builtInStyle.key)
        .put("assetFile", assetFile ?: JSONObject.NULL)
        .put("sizePx", sizePx)
        .put("keepAspectRatio", keepAspectRatio)
        .put("widthScale", widthScale.toDouble())
        .put("heightScale", heightScale.toDouble())
        .put("fillColorArgb", fillColorArgb)
        .put("tintImported", tintImported)
        .put("opacity", opacity.toDouble())
        .put("borderEnabled", borderEnabled)
        .put("borderColorArgb", borderColorArgb)
        .put("borderWidthPx", borderWidthPx.toDouble())
        .put("shadowEnabled", shadowEnabled)
        .put("shadowRadiusPx", shadowRadiusPx.toDouble())
        .put("shadowColorArgb", shadowColorArgb)
        .put("rotationDegrees", rotationDegrees.toDouble())
        .put("hotspotNormX", hotspotNormX.toDouble())
        .put("hotspotNormY", hotspotNormY.toDouble())
        .put("aniPlaybackMode", aniPlaybackMode.key)
        .put("aniStaticFrameIndex", aniStaticFrameIndex)
        .put("aniMaxFps", aniMaxFps)

    companion object {
        fun fromJson(obj: JSONObject?): CursorAppearanceConfig {
            if (obj == null) return CursorAppearanceConfig()
            val asset = if (obj.isNull("assetFile")) null else obj.optString("assetFile", "").ifBlank { null }
            return CursorAppearanceConfig(
                sourceKind = CursorSourceKind.fromKey(obj.optString("sourceKind")),
                builtInStyle = BuiltInCursorStyle.fromKey(obj.optString("builtInStyle")),
                assetFile = asset,
                sizePx = obj.optInt("sizePx", 64),
                keepAspectRatio = obj.optBoolean("keepAspectRatio", true),
                widthScale = obj.optDouble("widthScale", 1.0).toFloat(),
                heightScale = obj.optDouble("heightScale", 1.0).toFloat(),
                fillColorArgb = obj.optInt("fillColorArgb", 0xFF39FF14.toInt()),
                tintImported = obj.optBoolean("tintImported", false),
                opacity = obj.optDouble("opacity", 1.0).toFloat(),
                borderEnabled = obj.optBoolean("borderEnabled", true),
                borderColorArgb = obj.optInt("borderColorArgb", 0xFFFFFFFF.toInt()),
                borderWidthPx = obj.optDouble("borderWidthPx", 3.5).toFloat(),
                shadowEnabled = obj.optBoolean("shadowEnabled", false),
                shadowRadiusPx = obj.optDouble("shadowRadiusPx", 4.0).toFloat(),
                shadowColorArgb = obj.optInt("shadowColorArgb", 0x99000000.toInt()),
                rotationDegrees = obj.optDouble("rotationDegrees", 0.0).toFloat(),
                hotspotNormX = obj.optDouble("hotspotNormX", (6f / 64f).toDouble()).toFloat(),
                hotspotNormY = obj.optDouble("hotspotNormY", (6f / 64f).toDouble()).toFloat(),
                aniPlaybackMode = AniPlaybackMode.fromKey(obj.optString("aniPlaybackMode")),
                aniStaticFrameIndex = obj.optInt("aniStaticFrameIndex", 0),
                aniMaxFps = obj.optInt("aniMaxFps", 12),
            ).clamped()
        }
    }
}

data class SchemeSlotEntry(
    val role: CursorRole,
    val assetFile: String,
    val displayName: String = "",
    val format: String = "png",
    val hotspotNormX: Float = 0f,
    val hotspotNormY: Float = 0f,
    val originalWidth: Int = 64,
    val originalHeight: Int = 64,
    val frameCount: Int = 1,
    val sizeScale: Float = 1.0f,
    val animateInOverlay: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("role", role.key)
        .put("assetFile", assetFile)
        .put("displayName", displayName)
        .put("format", format)
        .put("hotspotNormX", hotspotNormX.toDouble())
        .put("hotspotNormY", hotspotNormY.toDouble())
        .put("originalWidth", originalWidth)
        .put("originalHeight", originalHeight)
        .put("frameCount", frameCount)
        .put("sizeScale", sizeScale.toDouble())
        .put("animateInOverlay", animateInOverlay)

    companion object {
        fun fromJson(obj: JSONObject): SchemeSlotEntry? {
            val role = CursorRole.fromKey(obj.optString("role")) ?: return null
            val asset = obj.optString("assetFile", "").trim()
            if (asset.isEmpty()) return null
            return SchemeSlotEntry(
                role = role,
                assetFile = asset,
                displayName = obj.optString("displayName", ""),
                format = obj.optString("format", "png"),
                hotspotNormX = obj.optDouble("hotspotNormX", 0.0).toFloat().coerceIn(0f, 1f),
                hotspotNormY = obj.optDouble("hotspotNormY", 0.0).toFloat().coerceIn(0f, 1f),
                originalWidth = obj.optInt("originalWidth", 64).coerceAtLeast(1),
                originalHeight = obj.optInt("originalHeight", 64).coerceAtLeast(1),
                frameCount = obj.optInt("frameCount", 1).coerceAtLeast(1),
                sizeScale = obj.optDouble("sizeScale", 1.0).toFloat().coerceIn(0.5f, 2.0f),
                animateInOverlay = obj.optBoolean("animateInOverlay", true),
            )
        }
    }
}

data class MotionEffectConfig(
    val enabled: Boolean = false,
    val type: MotionEffectType = MotionEffectType.NONE,
    val colorArgb: Int = 0xFF39FF14.toInt(),
    val leftClickColorArgb: Int = CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR,
    val rightClickColorArgb: Int = CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR,
    val particleDensity: Float = 1.0f,
    val sizeDp: Float = 14f,
    val trailLength: Int = 18,
    val lifetimeMs: Int = 550,
    val opacity: Float = 0.85f,
    val animationSpeed: Float = 1.0f,
    val targetFps: Int = 60,
    val quality: EffectQualityMode = EffectQualityMode.BALANCED,
) {
    val isActive: Boolean get() = type != MotionEffectType.NONE && type != MotionEffectType.CLICK_HIGHLIGHT && enabled

    /** Direct selection helper: selecting any supported non-NONE effect enables it; CLICK_HIGHLIGHT stays disabled. */
    fun withSelectedType(selected: MotionEffectType): MotionEffectConfig {
        val normalized = if (selected == MotionEffectType.CLICK_HIGHLIGHT) MotionEffectType.NONE else selected
        return copy(type = normalized, enabled = normalized != MotionEffectType.NONE).clamped()
    }

    fun clamped(): MotionEffectConfig {
        val normalizedType = if (type == MotionEffectType.CLICK_HIGHLIGHT) MotionEffectType.NONE else type
        return copy(
            type = normalizedType,
            enabled = normalizedType != MotionEffectType.NONE,
            particleDensity = particleDensity.coerceIn(0.2f, 2.0f),
            sizeDp = sizeDp.coerceIn(6f, 48f),
            trailLength = trailLength.coerceIn(6, 40),
            lifetimeMs = lifetimeMs.coerceIn(200, 1500),
            opacity = opacity.coerceIn(0.15f, 1.0f),
            animationSpeed = animationSpeed.coerceIn(0.4f, 2.0f),
            targetFps = targetFps.coerceIn(30, 60),
        )
    }

    fun toJson(): JSONObject {
        val normalized = clamped()
        return JSONObject()
            .put("directEffectSelection", true)
            .put("enabled", normalized.type != MotionEffectType.NONE)
            .put("type", normalized.type.key)
            .put("colorArgb", normalized.colorArgb)
            .put("leftClickColorArgb", normalized.leftClickColorArgb)
            .put("rightClickColorArgb", normalized.rightClickColorArgb)
            .put("particleDensity", normalized.particleDensity.toDouble())
            .put("sizeDp", normalized.sizeDp.toDouble())
            .put("trailLength", normalized.trailLength)
            .put("lifetimeMs", normalized.lifetimeMs)
            .put("opacity", normalized.opacity.toDouble())
            .put("animationSpeed", normalized.animationSpeed.toDouble())
            .put("targetFps", normalized.targetFps)
            .put("quality", normalized.quality.key)
    }

    companion object {
        fun fromJson(obj: JSONObject?): MotionEffectConfig {
            if (obj == null) return MotionEffectConfig()
            val directMode = obj.optBoolean("directEffectSelection", false)
            val legacyEnabled = obj.optBoolean("enabled", false)
            val parsedType = MotionEffectType.fromKey(obj.optString("type"))
            // DEV.13: Mouse Click Highlight is permanently retired; legacy configs migrate safely to NONE.
            val effectiveType = when {
                !directMode && !legacyEnabled -> MotionEffectType.NONE
                parsedType == MotionEffectType.CLICK_HIGHLIGHT -> MotionEffectType.NONE
                else -> parsedType
            }
            return MotionEffectConfig(
                enabled = effectiveType != MotionEffectType.NONE,
                type = effectiveType,
                colorArgb = obj.optInt("colorArgb", 0xFF39FF14.toInt()),
                leftClickColorArgb = obj.optInt("leftClickColorArgb", CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR),
                rightClickColorArgb = obj.optInt("rightClickColorArgb", CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR),
                particleDensity = obj.optDouble("particleDensity", 1.0).toFloat(),
                sizeDp = obj.optDouble("sizeDp", 14.0).toFloat(),
                trailLength = obj.optInt("trailLength", 18),
                lifetimeMs = obj.optInt("lifetimeMs", 550),
                opacity = obj.optDouble("opacity", 0.85).toFloat(),
                animationSpeed = obj.optDouble("animationSpeed", 1.0).toFloat(),
                targetFps = obj.optInt("targetFps", 60),
                quality = EffectQualityMode.fromKey(obj.optString("quality")),
            ).clamped()
        }
    }
}

data class CursorProfile(
    val id: String,
    val name: String,
    val appearance: CursorAppearanceConfig = CursorAppearanceConfig(),
    val schemeSlots: Map<CursorRole, SchemeSlotEntry> = emptyMap(),
    val oemRoleOverrides: Map<Int, CursorRole> = emptyMap(),
    val effect: MotionEffectConfig = MotionEffectConfig(),
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject {
        val slots = JSONArray()
        for ((_, entry) in schemeSlots.entries.sortedBy { it.key.ordinal }) {
            slots.put(entry.toJson())
        }
        val oemObj = JSONObject()
        for ((typeId, role) in oemRoleOverrides.entries.sortedBy { it.key }) {
            oemObj.put(typeId.toString(), role.key)
        }
        return JSONObject()
            .put("id", id)
            .put("name", name)
            .put("appearance", appearance.toJson())
            .put("schemeSlots", slots)
            .put("oemRoleOverrides", oemObj)
            .put("effect", effect.toJson())
            .put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): CursorProfile? {
            val id = obj.optString("id", "").trim()
            if (id.isEmpty()) return null
            val name = obj.optString("name", "Profile").ifBlank { "Profile" }
            val slotMap = linkedMapOf<CursorRole, SchemeSlotEntry>()
            val arr = obj.optJSONArray("schemeSlots")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i)?.let { SchemeSlotEntry.fromJson(it) }
                    if (item != null) slotMap[item.role] = item
                }
            }
            val oemMap = linkedMapOf<Int, CursorRole>()
            val oemObj = obj.optJSONObject("oemRoleOverrides")
            if (oemObj != null) {
                val keys = oemObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val idInt = key.toIntOrNull() ?: continue
                    val role = CursorRole.fromKey(oemObj.optString(key)) ?: continue
                    oemMap[idInt] = role
                }
            }
            return CursorProfile(
                id = id,
                name = name,
                appearance = CursorAppearanceConfig.fromJson(obj.optJSONObject("appearance")),
                schemeSlots = slotMap,
                oemRoleOverrides = oemMap,
                effect = MotionEffectConfig.fromJson(obj.optJSONObject("effect")),
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
            )
        }
    }
}

/**
 * Independent Full Cursor Overlay size preset (DEV.6).
 * Decoupled completely from Samsung Settings `mouse_pointer_size_step`.
 */
enum class OverlaySizePreset(
    val key: String,
    val presetScale: Float,
) {
    NORMAL("normal", SamsungPointerSizeSync.NORMAL_PRESET_SCALE),
    LARGE("large", SamsungPointerSizeSync.LARGE_PRESET_SCALE);

    /** Target overlay render size in px: `BASE_POINTER_SIZE_PX * presetScale * CURSORFX_SCALE_FACTOR` (43px / 86px). */
    fun targetSizePx(): Int = SamsungPointerSizeSync.overlayTargetSizePx(this)

    companion object {
        fun fromKey(key: String?): OverlaySizePreset =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) } ?: NORMAL
    }
}

data class CursorFxSettings(
    val enabled: Boolean = false,
    val autoApplyOnDexConnect: Boolean = false,
    val restoreOnDisconnect: Boolean = true,
    val defaultProfileId: String = DEFAULT_PROFILE_ID,
    val activeProfileId: String = DEFAULT_PROFILE_ID,
    val renderingMode: RenderingMode = RenderingMode.NATIVE,
    val renderBackend: RenderBackend = RenderBackend.HARDWARE_VIEW,
    val coordinateSpace: CursorCoordinateMapper.CoordinateSpace = CursorCoordinateMapper.CoordinateSpace.LOGICAL,
    val samplingTargetHz: Int = 0, // 0 = Auto (matches display refresh rate, 60..120Hz)
    val fullOverlayTimedSafetySec: Int = 0, // 0 = continuous with 4s Shizuku lease watchdog; >0 = hard session cap
    val autoSystemRegionFallback: Boolean = true, // DEV.4: Auto show native cursor over DeX taskbar / obstructed system bar
    val calibrationDebugEnabled: Boolean = false, // DEV.4 internal (hidden from user UI in DEV.5)
    val manualBackendPreference: String = "auto", // DEV.4 internal ("auto" always used in DEV.5)
    val pointerSizeStep: Int = SamsungPointerSizeSync.DEFAULT_STEP, // Legacy field retained for backup compatibility
    val overlaySizePreset: OverlaySizePreset = OverlaySizePreset.NORMAL, // DEV.6: Independent Full Overlay preset
) {
    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("autoApplyOnDexConnect", autoApplyOnDexConnect)
        .put("restoreOnDisconnect", restoreOnDisconnect)
        .put("defaultProfileId", defaultProfileId)
        .put("activeProfileId", activeProfileId)
        .put("renderingMode", renderingMode.key)
        .put("renderBackend", renderBackend.key)
        .put("coordinateSpace", coordinateSpace.key)
        .put("samplingTargetHz", samplingTargetHz)
        .put("fullOverlayTimedSafetySec", fullOverlayTimedSafetySec)
        .put("autoSystemRegionFallback", autoSystemRegionFallback)
        .put("calibrationDebugEnabled", calibrationDebugEnabled)
        .put("manualBackendPreference", manualBackendPreference)
        .put("pointerSizeStep", SamsungPointerSizeSync.clampUiStep(pointerSizeStep))
        .put("overlaySizePreset", overlaySizePreset.key)

    companion object {
        const val DEFAULT_PROFILE_ID = "default_neon"

        fun fromJson(obj: JSONObject?): CursorFxSettings {
            if (obj == null) return CursorFxSettings()
            return CursorFxSettings(
                enabled = obj.optBoolean("enabled", false),
                autoApplyOnDexConnect = obj.optBoolean("autoApplyOnDexConnect", false),
                restoreOnDisconnect = obj.optBoolean("restoreOnDisconnect", true),
                defaultProfileId = obj.optString("defaultProfileId", DEFAULT_PROFILE_ID).ifBlank { DEFAULT_PROFILE_ID },
                activeProfileId = obj.optString("activeProfileId", DEFAULT_PROFILE_ID).ifBlank { DEFAULT_PROFILE_ID },
                renderingMode = RenderingMode.fromKey(obj.optString("renderingMode")),
                renderBackend = RenderBackend.fromKey(obj.optString("renderBackend")),
                coordinateSpace = CursorCoordinateMapper.CoordinateSpace.fromKey(obj.optString("coordinateSpace")),
                samplingTargetHz = obj.optInt("samplingTargetHz", 0).let { if (it in setOf(0, 60, 90, 120)) it else 0 },
                fullOverlayTimedSafetySec = obj.optInt("fullOverlayTimedSafetySec", 0).coerceIn(0, 600),
                autoSystemRegionFallback = obj.optBoolean("autoSystemRegionFallback", true),
                calibrationDebugEnabled = obj.optBoolean("calibrationDebugEnabled", false),
                manualBackendPreference = obj.optString("manualBackendPreference", "auto").ifBlank { "auto" },
                pointerSizeStep = SamsungPointerSizeSync.clampUiStep(
                    obj.optInt("pointerSizeStep", SamsungPointerSizeSync.DEFAULT_STEP),
                ),
                overlaySizePreset = OverlaySizePreset.fromKey(obj.optString("overlaySizePreset")),
            )
        }
    }
}

/**
 * Pure JVM-testable math for target cursor dimensions and proportional + rotated hotspot coordinates.
 */
object CursorGeometryMath {
    data class TargetMetrics(
        val widthPx: Int,
        val heightPx: Int,
        val hotspotX: Float,
        val hotspotY: Float,
    )

    fun computeMetrics(
        sourceWidth: Int,
        sourceHeight: Int,
        config: CursorAppearanceConfig,
    ): TargetMetrics {
        val c = config.clamped()
        val srcW = sourceWidth.coerceAtLeast(1)
        val srcH = sourceHeight.coerceAtLeast(1)

        val baseW: Int
        val baseH: Int
        if (c.keepAspectRatio) {
            if (srcW >= srcH) {
                baseW = c.sizePx
                baseH = (c.sizePx * (srcH.toFloat() / srcW.toFloat())).roundToInt().coerceIn(16, 128)
            } else {
                baseH = c.sizePx
                baseW = (c.sizePx * (srcW.toFloat() / srcH.toFloat())).roundToInt().coerceIn(16, 128)
            }
        } else {
            baseW = (c.sizePx * c.widthScale).roundToInt().coerceIn(16, 160)
            baseH = (c.sizePx * c.heightScale).roundToInt().coerceIn(16, 160)
        }

        val unrotatedX = c.hotspotNormX * (baseW - 1).coerceAtLeast(1)
        val unrotatedY = c.hotspotNormY * (baseH - 1).coerceAtLeast(1)

        if (c.rotationDegrees == 0f) {
            return TargetMetrics(
                widthPx = baseW,
                heightPx = baseH,
                hotspotX = unrotatedX.coerceIn(0f, (baseW - 1).toFloat()),
                hotspotY = unrotatedY.coerceIn(0f, (baseH - 1).toFloat()),
            )
        }

        val cx = (baseW - 1) / 2f
        val cy = (baseH - 1) / 2f
        val rad = c.rotationDegrees * (PI / 180.0)
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        val dx = unrotatedX - cx
        val dy = unrotatedY - cy
        val rotX = cx + dx * cosA - dy * sinA
        val rotY = cy + dx * sinA + dy * cosA

        return TargetMetrics(
            widthPx = baseW,
            heightPx = baseH,
            hotspotX = rotX.coerceIn(0f, (baseW - 1).toFloat()),
            hotspotY = rotY.coerceIn(0f, (baseH - 1).toFloat()),
        )
    }
}
