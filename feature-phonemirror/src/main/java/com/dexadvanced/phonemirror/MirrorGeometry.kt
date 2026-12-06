package com.dexadvanced.phonemirror

import android.view.KeyEvent
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Navigation actions targeting the phone's default display. */
object PhoneNavAction {
    const val BACK = 0
    const val HOME = 1
    const val RECENTS = 2
    const val WAKE = 3
    const val POWER = 4

    fun keyCodeFor(action: Int): Int? = when (action) {
        BACK -> KeyEvent.KEYCODE_BACK
        HOME -> KeyEvent.KEYCODE_HOME
        RECENTS -> KeyEvent.KEYCODE_APP_SWITCH
        WAKE -> KeyEvent.KEYCODE_WAKEUP
        POWER -> KeyEvent.KEYCODE_POWER
        else -> null
    }
}

data class MirrorResolution(val width: Int, val height: Int)

data class PhonePoint(val x: Float, val y: Float)

object MirrorGeometry {
    const val VIRTUAL_MAX_LONG_EDGE = 1920
    const val CAPTURE_MAX_LONG_EDGE = 1440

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

    fun clampBottomRightOffset(offset: Int, windowSpan: Int, displaySpan: Int): Int {
        val maxOffset = max(0, displaySpan - windowSpan)
        return offset.coerceIn(0, maxOffset)
    }

    private fun roundEven(value: Int): Int {
        val clamped = max(2, value)
        return if (clamped % 2 == 0) clamped else clamped - 1
    }
}
