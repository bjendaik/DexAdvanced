package com.dexadvanced.camera

import android.graphics.Matrix
import android.view.Surface
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class CameraScaleMode {
    FIT,
    FILL,
    STRETCH;

    fun next(): CameraScaleMode = when (this) {
        FIT -> FILL
        FILL -> STRETCH
        STRETCH -> FIT
    }

    companion object {
        fun parse(raw: String?): CameraScaleMode = when (raw?.uppercase()) {
            "FILL" -> FILL
            "STRETCH" -> STRETCH
            else -> FIT
        }
    }
}

enum class ResizeEdge {
    LEFT,
    TOP,
    RIGHT,
    BOTTOM,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
}

data class OverlayWindowBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

data class CameraResolution(val width: Int, val height: Int) {
    val pixelCount: Long get() = width.toLong() * height.toLong()
    val longEdge: Int get() = max(width, height)
    val shortEdge: Int get() = min(width, height)
    fun label(): String = "$width × $height"
}

data class CameraViewportSize(val width: Int, val height: Int)

data class CameraTransformSpec(
    val undoScaleX: Float,
    val undoScaleY: Float,
    val rotationDegrees: Float,
    val finalScaleX: Float,
    val finalScaleY: Float,
    val centerX: Float,
    val centerY: Float,
)

/** Pure geometry and transform calculations for Camera2 preview and free-resize floating overlay. */
object CameraGeometry {
    const val DEFAULT_MAX_LONG_EDGE = 1920
    const val DEFAULT_OVERLAY_WIDTH_DP = 360
    const val DEFAULT_OVERLAY_HEIGHT_DP = 270
    const val MIN_OVERLAY_WIDTH_DP = 220
    const val MIN_OVERLAY_HEIGHT_DP = 150

    fun normalizeRotation(degrees: Int): Int {
        val mod = ((degrees % 360) + 360) % 360
        return ((mod + 45) / 90 * 90) % 360
    }

    fun nextRotation(degrees: Int): Int = (normalizeRotation(degrees) + 90) % 360

    fun displayRotationDegrees(surfaceRotation: Int): Int = when (surfaceRotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    fun baseSensorRotation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        onPhoneDisplay: Boolean,
    ): Int {
        val sensor = normalizeRotation(sensorOrientation)
        return if (onPhoneDisplay) {
            normalizeRotation(sensor - normalizeRotation(displayRotationDegrees))
        } else {
            sensor
        }
    }

    fun totalRotation(
        sensorOrientation: Int,
        displayRotationDegrees: Int,
        onPhoneDisplay: Boolean,
        userRotationDegrees: Int,
    ): Int = normalizeRotation(
        baseSensorRotation(sensorOrientation, displayRotationDegrees, onPhoneDisplay) +
            normalizeRotation(userRotationDegrees),
    )

    fun orientedSize(streamWidth: Int, streamHeight: Int, totalRotationDegrees: Int): CameraViewportSize {
        if (streamWidth <= 0 || streamHeight <= 0) return CameraViewportSize(1280, 720)
        val rot = normalizeRotation(totalRotationDegrees)
        return if (rot == 90 || rot == 270) {
            CameraViewportSize(streamHeight, streamWidth)
        } else {
            CameraViewportSize(streamWidth, streamHeight)
        }
    }

    fun computeTextureTransform(
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        totalRotationDegrees: Int,
        flipHorizontal: Boolean,
        flipVertical: Boolean,
        scaleMode: CameraScaleMode = CameraScaleMode.FIT,
    ): CameraTransformSpec? {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return null
        val rot = normalizeRotation(totalRotationDegrees)
        val oriented = orientedSize(bufferWidth, bufferHeight, rot)
        val ratioX = viewWidth.toFloat() / oriented.width.toFloat()
        val ratioY = viewHeight.toFloat() / oriented.height.toFloat()
        val (baseScaleX, baseScaleY) = when (scaleMode) {
            CameraScaleMode.FIT -> {
                val fit = min(ratioX, ratioY)
                fit to fit
            }
            CameraScaleMode.FILL -> {
                val fill = max(ratioX, ratioY)
                fill to fill
            }
            CameraScaleMode.STRETCH -> ratioX to ratioY
        }
        return CameraTransformSpec(
            undoScaleX = bufferWidth.toFloat() / viewWidth.toFloat(),
            undoScaleY = bufferHeight.toFloat() / viewHeight.toFloat(),
            rotationDegrees = rot.toFloat(),
            finalScaleX = baseScaleX * if (flipHorizontal) -1f else 1f,
            finalScaleY = baseScaleY * if (flipVertical) -1f else 1f,
            centerX = viewWidth / 2f,
            centerY = viewHeight / 2f,
        )
    }

    fun applyTextureTransform(
        matrix: Matrix,
        viewWidth: Int,
        viewHeight: Int,
        bufferWidth: Int,
        bufferHeight: Int,
        totalRotationDegrees: Int,
        flipHorizontal: Boolean,
        flipVertical: Boolean,
        scaleMode: CameraScaleMode = CameraScaleMode.FIT,
    ): Boolean {
        val spec = computeTextureTransform(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            totalRotationDegrees = totalRotationDegrees,
            flipHorizontal = flipHorizontal,
            flipVertical = flipVertical,
            scaleMode = scaleMode,
        ) ?: return false
        matrix.reset()
        matrix.postTranslate(-spec.centerX, -spec.centerY)
        matrix.postScale(spec.undoScaleX, spec.undoScaleY)
        matrix.postRotate(spec.rotationDegrees)
        matrix.postScale(spec.finalScaleX, spec.finalScaleY)
        matrix.postTranslate(spec.centerX, spec.centerY)
        return true
    }

    fun sortResolutionsDescending(sizes: Iterable<CameraResolution>): List<CameraResolution> =
        sizes.asSequence()
            .filter { it.width > 0 && it.height > 0 }
            .distinct()
            .sortedWith(compareByDescending<CameraResolution> { it.pixelCount }
                .thenByDescending { it.width }
                .thenByDescending { it.height })
            .toList()

    fun selectDefaultResolution(
        supported: List<CameraResolution>,
        maxLongEdge: Int = DEFAULT_MAX_LONG_EDGE,
    ): CameraResolution? {
        val sorted = sortResolutionsDescending(supported)
        if (sorted.isEmpty()) return null
        val withinCap = sorted.filter { it.longEdge <= maxLongEdge }
        if (withinCap.isNotEmpty()) {
            return withinCap.firstOrNull { it.width * 9 == it.height * 16 } ?: withinCap.first()
        }
        return sorted.last()
    }

    fun sizeFromLegacyLongEdge(
        contentWidth: Int,
        contentHeight: Int,
        longEdgePx: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        displayWidthPx: Int,
        displayHeightPx: Int,
    ): CameraViewportSize {
        val safeW = contentWidth.coerceAtLeast(1)
        val safeH = contentHeight.coerceAtLeast(1)
        val ratio = (safeW.toDouble() / safeH.toDouble()).coerceIn(0.25, 4.0)
        val w: Int
        val h: Int
        if (safeW >= safeH) {
            w = longEdgePx
            h = (w / ratio).roundToInt()
        } else {
            h = longEdgePx
            w = (h * ratio).roundToInt()
        }
        val clampedW = w.coerceIn(min(minWidthPx, displayWidthPx), max(1, displayWidthPx))
        val clampedH = h.coerceIn(min(minHeightPx, displayHeightPx), max(1, displayHeightPx))
        return CameraViewportSize(clampedW, clampedH)
    }

    fun clampWindowBounds(
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        displayWidthPx: Int,
        displayHeightPx: Int,
    ): OverlayWindowBounds {
        val safeDisplayW = max(1, displayWidthPx)
        val safeDisplayH = max(1, displayHeightPx)
        val effectiveMinW = min(max(1, minWidthPx), safeDisplayW)
        val effectiveMinH = min(max(1, minHeightPx), safeDisplayH)
        val clampedW = width.coerceIn(effectiveMinW, safeDisplayW)
        val clampedH = height.coerceIn(effectiveMinH, safeDisplayH)
        val clampedX = x.coerceIn(0, max(0, safeDisplayW - clampedW))
        val clampedY = y.coerceIn(0, max(0, safeDisplayH - clampedH))
        return OverlayWindowBounds(clampedX, clampedY, clampedW, clampedH)
    }

    fun resizeBounds(
        start: OverlayWindowBounds,
        edge: ResizeEdge,
        dragDeltaX: Int,
        dragDeltaY: Int,
        minWidthPx: Int,
        minHeightPx: Int,
        displayWidthPx: Int,
        displayHeightPx: Int,
    ): OverlayWindowBounds {
        val safeDisplayW = max(1, displayWidthPx)
        val safeDisplayH = max(1, displayHeightPx)
        val effectiveMinW = min(max(1, minWidthPx), safeDisplayW)
        val effectiveMinH = min(max(1, minHeightPx), safeDisplayH)

        var left = start.x.coerceIn(0, max(0, safeDisplayW - effectiveMinW))
        var top = start.y.coerceIn(0, max(0, safeDisplayH - effectiveMinH))
        var right = (start.x + start.width).coerceIn(left + effectiveMinW, safeDisplayW)
        var bottom = (start.y + start.height).coerceIn(top + effectiveMinH, safeDisplayH)

        when (edge) {
            ResizeEdge.LEFT, ResizeEdge.TOP_LEFT, ResizeEdge.BOTTOM_LEFT -> {
                left = (left + dragDeltaX).coerceIn(0, right - effectiveMinW)
            }
            ResizeEdge.RIGHT, ResizeEdge.TOP_RIGHT, ResizeEdge.BOTTOM_RIGHT -> {
                right = (right + dragDeltaX).coerceIn(left + effectiveMinW, safeDisplayW)
            }
            ResizeEdge.TOP, ResizeEdge.BOTTOM -> Unit
        }

        when (edge) {
            ResizeEdge.TOP, ResizeEdge.TOP_LEFT, ResizeEdge.TOP_RIGHT -> {
                top = (top + dragDeltaY).coerceIn(0, bottom - effectiveMinH)
            }
            ResizeEdge.BOTTOM, ResizeEdge.BOTTOM_LEFT, ResizeEdge.BOTTOM_RIGHT -> {
                bottom = (bottom + dragDeltaY).coerceIn(top + effectiveMinH, safeDisplayH)
            }
            ResizeEdge.LEFT, ResizeEdge.RIGHT -> Unit
        }

        return OverlayWindowBounds(
            x = left,
            y = top,
            width = right - left,
            height = bottom - top,
        )
    }

    fun moveBounds(
        start: OverlayWindowBounds,
        dragDeltaX: Int,
        dragDeltaY: Int,
        displayWidthPx: Int,
        displayHeightPx: Int,
    ): OverlayWindowBounds {
        val maxX = max(0, displayWidthPx - start.width)
        val maxY = max(0, displayHeightPx - start.height)
        return start.copy(
            x = (start.x + dragDeltaX).coerceIn(0, maxX),
            y = (start.y + dragDeltaY).coerceIn(0, maxY),
        )
    }
}
