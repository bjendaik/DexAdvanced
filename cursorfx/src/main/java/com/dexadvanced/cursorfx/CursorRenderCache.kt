package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import kotlin.math.roundToInt

/**
 * Immutable, pre-decoded Bitmap & ANI frame cache for all [CursorRole]s in a [CursorProfile].
 * Built off the UI/render thread whenever the profile changes so switching Pointer Types
 * and stepping `.ani` frames at 60–120 Hz performs ZERO disk I/O and ZERO Bitmap decoding!
 */
class CursorRenderCache private constructor(
    val profileId: String,
    val oemRoleOverrides: Map<Int, CursorRole>,
    private val roles: Map<CursorRole, CachedRoleAsset>,
) {
    data class CachedFrame(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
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

        fun build(context: Context, profile: CursorProfile): CursorRenderCache {
            val baseApp = profile.appearance.clamped()
            val map = LinkedHashMap<CursorRole, CachedRoleAsset>(CursorRole.entries.size)

            for (role in CursorRole.entries) {
                val slot = profile.schemeSlots[role]
                val asset = when {
                    role == CursorRole.NORMAL && baseApp.sourceKind != CursorSourceKind.BUILTIN && !baseApp.assetFile.isNullOrBlank() ->
                        decodeSlotAsset(context, role, baseApp.assetFile, baseApp, animate = baseApp.aniPlaybackMode == AniPlaybackMode.ANIMATED_SYSTEM)
                    slot != null -> {
                        val slotSize = (baseApp.sizePx * slot.sizeScale).roundToInt().coerceIn(24, 128)
                        val slotApp = baseApp.copy(
                            sourceKind = if (slot.format == "ani") CursorSourceKind.IMPORTED_ANI else CursorSourceKind.IMPORTED_STATIC,
                            assetFile = slot.assetFile,
                            sizePx = slotSize,
                            hotspotNormX = slot.hotspotNormX,
                            hotspotNormY = slot.hotspotNormY,
                        )
                        decodeSlotAsset(context, role, slot.assetFile, slotApp, animate = slot.animateInOverlay)
                    }
                    else -> buildBuiltInAsset(role, baseApp)
                }
                map[role] = asset ?: buildBuiltInAsset(role, baseApp)
            }

            return CursorRenderCache(
                profileId = profile.id,
                oemRoleOverrides = profile.oemRoleOverrides,
                roles = map,
            )
        }

        private fun buildBuiltInAsset(role: CursorRole, app: CursorAppearanceConfig): CachedRoleAsset {
            val rendered = CursorBitmapFactory.renderBuiltInRoleCursor(role, app)
            return CachedRoleAsset(
                role = role,
                frames = listOf(CachedFrame(rendered.bitmap, rendered.hotspotX, rendered.hotspotY)),
                stepFrameIndices = intArrayOf(0),
                stepDurationsMs = longArrayOf(1000L),
                totalCycleMs = 0L,
            )
        }

        private fun decodeSlotAsset(
            context: Context,
            role: CursorRole,
            assetFile: String,
            app: CursorAppearanceConfig,
            animate: Boolean,
        ): CachedRoleAsset? {
            if (app.sourceKind == CursorSourceKind.IMPORTED_ANI || assetFile.endsWith(".ani", ignoreCase = true)) {
                val ani = CursorFxProfileStore.decodeAssetAni(context, assetFile, app.sizePx) ?: return null
                return try {
                    val maxFrames = ani.frames.size.coerceAtMost(MAX_CACHED_ANI_FRAMES)
                    if (!animate || maxFrames <= 1) {
                        val idx = app.aniStaticFrameIndex.coerceIn(0, maxFrames - 1)
                        val rendered = CursorBitmapFactory.renderCursor(app, ani.frames[idx].bitmap)
                        CachedRoleAsset(
                            role = role,
                            frames = listOf(CachedFrame(rendered.bitmap, rendered.hotspotX, rendered.hotspotY)),
                            stepFrameIndices = intArrayOf(0),
                            stepDurationsMs = longArrayOf(1000L),
                            totalCycleMs = 0L,
                        )
                    } else {
                        val frames = ArrayList<CachedFrame>(maxFrames)
                        for (i in 0 until maxFrames) {
                            val rendered = CursorBitmapFactory.renderCursor(app, ani.frames[i].bitmap)
                            frames.add(CachedFrame(rendered.bitmap, rendered.hotspotX, rendered.hotspotY))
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
                    frames = listOf(CachedFrame(rendered.bitmap, rendered.hotspotX, rendered.hotspotY)),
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
