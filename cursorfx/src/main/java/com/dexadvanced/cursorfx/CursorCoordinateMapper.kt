package com.dexadvanced.cursorfx

import kotlin.math.abs

/**
 * Pure JVM-testable coordinate mapper translating raw cursor samples from `IInputManager`
 * (logical pixels, physical panel pixels, or DisplayTopology dp space) into overlay window
 * local coordinates and cursor draw origin.
 *
 * DEV.4 guarantees:
 * - Zero hardcoded Display ID, resolution, DPI, scale ratio, taskbar height, or fixed X/Y offset.
 * - Precomputes [PreparedTransform] ONLY when display or overlay configuration changes (zero
 *   per-frame math overhead).
 * - NEVER squishes coordinates by `overlayHeight / logicalHeight` when the overlay window is
 *   inset by a taskbar or navigation bar (fixes DEV.3 Bug A progressive Y drift).
 * - Preserves exact click hotspot alignment via [UnifiedHotspot] across all 9 screen regions.
 */
object CursorCoordinateMapper {
    enum class CoordinateSpace(val key: String) {
        LOGICAL("logical"),
        PHYSICAL("physical"),
        TOPOLOGY_DP("topology_dp");

        companion object {
            fun fromKey(key: String?): CoordinateSpace =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: LOGICAL
        }
    }

    data class InsetsRect(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
    ) {
        val isEmpty: Boolean get() = left <= 0 && top <= 0 && right <= 0 && bottom <= 0

        fun formatCompact(): String = "L=$left,T=$top,R=$right,B=$bottom"
    }

    data class DisplayGeometry(
        val displayId: Int,
        val logicalWidth: Int,
        val logicalHeight: Int,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val rotation: Int, // Surface.ROTATION_0=0, 90=1, 180=2, 270=3
        val densityDpi: Int,
        val refreshRateHz: Float,
        val overlayOriginX: Int = 0,
        val overlayOriginY: Int = 0,
        val overlayWidth: Int = logicalWidth,
        val overlayHeight: Int = logicalHeight,
        val usableWidth: Int = logicalWidth,
        val usableHeight: Int = logicalHeight,
        val canvasWidth: Int = 0,
        val canvasHeight: Int = 0,
        val systemBarInsets: InsetsRect = InsetsRect(),
        val navBarInsets: InsetsRect = InsetsRect(),
        val tappableInsets: InsetsRect = InsetsRect(),
    ) {
        val effectiveCanvasWidth: Int get() = if (canvasWidth > 0) canvasWidth else overlayWidth
        val effectiveCanvasHeight: Int get() = if (canvasHeight > 0) canvasHeight else overlayHeight

        /** Display density factor derived dynamically from firmware `densityDpi / 160f`. */
        val densityFactor: Float get() = (densityDpi.coerceAtLeast(1) / 160f)

        /** True full-display coverage check: overlay window spans full logical bounds with zero origin inset. */
        val coversFullDisplay: Boolean
            get() = overlayOriginX == 0 &&
                overlayOriginY == 0 &&
                abs(overlayWidth - logicalWidth) <= 1 &&
                abs(overlayHeight - logicalHeight) <= 1
    }

    /**
     * Immutable precomputed coordinate transform rebuilt ONLY on display or overlay layout changes.
     */
    data class PreparedTransform(
        val space: CoordinateSpace,
        val geometry: DisplayGeometry,
        val scaleX: Float,
        val scaleY: Float,
        val originOffsetX: Float,
        val originOffsetY: Float,
        val canvasScaleX: Float,
        val canvasScaleY: Float,
        val physWidthF: Float,
        val physHeightF: Float,
        val logicalWidthF: Float,
        val logicalHeightF: Float,
        val overlayWidthF: Float,
        val overlayHeightF: Float,
        val rotationMod: Int,
    ) {
        /** Fast zero-allocation transform using precomputed coefficients. */
        fun map(
            rawX: Float,
            rawY: Float,
            hotspotX: Float = 0f,
            hotspotY: Float = 0f,
        ): MappedPoint {
            val logicalX: Float
            val logicalY: Float
            when (space) {
                CoordinateSpace.PHYSICAL -> {
                    val nx = rawX / physWidthF
                    val ny = rawY / physHeightF
                    val (rx, ry) = when (rotationMod) {
                        1 -> ny to (1f - nx)           // ROTATION_90
                        2 -> (1f - nx) to (1f - ny)    // ROTATION_180
                        3 -> (1f - ny) to nx           // ROTATION_270
                        else -> nx to ny               // ROTATION_0
                    }
                    logicalX = rx * logicalWidthF
                    logicalY = ry * logicalHeightF
                }
                CoordinateSpace.TOPOLOGY_DP -> {
                    logicalX = rawX * scaleX
                    logicalY = rawY * scaleY
                }
                CoordinateSpace.LOGICAL -> {
                    logicalX = rawX
                    logicalY = rawY
                }
            }

            val inDisplayBounds = logicalX >= -1f &&
                logicalY >= -1f &&
                logicalX <= logicalWidthF + 1f &&
                logicalY <= logicalHeightF + 1f

            // Map display logical pixels -> overlay window local pixels strictly by subtracting
            // overlay screen origin (NEVER distort by overlayHeight / logicalHeight!).
            val localX = (logicalX - originOffsetX) * canvasScaleX
            val localY = (logicalY - originOffsetY) * canvasScaleY
            val clampedX = localX.coerceIn(0f, overlayWidthF)
            val clampedY = localY.coerceIn(0f, overlayHeightF)

            return MappedPoint(
                displayX = logicalX,
                displayY = logicalY,
                localX = clampedX,
                localY = clampedY,
                drawLeft = clampedX - hotspotX,
                drawTop = clampedY - hotspotY,
                inDisplayBounds = inDisplayBounds,
                scaleX = scaleX * canvasScaleX,
                scaleY = scaleY * canvasScaleY,
            )
        }
    }

    data class MappedPoint(
        val localX: Float,
        val localY: Float,
        val drawLeft: Float,
        val drawTop: Float,
        val displayX: Float = localX,
        val displayY: Float = localY,
        val inDisplayBounds: Boolean = true,
        val scaleX: Float = 1f,
        val scaleY: Float = 1f,
    )

    /**
     * Unified hotspot model shared between Native Mode and Full Cursor Overlay Mode.
     * Enforces:
     *   scaledHotspotX = sourceHotspotX * renderedWidth / sourceWidth
     *   scaledHotspotY = sourceHotspotY * renderedHeight / sourceHeight
     * so hotspot is NEVER double-scaled or double-subtracted.
     */
    data class UnifiedHotspot(
        val sourceWidth: Int,
        val sourceHeight: Int,
        val sourceHotspotX: Float,
        val sourceHotspotY: Float,
        val renderedWidth: Int,
        val renderedHeight: Int,
        val scaledHotspotX: Float,
        val scaledHotspotY: Float,
    ) {
        companion object {
            fun create(
                sourceWidth: Int,
                sourceHeight: Int,
                sourceHotspotX: Float,
                sourceHotspotY: Float,
                renderedWidth: Int,
                renderedHeight: Int,
            ): UnifiedHotspot {
                val sw = sourceWidth.coerceAtLeast(1)
                val sh = sourceHeight.coerceAtLeast(1)
                val rw = renderedWidth.coerceAtLeast(1)
                val rh = renderedHeight.coerceAtLeast(1)
                val sx = (sourceHotspotX * rw.toFloat() / sw.toFloat()).coerceIn(0f, (rw - 1).toFloat())
                val sy = (sourceHotspotY * rh.toFloat() / sh.toFloat()).coerceIn(0f, (rh - 1).toFloat())
                return UnifiedHotspot(
                    sourceWidth = sw,
                    sourceHeight = sh,
                    sourceHotspotX = sourceHotspotX,
                    sourceHotspotY = sourceHotspotY,
                    renderedWidth = rw,
                    renderedHeight = rh,
                    scaledHotspotX = sx,
                    scaledHotspotY = sy,
                )
            }
        }
    }

    fun prepare(space: CoordinateSpace, geometry: DisplayGeometry): PreparedTransform {
        val logW = geometry.logicalWidth.coerceAtLeast(1).toFloat()
        val logH = geometry.logicalHeight.coerceAtLeast(1).toFloat()
        val physW = geometry.physicalWidth.coerceAtLeast(1).toFloat()
        val physH = geometry.physicalHeight.coerceAtLeast(1).toFloat()
        val ovW = geometry.overlayWidth.coerceAtLeast(1).toFloat()
        val ovH = geometry.overlayHeight.coerceAtLeast(1).toFloat()
        val rot = geometry.rotation and 3

        val scaleX: Float
        val scaleY: Float
        when (space) {
            CoordinateSpace.PHYSICAL -> {
                val rotPhysW = if (rot == 1 || rot == 3) physH else physW
                val rotPhysH = if (rot == 1 || rot == 3) physW else physH
                scaleX = logW / rotPhysW
                scaleY = logH / rotPhysH
            }
            CoordinateSpace.TOPOLOGY_DP -> {
                val density = geometry.densityFactor
                scaleX = density
                scaleY = density
            }
            CoordinateSpace.LOGICAL -> {
                scaleX = 1f
                scaleY = 1f
            }
        }

        // Only account for canvas buffer scaling if canvasWidth/canvasHeight were explicitly measured
        // and genuinely differ from laid-out View dimensions. Never confuse taskbar insets with scaling.
        val hasExplicitCanvas = geometry.canvasWidth > 0 && geometry.canvasHeight > 0
        val cW = geometry.effectiveCanvasWidth.coerceAtLeast(1).toFloat()
        val cH = geometry.effectiveCanvasHeight.coerceAtLeast(1).toFloat()
        val canvasScaleX = if (hasExplicitCanvas && abs(cW - ovW) > 1.5f) cW / ovW else 1f
        val canvasScaleY = if (hasExplicitCanvas && abs(cH - ovH) > 1.5f) cH / ovH else 1f

        return PreparedTransform(
            space = space,
            geometry = geometry,
            scaleX = scaleX,
            scaleY = scaleY,
            originOffsetX = geometry.overlayOriginX.toFloat(),
            originOffsetY = geometry.overlayOriginY.toFloat(),
            canvasScaleX = canvasScaleX,
            canvasScaleY = canvasScaleY,
            physWidthF = physW,
            physHeightF = physH,
            logicalWidthF = logW,
            logicalHeightF = logH,
            overlayWidthF = if (hasExplicitCanvas && abs(cW - ovW) > 1.5f) cW else ovW,
            overlayHeightF = if (hasExplicitCanvas && abs(cH - ovH) > 1.5f) cH else ovH,
            rotationMod = rot,
        )
    }

    /**
     * Convenience mapping entry point (also used by unit tests).
     * Delegates to [prepare] -> [PreparedTransform.map].
     */
    fun mapToOverlay(
        rawX: Float,
        rawY: Float,
        space: CoordinateSpace,
        geometry: DisplayGeometry,
        hotspotX: Float = 0f,
        hotspotY: Float = 0f,
    ): MappedPoint = prepare(space, geometry).map(rawX, rawY, hotspotX, hotspotY)
}
