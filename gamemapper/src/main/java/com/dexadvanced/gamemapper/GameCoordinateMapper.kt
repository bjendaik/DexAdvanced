package com.dexadvanced.gamemapper

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure coordinate converter between normalized game coordinates ([0f..1f]) and absolute display pixels.
 *
 * Design invariants:
 * - Never hardcodes 1920x1080 or any fixed aspect ratio.
 * - Maps strictly within the game's verified [GameBounds.contentBounds] (excluding DeX title/caption bar,
 *   taskbar, and letterbox insets when reported by window/app bounds).
 * - Clamps output coordinates safely inside both content bounds and target display dimensions.
 */
object GameCoordinateMapper {

    data class PixelPoint(
        val x: Float,
        val y: Float,
    )

    data class NormalizedPoint(
        val nx: Float,
        val ny: Float,
    )

    data class PixelRegion(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val width: Float get() = (right - left).coerceAtLeast(1f)
        val height: Float get() = (bottom - top).coerceAtLeast(1f)
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    /** Converts normalized coordinates [0..1] inside [bounds.contentBounds] to display pixels. */
    fun toDisplayPixels(bounds: GameBounds, nx: Float, ny: Float): PixelPoint? {
        if (!bounds.isReliable) return null
        val content = bounds.contentBounds
        val safeNx = if (nx.isFinite()) nx.coerceIn(0f, 1f) else 0.5f
        val safeNy = if (ny.isFinite()) ny.coerceIn(0f, 1f) else 0.5f
        val rawX = content.left + safeNx * content.width
        val rawY = content.top + safeNy * content.height
        val clampedX = rawX.coerceIn(
            (content.left + 1).toFloat(),
            min(content.right - 1, bounds.displayWidthPx - 1).toFloat().coerceAtLeast((content.left + 1).toFloat()),
        )
        val clampedY = rawY.coerceIn(
            (content.top + 1).toFloat(),
            min(content.bottom - 1, bounds.displayHeightPx - 1).toFloat().coerceAtLeast((content.top + 1).toFloat()),
        )
        return PixelPoint(clampedX, clampedY)
    }

    /** Converts a local pixel coordinate inside the overlay (origin = contentBounds.topLeft) to normalized [0..1]. */
    fun localOverlayToNormalized(localX: Float, localY: Float, overlayWidthPx: Int, overlayHeightPx: Int): NormalizedPoint {
        val w = overlayWidthPx.coerceAtLeast(1).toFloat()
        val h = overlayHeightPx.coerceAtLeast(1).toFloat()
        return NormalizedPoint(
            nx = GameMapperConstants.clampNorm(localX / w),
            ny = GameMapperConstants.clampNorm(localY / h),
        )
    }

    /** Converts a display pixel coordinate into normalized [0..1] inside [bounds.contentBounds]. */
    fun displayPixelsToNormalized(bounds: GameBounds, px: Float, py: Float): NormalizedPoint? {
        if (!bounds.isReliable) return null
        val content = bounds.contentBounds
        val nx = (px - content.left) / content.width.toFloat()
        val ny = (py - content.top) / content.height.toFloat()
        return NormalizedPoint(
            nx = GameMapperConstants.clampNorm(nx),
            ny = GameMapperConstants.clampNorm(ny),
        )
    }

    /**
     * Computes joystick/button radius in display pixels using min(contentWidth, contentHeight)
     * so circular controls stay circular across landscape, portrait, and resized freeform windows.
     */
    fun radiusToPixels(bounds: GameBounds, radiusNorm: Float): Float {
        if (!bounds.isReliable) return 0f
        val shortEdge = min(bounds.contentBounds.width, bounds.contentBounds.height).toFloat()
        val safeNorm = radiusNorm.coerceIn(GameMapperConstants.MIN_CONTROL_RADIUS, GameMapperConstants.MAX_CONTROL_RADIUS)
        return (shortEdge * safeNorm).coerceAtLeast(18f)
    }

    /** Computes the Look control drag region in display pixels, strictly clamped within contentBounds. */
    fun lookRegionToPixels(bounds: GameBounds, control: MappingControl.Look): PixelRegion? {
        if (!bounds.isReliable) return null
        val content = bounds.contentBounds
        val halfW = (content.width * control.widthNorm * 0.5f).coerceAtLeast(36f)
        val halfH = (content.height * control.heightNorm * 0.5f).coerceAtLeast(36f)
        val cx = content.left + control.centerX.coerceIn(0.05f, 0.95f) * content.width
        val cy = content.top + control.centerY.coerceIn(0.05f, 0.95f) * content.height
        val minLeft = (content.left + 4).toFloat()
        val minTop = (content.top + 4).toFloat()
        val maxRight = min(content.right - 4, bounds.displayWidthPx - 4).toFloat().coerceAtLeast(minLeft + 24f)
        val maxBottom = min(content.bottom - 4, bounds.displayHeightPx - 4).toFloat().coerceAtLeast(minTop + 24f)
        val left = (cx - halfW).coerceIn(minLeft, maxRight - 24f)
        val top = (cy - halfH).coerceIn(minTop, maxBottom - 24f)
        val right = (cx + halfW).coerceIn(left + 24f, maxRight)
        val bottom = (cy + halfH).coerceIn(top + 24f, maxBottom)
        return PixelRegion(left, top, right, bottom)
    }

    /**
     * Derives reliable content bounds from outer task/window bounds, optional appBounds, workArea (taskbar),
     * and freeform window caption bar height when the window is not fullscreen.
     */
    fun deriveContentBounds(
        displayId: Int,
        displayWidthPx: Int,
        displayHeightPx: Int,
        workArea: PixelRect,
        windowBounds: PixelRect,
        appBounds: PixelRect?,
        isFreeform: Boolean,
        dpi: Int,
        focused: Boolean,
        source: String,
    ): GameBounds {
        val safeWork = if (workArea.isValid) workArea else PixelRect.fromDisplaySize(displayWidthPx, displayHeightPx)
        val clippedWindow = PixelRect(
            left = windowBounds.left.coerceIn(0, displayWidthPx),
            top = windowBounds.top.coerceIn(0, displayHeightPx),
            right = windowBounds.right.coerceIn(0, displayWidthPx),
            bottom = windowBounds.bottom.coerceIn(0, displayHeightPx),
        )
        val content = when {
            appBounds != null && appBounds.isValid &&
                appBounds.width >= GameMapperConstants.MIN_GAME_BOUNDS_PX &&
                appBounds.height >= GameMapperConstants.MIN_GAME_BOUNDS_PX -> {
                PixelRect(
                    left = appBounds.left.coerceIn(clippedWindow.left, clippedWindow.right),
                    top = appBounds.top.coerceIn(clippedWindow.top, clippedWindow.bottom),
                    right = appBounds.right.coerceIn(clippedWindow.left, clippedWindow.right),
                    bottom = appBounds.bottom.coerceIn(clippedWindow.top, clippedWindow.bottom),
                )
            }
            isFreeform -> {
                // Account for Samsung DeX freeform window caption/title bar (~34 dp) and clip to taskbar workArea.
                val captionPx = ((34f * dpi.coerceIn(120, 640)) / 160f).roundToInt()
                val topWithCaption = (clippedWindow.top + captionPx).coerceAtMost(clippedWindow.bottom)
                PixelRect(
                    left = maxOf(clippedWindow.left, safeWork.left),
                    top = maxOf(topWithCaption, safeWork.top),
                    right = minOf(clippedWindow.right, safeWork.right),
                    bottom = minOf(clippedWindow.bottom, safeWork.bottom),
                )
            }
            else -> {
                // Fullscreen / immersive window: keep exact window bounds clipped to display.
                clippedWindow
            }
        }
        return GameBounds(
            displayId = displayId,
            displayWidthPx = displayWidthPx,
            displayHeightPx = displayHeightPx,
            windowBounds = clippedWindow,
            contentBounds = content,
            focused = focused,
            source = source,
        )
    }
}
