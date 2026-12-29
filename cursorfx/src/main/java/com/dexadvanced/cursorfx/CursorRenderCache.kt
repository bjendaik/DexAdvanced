package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Immutable, pre-decoded Bitmap & ANI frame cache for all [CursorRole]s in a [CursorProfile].
 * Built off the UI/render thread whenever the profile or Samsung pointer size changes so switching
 * Pointer Types, crossing taskbar/system popups, and stepping `.ani` frames at 60–120 Hz performs
 * ZERO disk I/O and ZERO Bitmap decoding!
 *
 * DEV.5 Unified Hybrid guarantees:
 * - Uses ONE unified `effectiveSizePx` synced with Samsung Settings (`mouse_pointer_size_step`)
 *   for BOTH Native Bitmap fallback and Full Cursor Overlay (zero double-scaling).
 * - Preserves original imported artwork faithfully (no artificial tints, borders, shadows, rotation,
 *   or aspect-ratio distortion).
 * - Automatically animates any multi-frame `.ani` cursor (no manual animation toggle) and preserves
 *   per-frame `(hotspotX, hotspotY)` across all frames.
 * - Pre-encodes the static `NORMAL` frame PNG bytes + hotspot ONCE for instant Native Bitmap fallback
 *   when entering taskbar or system popups.
 */
class CursorRenderCache private constructor(
    val profileId: String,
    val effectiveSizePx: Int,
    val oemRoleOverrides: Map<Int, CursorRole>,
    val hasCustomNormalCursor: Boolean,
    val nativeFallbackPngBytes: ByteArray?,
    val nativeFallbackHotspotX: Float,
    val nativeFallbackHotspotY: Float,
    val nativeFallbackWidth: Int,
    val nativeFallbackHeight: Int,
    val nativeFallbackSamsungStep: Int,
    private val roles: Map<CursorRole, CachedRoleAsset>,
) {
    data class EncodedNativeFallback(
        val pngBytes: ByteArray,
        val hotspotX: Float,
        val hotspotY: Float,
        val width: Int,
        val height: Int,
        val samsungStep: Int,
    )

    data class CachedFrame(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
        val sourceWidth: Int = bitmap.width,
        val sourceHeight: Int = bitmap.height,
        val sourceHotspotX: Float = hotspotX,
        val sourceHotspotY: Float = hotspotY,
    )

    data class CachedRoleAsset(
        val role: CursorRole,
        val frames: List<CachedFrame>,
        val stepFrameIndices: IntArray,
        val stepDurationsMs: LongArray,
        val totalCycleMs: Long,
    ) {
        val isAnimated: Boolean get() = frames.size > 1 && stepFrameIndices.size > 1 && totalCycleMs > 0L

        /** Zero-allocation monotonic lookup of the active frame at [nowMs]. */
        fun frameAt(nowMs: Long): CachedFrame {
            if (!isAnimated) return frames[0]
            var t = ((nowMs % totalCycleMs) + totalCycleMs) % totalCycleMs
            for (i in stepDurationsMs.indices) {
                val dur = stepDurationsMs[i]
                if (t < dur) {
                    val idx = stepFrameIndices[i].coerceIn(0, frames.lastIndex)
                    return frames[idx]
                }
                t -= dur
            }
            return frames[0]
        }
    }

    fun assetFor(role: CursorRole): CachedRoleAsset? = roles[role] ?: roles[CursorRole.NORMAL]

    /**
     * Re-encodes ONLY the Native Bitmap fallback PNG & hotspot for [samsungRawStep] from the
     * already-decoded `NORMAL` frame in memory. Never mutates or recycles Full Overlay bitmaps
     * and performs zero disk I/O or `.ani` re-decoding.
     */
    fun encodeNativeFallbackForSamsungStep(samsungRawStep: Int): EncodedNativeFallback? {
        if (!hasCustomNormalCursor) return null
        val normalFrame = roles[CursorRole.NORMAL]?.frames?.firstOrNull() ?: return null
        return encodeNativeFallback(normalFrame, samsungRawStep)
    }

    fun recycleAll() {
        val seen = HashSet<Bitmap>()
        roles.values.forEach { asset ->
            asset.frames.forEach { f ->
                if (seen.add(f.bitmap) && !f.bitmap.isRecycled) {
                    f.bitmap.recycle()
                }
            }
        }
    }

    companion object {
        private const val MAX_CACHED_ANI_FRAMES = 48

        private fun encodeNativeFallback(
            normalFrame: CachedFrame?,
            samsungRawStep: Int,
        ): EncodedNativeFallback? {
            if (normalFrame == null || normalFrame.bitmap.isRecycled) return null
            val cleanStep = SamsungPointerSizeSync.clampRawStep(samsungRawStep)
            val srcBmp = normalFrame.bitmap
            // DEV.6: Derive Native Bitmap size STRICTLY from samsungRawStep (never from Overlay preset!).
            val samsungTargetPx = SamsungPointerSizeSync.effectiveSizePxForRawStep(cleanStep).coerceIn(32, 128)
            val nativeTarget = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(samsungTargetPx, cleanStep)
            val maxSrc = maxOf(srcBmp.width, srcBmp.height).coerceAtLeast(1)
            val scale = nativeTarget.toFloat() / maxSrc.toFloat()
            val nativeW = (srcBmp.width * scale).roundToInt().coerceAtLeast(1)
            val nativeH = (srcBmp.height * scale).roundToInt().coerceAtLeast(1)
            return if (nativeW == srcBmp.width && nativeH == srcBmp.height) {
                EncodedNativeFallback(
                    pngBytes = CursorBitmapFactory.encodePng(srcBmp),
                    hotspotX = normalFrame.hotspotX,
                    hotspotY = normalFrame.hotspotY,
                    width = nativeW,
                    height = nativeH,
                    samsungStep = cleanStep,
                )
            } else {
                val scaled = Bitmap.createScaledBitmap(srcBmp, nativeW, nativeH, true).apply {
                    density = Bitmap.DENSITY_NONE
                }
                val bytes = try {
                    CursorBitmapFactory.encodePng(scaled)
                } finally {
                    if (scaled !== srcBmp && !scaled.isRecycled) scaled.recycle()
                }
                EncodedNativeFallback(
                    pngBytes = bytes,
                    hotspotX = normalFrame.hotspotX * (nativeW.toFloat() / srcBmp.width.coerceAtLeast(1)),
                    hotspotY = normalFrame.hotspotY * (nativeH.toFloat() / srcBmp.height.coerceAtLeast(1)),
                    width = nativeW,
                    height = nativeH,
                    samsungStep = cleanStep,
                )
            }
        }

        private fun encodeRenderedNativeFallback(
            rendered: CursorBitmapFactory.RenderedCursor,
            cleanStep: Int,
        ): EncodedNativeFallback = EncodedNativeFallback(
            pngBytes = CursorBitmapFactory.encodePng(rendered.bitmap),
            hotspotX = rendered.hotspotX,
            hotspotY = rendered.hotspotY,
            width = rendered.bitmap.width,
            height = rendered.bitmap.height,
            samsungStep = cleanStep,
        )

        /**
         * Single-pass Native Bitmap Fallback builder directly from the original highest-quality
         * cursor asset (`.cur`/`.ani`/`.png`) at [nativeTargetSizePx] (~43px across Samsung 1..2).
         * Preserves the exact DEV.3 pipeline and NEVER receives Overlay preset size.
         */
        private fun buildNativeFallbackFromSource(
            context: Context,
            profile: CursorProfile,
            normalBaseApp: CursorAppearanceConfig,
            nativeTargetSizePx: Int,
            cleanStep: Int,
        ): EncodedNativeFallback? {
            val normalSlot = profile.schemeSlots[CursorRole.NORMAL]
            val useBaseAsset = normalBaseApp.sourceKind != CursorSourceKind.BUILTIN && !normalBaseApp.assetFile.isNullOrBlank()
            val assetFile = when {
                useBaseAsset -> normalBaseApp.assetFile
                normalSlot != null -> normalSlot.assetFile
                else -> return null
            } ?: return null

            val isAni = (useBaseAsset && normalBaseApp.sourceKind == CursorSourceKind.IMPORTED_ANI) ||
                (!useBaseAsset && normalSlot?.format == "ani") ||
                assetFile.endsWith(".ani", ignoreCase = true)

            val nativeApp = if (useBaseAsset) {
                normalBaseApp.copy(sizePx = nativeTargetSizePx).normalizedForDev5(nativeTargetSizePx)
            } else {
                val slot = normalSlot ?: return null
                normalBaseApp.copy(
                    sourceKind = if (isAni) CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                    assetFile = slot.assetFile,
                    sizePx = nativeTargetSizePx,
                    hotspotNormX = slot.hotspotNormX,
                    hotspotNormY = slot.hotspotNormY,
                ).normalizedForDev5(nativeTargetSizePx)
            }

            if (isAni) {
                val ani = CursorFxProfileStore.decodeAssetAni(context, assetFile, nativeTargetSizePx) ?: return null
                return try {
                    val f0 = ani.frames.firstOrNull() ?: return null
                    val f0NativeNormX = f0.hotspotX / (f0.bitmap.width - 1).coerceAtLeast(1)
                    val f0NativeNormY = f0.hotspotY / (f0.bitmap.height - 1).coerceAtLeast(1)
                    val userOverrodeHotspot = abs(nativeApp.hotspotNormX - f0NativeNormX) > 0.03f ||
                        abs(nativeApp.hotspotNormY - f0NativeNormY) > 0.03f
                    val exactHs = if (!userOverrodeHotspot) f0.hotspotX to f0.hotspotY else null
                    val rendered = CursorBitmapFactory.renderCursor(nativeApp, f0.bitmap, exactSourceHotspot = exactHs)
                    try {
                        encodeRenderedNativeFallback(rendered, cleanStep)
                    } finally {
                        if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle()
                    }
                } finally {
                    ani.recycle()
                }
            }

            val staticBmp = CursorFxProfileStore.decodeAssetStaticBitmap(context, assetFile, nativeTargetSizePx) ?: return null
            return try {
                val rendered = CursorBitmapFactory.renderCursor(nativeApp, staticBmp)
                try {
                    encodeRenderedNativeFallback(rendered, cleanStep)
                } finally {
                    if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle()
                }
            } finally {
                if (!staticBmp.isRecycled) staticBmp.recycle()
            }
        }

        fun build(
            context: Context,
            profile: CursorProfile,
            effectiveSizePx: Int = OverlaySizePreset.NORMAL.targetSizePx(),
            samsungSizeStep: Int = SamsungPointerSizeSync.DEFAULT_STEP,
        ): CursorRenderCache {
            val baseApp = profile.appearance.normalizedForDev5(effectiveSizePx)
            val map = LinkedHashMap<CursorRole, CachedRoleAsset>(CursorRole.entries.size)

            var hasCustomNormal = false
            for (role in CursorRole.entries) {
                val slot = profile.schemeSlots[role]
                val asset = when {
                    role == CursorRole.NORMAL && baseApp.sourceKind != CursorSourceKind.BUILTIN && !baseApp.assetFile.isNullOrBlank() -> {
                        hasCustomNormal = true
                        decodeSlotAsset(context, role, baseApp.assetFile, baseApp)
                    }
                    slot != null -> {
                        if (role == CursorRole.NORMAL) hasCustomNormal = true
                        val slotApp = baseApp.copy(
                            sourceKind = if (slot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                            assetFile = slot.assetFile,
                            sizePx = effectiveSizePx,
                            hotspotNormX = slot.hotspotNormX,
                            hotspotNormY = slot.hotspotNormY,
                        ).normalizedForDev5(effectiveSizePx)
                        decodeSlotAsset(context, role, slot.assetFile, slotApp)
                    }
                    else -> buildBuiltInAsset(role, baseApp)
                }
                map[role] = asset ?: buildBuiltInAsset(role, baseApp)
            }

            // DEV.6: Native Fallback size is derived STRICTLY from `samsungSizeStep` using DEV.3 formula,
            // NEVER from Overlay preset (`effectiveSizePx` / `baseApp.sizePx`).
            val cleanStep = SamsungPointerSizeSync.clampRawStep(samsungSizeStep)
            val samsungTargetPx = SamsungPointerSizeSync.effectiveSizePxForRawStep(cleanStep).coerceIn(32, 128)
            val nativeTargetSize = SamsungPointerSizeSync.nativeInputSizeForTargetAndRawStep(samsungTargetPx, cleanStep)
            val normalFrame = map[CursorRole.NORMAL]?.frames?.firstOrNull()
            val encoded = when {
                !hasCustomNormal -> null
                normalFrame != null && maxOf(normalFrame.bitmap.width, normalFrame.bitmap.height) == nativeTargetSize ->
                    encodeNativeFallback(normalFrame, cleanStep)
                else -> buildNativeFallbackFromSource(context, profile, baseApp, nativeTargetSize, cleanStep)
                    ?: encodeNativeFallback(normalFrame, cleanStep)
            }

            return CursorRenderCache(
                profileId = profile.id,
                effectiveSizePx = effectiveSizePx,
                oemRoleOverrides = profile.oemRoleOverrides,
                hasCustomNormalCursor = hasCustomNormal,
                nativeFallbackPngBytes = encoded?.pngBytes,
                nativeFallbackHotspotX = encoded?.hotspotX ?: 0f,
                nativeFallbackHotspotY = encoded?.hotspotY ?: 0f,
                nativeFallbackWidth = encoded?.width ?: 0,
                nativeFallbackHeight = encoded?.height ?: 0,
                nativeFallbackSamsungStep = encoded?.samsungStep ?: cleanStep,
                roles = map,
            )
        }

        private fun buildBuiltInAsset(role: CursorRole, app: CursorAppearanceConfig): CachedRoleAsset {
            val rendered = CursorBitmapFactory.renderBuiltInRoleCursor(role, app)
            return CachedRoleAsset(
                role = role,
                frames = listOf(toCachedFrame(rendered)),
                stepFrameIndices = intArrayOf(0),
                stepDurationsMs = longArrayOf(1000L),
                totalCycleMs = 0L,
            )
        }

        private fun toCachedFrame(r: CursorBitmapFactory.RenderedCursor): CachedFrame = CachedFrame(
            bitmap = r.bitmap,
            hotspotX = r.hotspotX,
            hotspotY = r.hotspotY,
            sourceWidth = r.sourceWidth,
            sourceHeight = r.sourceHeight,
            sourceHotspotX = r.sourceHotspotX,
            sourceHotspotY = r.sourceHotspotY,
        )

        private fun decodeSlotAsset(
            context: Context,
            role: CursorRole,
            assetFile: String,
            app: CursorAppearanceConfig,
        ): CachedRoleAsset? {
            if (app.sourceKind == CursorSourceKind.IMPORTED_ANI || assetFile.endsWith(".ani", ignoreCase = true)) {
                val ani = CursorFxProfileStore.decodeAssetAni(context, assetFile, app.sizePx) ?: return null
                return try {
                    val maxFrames = ani.frames.size.coerceAtMost(MAX_CACHED_ANI_FRAMES)
                    val f0 = ani.frames[0]
                    val f0NativeNormX = f0.hotspotX / (f0.bitmap.width - 1).coerceAtLeast(1)
                    val f0NativeNormY = f0.hotspotY / (f0.bitmap.height - 1).coerceAtLeast(1)
                    val userOverrodeHotspot = abs(app.hotspotNormX - f0NativeNormX) > 0.03f ||
                        abs(app.hotspotNormY - f0NativeNormY) > 0.03f

                    if (maxFrames <= 1) {
                        val exactHs = if (!userOverrodeHotspot) f0.hotspotX to f0.hotspotY else null
                        val rendered = CursorBitmapFactory.renderCursor(app, f0.bitmap, exactSourceHotspot = exactHs)
                        CachedRoleAsset(
                            role = role,
                            frames = listOf(toCachedFrame(rendered)),
                            stepFrameIndices = intArrayOf(0),
                            stepDurationsMs = longArrayOf(1000L),
                            totalCycleMs = 0L,
                        )
                    } else {
                        val frames = ArrayList<CachedFrame>(maxFrames)
                        for (i in 0 until maxFrames) {
                            val fr = ani.frames[i]
                            val exactHs = if (!userOverrodeHotspot) fr.hotspotX to fr.hotspotY else null
                            val rendered = CursorBitmapFactory.renderCursor(app, fr.bitmap, exactSourceHotspot = exactHs)
                            frames.add(toCachedFrame(rendered))
                        }
                        val stepIndices = IntArray(ani.stepFrameIndices.size) { i ->
                            ani.stepFrameIndices[i].coerceIn(0, frames.lastIndex)
                        }
                        val stepDurations = LongArray(ani.stepDurationsMs.size) { i ->
                            ani.stepDurationsMs[i].coerceAtLeast(33L)
                        }
                        var total = 0L
                        stepDurations.forEach { total += it }
                        CachedRoleAsset(
                            role = role,
                            frames = frames,
                            stepFrameIndices = stepIndices,
                            stepDurationsMs = stepDurations,
                            totalCycleMs = total,
                        )
                    }
                } finally {
                    ani.recycle()
                }
            }

            val staticBmp = CursorFxProfileStore.decodeAssetStaticBitmap(context, assetFile, app.sizePx) ?: return null
            return try {
                val rendered = CursorBitmapFactory.renderCursor(app, staticBmp)
                CachedRoleAsset(
                    role = role,
                    frames = listOf(toCachedFrame(rendered)),
                    stepFrameIndices = intArrayOf(0),
                    stepDurationsMs = longArrayOf(1000L),
                    totalCycleMs = 0L,
                )
            } finally {
                if (!staticBmp.isRecycled) staticBmp.recycle()
            }
        }
    }
}
