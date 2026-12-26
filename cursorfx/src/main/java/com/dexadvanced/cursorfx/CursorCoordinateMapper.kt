package com.dexadvanced.cursorfx

/**
 * Pure JVM-testable coordinate mapper translating raw cursor samples from `IInputManager`
 * (logical or physical display space) into overlay window local coordinates and cursor draw origin.
 *
 * Guarantees:
 * - Zero hardcoded Display ID, resolution, DPI, taskbar offset, or aspect ratio.
 * - Handles display rotation (`0/90/180/270`), logical vs physical scaling, and overlay window origin offset.
 * - Preserves exact click hotspot alignment at all 4 corners and window edges.
 */
object CursorCoordinateMapper {
    enum class CoordinateSpace(val key: String) {
        LOGICAL("logical"),
        PHYSICAL("physical");

        companion object {
            fun fromKey(key: String?): CoordinateSpace =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: LOGICAL
        }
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
    )

    data class MappedPoint(
        val localX: Float,
        val localY: Float,
        val drawLeft: Float,
        val drawTop: Float,
    )

    /**
     * Maps a raw `(rawX, rawY)` sample from [space] into overlay window local coordinates
     * and computes bitmap draw top-left `(drawLeft, drawTop)` by subtracting `(hotspotX, hotspotY)`.
     */
    fun mapToOverlay(
        rawX: Float,
        rawY: Float,
        space: CoordinateSpace,
        geometry: DisplayGeometry,
        hotspotX: Float = 0f,
        hotspotY: Float = 0f,
    ): MappedPoint {
        val logW = geometry.logicalWidth.coerceAtLeast(1).toFloat()
        val logH = geometry.logicalHeight.coerceAtLeast(1).toFloat()

        // 1. Normalize raw coordinate into logical display space [0..logW, 0..logH].
        val logicalX: Float
        val logicalY: Float
        if (space == CoordinateSpace.PHYSICAL) {
            val physW = geometry.physicalWidth.coerceAtLeast(1).toFloat()
            val physH = geometry.physicalHeight.coerceAtLeast(1).toFloat()
            val nx = (rawX / physW).coerceIn(0f, 1f)
            val ny = (rawY / physH).coerceIn(0f, 1f)
            val (rx, ry) = when (geometry.rotation and 3) {
                1 -> ny to (1f - nx)           // ROTATION_90
                2 -> (1f - nx) to (1f - ny)    // ROTATION_180
                3 -> (1f - ny) to nx           // ROTATION_270
                else -> nx to ny               // ROTATION_0
            }
            logicalX = rx * logW
            logicalY = ry * logH
        } else {
            logicalX = rawX
            logicalY = rawY
        }

        // 2. Map logical display coordinates into overlay window local space.
        // If the overlay covers the full logical display with non-zero origin (e.g., insets/cutout),
        // subtract overlayOrigin; if overlay scaled size differs from logical size, scale cleanly.
        val ovW = geometry.overlayWidth.coerceAtLeast(1).toFloat()
        val ovH = geometry.overlayHeight.coerceAtLeast(1).toFloat()
        val shiftedX = logicalX - geometry.overlayOriginX.toFloat()
        val shiftedY = logicalY - geometry.overlayOriginY.toFloat()

        val scaleX = if (geometry.overlayOriginX == 0 && kotlin.math.abs(ovW - logW) > 1.5f) ovW / logW else 1f
        val scaleY = if (geometry.overlayOriginY == 0 && kotlin.math.abs(ovH - logH) > 1.5f) ovH / logH else 1f

        val localX = (shiftedX * scaleX).coerceIn(0f, ovW)
        val localY = (shiftedY * scaleY).coerceIn(0f, ovH)
        return MappedPoint(
            localX = localX,
            localY = localY,
            drawLeft = localX - hotspotX,
            drawTop = localY - hotspotY,
        )
    }
}
