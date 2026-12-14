package com.dexadvanced.camera

import android.graphics.Matrix
import android.view.Surface
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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

/** Pure geometry and transform calculations for Camera2 preview and floating overlay layout. */
object CameraGeometry {
    const val DEFAULT_MAX_LONG_EDGE = 1920
    const val OVERLAY_COMPACT_DP = 400
    const val OVERLAY_LARGE_DP = 580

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
    ): CameraTransformSpec? {
        if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return null
        val rot = normalizeRotation(totalRotationDegrees)
        val oriented = orientedSize(bufferWidth, bufferHeight, rot)
        val fitScale = min(
            viewWidth.toFloat() / oriented.width.toFloat(),
            viewHeight.toFloat() / oriented.height.toFloat(),
        )
        return CameraTransformSpec(
            undoScaleX = bufferWidth.toFloat() / viewWidth.toFloat(),
            undoScaleY = bufferHeight.toFloat() / viewHeight.toFloat(),
            rotationDegrees = rot.toFloat(),
            finalScaleX = fitScale * if (flipHorizontal) -1f else 1f,
            finalScaleY = fitScale * if (flipVertical) -1f else 1f,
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
    ): Boolean {
        val spec = computeTextureTransform(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bufferWidth = bufferWidth,
            bufferHeight = bufferHeight,
            totalRotationDegrees = totalRotationDegrees,
            flipHorizontal = flipHorizontal,
            flipVertical = flipVertical,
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

    fun computeOverlayViewportSize(
        contentWidth: Int,
        contentHeight: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): CameraViewportSize {
        if (contentWidth <= 0 || contentHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return CameraViewportSize(max(2, maxWidthPx), max(2, maxHeightPx))
        }
        val ratio = (contentWidth.toDouble() / contentHeight.toDouble()).coerceIn(0.25, 4.0)
        val w: Int
        val h: Int
        if (maxWidthPx.toDouble() / maxHeightPx.toDouble() > ratio) {
            h = maxHeightPx
            w = (h * ratio).roundToInt()
        } else {
            w = maxWidthPx
            h = (w / ratio).roundToInt()
        }
        return CameraViewportSize(max(2, w), max(2, h))
    }

    fun computeOverlayViewportByLongEdge(
        contentWidth: Int,
        contentHeight: Int,
        desiredLongEdgePx: Int,
        minShortEdgePx: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): CameraViewportSize {
        if (contentWidth <= 0 || contentHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return CameraViewportSize(max(2, maxWidthPx), max(2, maxHeightPx))
        }
        val ratio = (contentWidth.toDouble() / contentHeight.toDouble()).coerceIn(0.25, 4.0)
        val maxFit = computeOverlayViewportSize(contentWidth, contentHeight, maxWidthPx, maxHeightPx)
        val maxLong = max(maxFit.width, maxFit.height)
        val minShort = max(2, minShortEdgePx)
        val minLong = if (ratio >= 1.0) (minShort * ratio).roundToInt() else (minShort / ratio).roundToInt()
        val clampedLong = desiredLongEdgePx.coerceIn(min(minLong, maxLong), maxLong)
        val w: Int
        val h: Int
        if (contentWidth >= contentHeight) {
            w = clampedLong
            h = max(2, (w / ratio).roundToInt())
        } else {
            h = clampedLong
            w = max(2, (h * ratio).roundToInt())
        }
        return CameraViewportSize(min(w, maxFit.width), min(h, maxFit.height))
    }

    fun computeOverlayLongEdgeFromDrag(
        contentWidth: Int,
        contentHeight: Int,
        startWidthPx: Int,
        startHeightPx: Int,
        dragDeltaX: Int,
        dragDeltaY: Int,
    ): Int {
        val ratio = if (contentWidth > 0 && contentHeight > 0) {
            (contentWidth.toDouble() / contentHeight.toDouble()).coerceIn(0.25, 4.0)
        } else {
            1.0
        }
        // Top-left resize handle anchored at bottom-right: moving left/up (negative delta) grows size.
        val candidateW = max(2, startWidthPx - dragDeltaX)
        val candidateH = max(2, startHeightPx - dragDeltaY)
        val longFromW = if (contentWidth >= contentHeight) candidateW else (candidateW / ratio).roundToInt()
        val longFromH = if (contentHeight > contentWidth) candidateH else (candidateH * ratio).roundToInt()
        return if (abs(dragDeltaX) >= abs(dragDeltaY)) longFromW else longFromH
    }

    fun clampBottomRightOffset(offset: Int, windowSpan: Int, displaySpan: Int): Int {
        val maxOffset = max(0, displaySpan - windowSpan)
        return offset.coerceIn(0, maxOffset)
    }
}
