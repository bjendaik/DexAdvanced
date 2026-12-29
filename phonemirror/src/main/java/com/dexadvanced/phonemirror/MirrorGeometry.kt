package com.dexadvanced.phonemirror

import android.view.KeyEvent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class MirrorResolution(val width: Int, val height: Int)

data class PhonePoint(val x: Float, val y: Float)

data class PipWindowFrame(
    val windowWidth: Int,
    val windowHeight: Int,
    val x: Int,
    val y: Int,
    val frameRightOffset: Int,
    val frameBottomOffset: Int,
)

data class PipResizeResult(
    val viewportWidth: Int,
    val viewportHeight: Int,
    val desiredLongEdgePx: Int,
    val frame: PipWindowFrame,
)

object MirrorGeometry {
    const val VIRTUAL_MAX_LONG_EDGE = 1920
    const val CAPTURE_MAX_LONG_EDGE = 1440

    const val RESIZE_EDGE_NONE = 0
    const val RESIZE_EDGE_LEFT = 1 shl 0
    const val RESIZE_EDGE_TOP = 1 shl 1
    const val RESIZE_EDGE_RIGHT = 1 shl 2
    const val RESIZE_EDGE_BOTTOM = 1 shl 3

    fun computeMirrorSize(phoneWidth: Int, phoneHeight: Int, maxLongEdge: Int): MirrorResolution {
        if (phoneWidth <= 0 || phoneHeight <= 0 || maxLongEdge <= 0) {
            return MirrorResolution(1080, 1920)
        }
        val longEdge = max(phoneWidth, phoneHeight)
        if (longEdge <= maxLongEdge) {
            return MirrorResolution(roundEven(phoneWidth), roundEven(phoneHeight))
        }
        val scale = maxLongEdge.toDouble() / longEdge.toDouble()
        val w = roundEven((phoneWidth * scale).roundToInt())
        val h = roundEven((phoneHeight * scale).roundToInt())
        return MirrorResolution(w, h)
    }

    fun mapPointer(
        viewX: Float,
        viewY: Float,
        viewWidth: Int,
        viewHeight: Int,
        phoneWidth: Int,
        phoneHeight: Int,
    ): PhonePoint? {
        if (viewWidth <= 0 || viewHeight <= 0 || phoneWidth <= 0 || phoneHeight <= 0) return null
        if (!viewX.isFinite() || !viewY.isFinite()) return null
        val normX = (viewX / viewWidth.toFloat()).coerceIn(0f, 1f)
        val normY = (viewY / viewHeight.toFloat()).coerceIn(0f, 1f)
        val maxX = max(0f, (phoneWidth - 1).toFloat())
        val maxY = max(0f, (phoneHeight - 1).toFloat())
        return PhonePoint(
            x = min(maxX, normX * phoneWidth.toFloat()),
            y = min(maxY, normY * phoneHeight.toFloat()),
        )
    }

    /**
     * Converts Compose PointerInputChange.scrollDelta (x: right+, y: down+) back into
     * Android MotionEvent scroll axes (AXIS_HSCROLL: right+, AXIS_VSCROLL: up+).
     */
    fun mapComposeScrollDelta(scrollDeltaX: Float, scrollDeltaY: Float): PhonePoint {
        val h = if (scrollDeltaX.isFinite()) scrollDeltaX else 0f
        val v = if (scrollDeltaY.isFinite()) -scrollDeltaY else 0f
        return PhonePoint(h, v)
    }

    fun shouldForwardKeyCode(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_UNKNOWN,
        KeyEvent.KEYCODE_VOLUME_UP,
        KeyEvent.KEYCODE_VOLUME_DOWN,
        KeyEvent.KEYCODE_VOLUME_MUTE -> false
        else -> true
    }

    fun computePipViewportSize(
        phoneWidth: Int,
        phoneHeight: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): MirrorResolution {
        if (phoneWidth <= 0 || phoneHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return MirrorResolution(max(2, maxWidthPx), max(2, maxHeightPx))
        }
        val ratio = (phoneWidth.toDouble() / phoneHeight.toDouble()).coerceIn(0.25, 4.0)
        val w: Int
        val h: Int
        if (maxWidthPx.toDouble() / maxHeightPx.toDouble() > ratio) {
            h = maxHeightPx
            w = (h * ratio).roundToInt()
        } else {
            w = maxWidthPx
            h = (w / ratio).roundToInt()
        }
        return MirrorResolution(max(2, w), max(2, h))
    }

    fun computePipViewportByLongEdge(
        phoneWidth: Int,
        phoneHeight: Int,
        desiredLongEdgePx: Int,
        minShortEdgePx: Int,
        maxWidthPx: Int,
        maxHeightPx: Int,
    ): MirrorResolution {
        if (phoneWidth <= 0 || phoneHeight <= 0 || maxWidthPx <= 0 || maxHeightPx <= 0) {
            return MirrorResolution(max(2, maxWidthPx), max(2, maxHeightPx))
        }
        val ratio = (phoneWidth.toDouble() / phoneHeight.toDouble()).coerceIn(0.25, 4.0)
        // Determine the largest valid viewport inside display bounds, and minimum readable viewport.
        val maxFit = computePipViewportSize(phoneWidth, phoneHeight, maxWidthPx, maxHeightPx)
        val maxLong = max(maxFit.width, maxFit.height)
        val minShort = max(2, minShortEdgePx)
        val minLong = if (ratio >= 1.0) (minShort * ratio).roundToInt() else (minShort / ratio).roundToInt()
        val clampedLong = desiredLongEdgePx.coerceIn(min(minLong, maxLong), maxLong)
        val w: Int
        val h: Int
        if (phoneWidth >= phoneHeight) {
            w = clampedLong
            h = max(2, (w / ratio).roundToInt())
        } else {
            h = clampedLong
            w = max(2, (h * ratio).roundToInt())
        }
        return MirrorResolution(min(w, maxFit.width), min(h, maxFit.height))
    }

    fun computePipLongEdgeFromDrag(
        phoneWidth: Int,
        phoneHeight: Int,
        startWidthPx: Int,
        startHeightPx: Int,
        dragDeltaX: Int,
        dragDeltaY: Int,
    ): Int {
        val ratio = if (phoneWidth > 0 && phoneHeight > 0) {
            (phoneWidth.toDouble() / phoneHeight.toDouble()).coerceIn(0.25, 4.0)
        } else {
            1.0
        }
        // Top-left resize handle anchored at bottom-right: moving left/up (negative delta) grows size.
        val candidateW = max(2, startWidthPx - dragDeltaX)
        val candidateH = max(2, startHeightPx - dragDeltaY)
        val longFromW = if (phoneWidth >= phoneHeight) candidateW else (candidateW / ratio).roundToInt()
        val longFromH = if (phoneHeight > phoneWidth) candidateH else (candidateH * ratio).roundToInt()
        return if (kotlin.math.abs(dragDeltaX) >= kotlin.math.abs(dragDeltaY)) longFromW else longFromH
    }

    /**
     * Detects which window edge or corner (bitmask of RESIZE_EDGE_*) a pointer inside
     * [0..windowWidth, 0..windowHeight] is hovering or pressing.
     * Uses tighter vertical rim when toolbars are visible so toolbar icons stay easy to click.
     */
    fun detectPipResizeEdge(
        x: Float,
        y: Float,
        windowWidth: Int,
        windowHeight: Int,
        horizontalEdgePx: Int,
        verticalEdgePx: Int,
        cornerEdgePx: Int,
    ): Int {
        if (windowWidth <= 0 || windowHeight <= 0 || !x.isFinite() || !y.isFinite()) {
            return RESIZE_EDGE_NONE
        }
        if (x < 0f || y < 0f || x > windowWidth.toFloat() || y > windowHeight.toFloat()) {
            return RESIZE_EDGE_NONE
        }
        val hSlop = min(horizontalEdgePx.coerceAtLeast(1), windowWidth / 4).toFloat()
        val vSlop = min(verticalEdgePx.coerceAtLeast(1), windowHeight / 4).toFloat()
        val cSlop = min(cornerEdgePx.coerceAtLeast(1), min(windowWidth, windowHeight) / 4).toFloat()

        val nearLeftCorner = x <= cSlop
        val nearRightCorner = x >= windowWidth - cSlop
        val nearTopCorner = y <= cSlop
        val nearBottomCorner = y >= windowHeight - cSlop

        var edge = RESIZE_EDGE_NONE
        if (nearLeftCorner && nearTopCorner) {
            edge = RESIZE_EDGE_LEFT or RESIZE_EDGE_TOP
        } else if (nearRightCorner && nearTopCorner) {
            edge = RESIZE_EDGE_RIGHT or RESIZE_EDGE_TOP
        } else if (nearLeftCorner && nearBottomCorner) {
            edge = RESIZE_EDGE_LEFT or RESIZE_EDGE_BOTTOM
        } else if (nearRightCorner && nearBottomCorner) {
            edge = RESIZE_EDGE_RIGHT or RESIZE_EDGE_BOTTOM
        } else {
            if (x <= hSlop) edge = edge or RESIZE_EDGE_LEFT
            else if (x >= windowWidth - hSlop) edge = edge or RESIZE_EDGE_RIGHT
            if (y <= vSlop) edge = edge or RESIZE_EDGE_TOP
            else if (y >= windowHeight - vSlop) edge = edge or RESIZE_EDGE_BOTTOM
        }
        return edge
    }

    /**
     * Computes aspect-ratio-preserving PiP viewport dimensions and anchored WindowManager frame
     * for any of the 8 edge/corner resize handles while keeping the opposite edge fixed.
     */
    fun computePipResizeResult(
        edgeMask: Int,
        phoneWidth: Int,
        phoneHeight: Int,
        startViewportWidth: Int,
        startViewportHeight: Int,
        startFrameRightOffset: Int,
        startFrameBottomOffset: Int,
        dragDeltaX: Int,
        dragDeltaY: Int,
        borderPx: Int,
        topChromePx: Int,
        bottomChromePx: Int,
        minShortEdgePx: Int,
        maxViewportWidthPx: Int,
        maxViewportHeightPx: Int,
        displayWidth: Int,
        displayHeight: Int,
        chromeVisible: Boolean,
    ): PipResizeResult {
        val ratio = if (phoneWidth > 0 && phoneHeight > 0) {
            (phoneWidth.toDouble() / phoneHeight.toDouble()).coerceIn(0.25, 4.0)
        } else {
            1.0
        }
        val hasLeft = (edgeMask and RESIZE_EDGE_LEFT) != 0
        val hasRight = (edgeMask and RESIZE_EDGE_RIGHT) != 0
        val hasTop = (edgeMask and RESIZE_EDGE_TOP) != 0
        val hasBottom = (edgeMask and RESIZE_EDGE_BOTTOM) != 0

        val candidateW = when {
            hasLeft -> max(2, startViewportWidth - dragDeltaX)
            hasRight -> max(2, startViewportWidth + dragDeltaX)
            else -> startViewportWidth
        }
        val candidateH = when {
            hasTop -> max(2, startViewportHeight - dragDeltaY)
            hasBottom -> max(2, startViewportHeight + dragDeltaY)
            else -> startViewportHeight
        }

        val longFromW = if (phoneWidth >= phoneHeight) candidateW else (candidateW / ratio).roundToInt()
        val longFromH = if (phoneHeight > phoneWidth) candidateH else (candidateH * ratio).roundToInt()
        val desiredLong = when {
            (hasLeft || hasRight) && (hasTop || hasBottom) -> {
                if (kotlin.math.abs(dragDeltaX) >= kotlin.math.abs(dragDeltaY)) longFromW else longFromH
            }
            hasLeft || hasRight -> longFromW
            hasTop || hasBottom -> longFromH
            else -> max(startViewportWidth, startViewportHeight)
        }

        val viewport = computePipViewportByLongEdge(
            phoneWidth = phoneWidth,
            phoneHeight = phoneHeight,
            desiredLongEdgePx = desiredLong,
            minShortEdgePx = minShortEdgePx,
            maxWidthPx = maxViewportWidthPx,
            maxHeightPx = maxViewportHeightPx,
        )

        // Anchor the opposite edge so dragging any side/corner feels like a native desktop window.
        val desiredRight = when {
            hasLeft -> startFrameRightOffset
            hasRight -> startFrameRightOffset + (startViewportWidth - viewport.width)
            else -> startFrameRightOffset + (startViewportWidth - viewport.width) / 2
        }
        val desiredBottom = when {
            hasTop -> startFrameBottomOffset
            hasBottom -> startFrameBottomOffset + (startViewportHeight - viewport.height)
            else -> startFrameBottomOffset + (startViewportHeight - viewport.height) / 2
        }

        val frame = computePipWindowFrame(
            viewportWidth = viewport.width,
            viewportHeight = viewport.height,
            borderPx = borderPx,
            topChromePx = topChromePx,
            bottomChromePx = bottomChromePx,
            desiredFrameRightOffset = desiredRight,
            desiredFrameBottomOffset = desiredBottom,
            displayWidth = displayWidth,
            displayHeight = displayHeight,
            chromeVisible = chromeVisible,
        )
        return PipResizeResult(
            viewportWidth = viewport.width,
            viewportHeight = viewport.height,
            desiredLongEdgePx = max(viewport.width, viewport.height),
            frame = frame,
        )
    }

    fun clampBottomRightOffset(offset: Int, windowSpan: Int, displaySpan: Int): Int {
        val maxOffset = max(0, displaySpan - windowSpan)
        return offset.coerceIn(0, maxOffset)
    }

    /**
     * Computes exact bottom-right WindowManager geometry so toggling top/bottom PiP toolbars
     * expands/contracts strictly outside the mirrored viewport without moving or resizing it.
     * Reserves space near display edges for both toolbars so edge-docked PiP never jumps.
     */
    fun computePipWindowFrame(
        viewportWidth: Int,
        viewportHeight: Int,
        borderPx: Int,
        topChromePx: Int,
        bottomChromePx: Int,
        desiredFrameRightOffset: Int,
        desiredFrameBottomOffset: Int,
        displayWidth: Int,
        displayHeight: Int,
        chromeVisible: Boolean,
    ): PipWindowFrame {
        val safeBorder = max(0, borderPx)
        val safeTopChrome = max(0, topChromePx)
        val safeBottomChrome = max(0, bottomChromePx)
        val windowW = max(2, viewportWidth + safeBorder * 2)
        val visibleWindowH = max(2, viewportHeight + safeBorder * 2 + safeTopChrome + safeBottomChrome)
        val hiddenWindowH = max(2, viewportHeight + safeBorder * 2)

        val minFrameRight = safeBorder
        val maxFrameRight = max(minFrameRight, displayWidth - viewportWidth - safeBorder)
        val clampedFrameRight = desiredFrameRightOffset.coerceIn(minFrameRight, maxFrameRight)

        val minFrameBottom = safeBorder + safeBottomChrome
        val maxFrameBottom = max(minFrameBottom, displayHeight - viewportHeight - safeBorder - safeTopChrome)
        val clampedFrameBottom = desiredFrameBottomOffset.coerceIn(minFrameBottom, maxFrameBottom)

        val x = max(0, clampedFrameRight - safeBorder)
        val windowH = if (chromeVisible) visibleWindowH else hiddenWindowH
        val y = if (chromeVisible) {
            max(0, clampedFrameBottom - safeBorder - safeBottomChrome)
        } else {
            max(0, clampedFrameBottom - safeBorder)
        }
        return PipWindowFrame(
            windowWidth = windowW,
            windowHeight = windowH,
            x = x,
            y = y,
            frameRightOffset = clampedFrameRight,
            frameBottomOffset = clampedFrameBottom,
        )
    }

    private fun roundEven(value: Int): Int {
        val clamped = max(2, value)
        return if (clamped % 2 == 0) clamped else clamped - 1
    }
}
