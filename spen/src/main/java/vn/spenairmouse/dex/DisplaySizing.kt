package vn.spenairmouse.dex

import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import kotlin.math.abs
import kotlin.math.hypot

@Suppress("DEPRECATION") // The display-wide physical DPI must not be taken from an Activity window.
internal fun Display.estimatedDiagonalInches(): Float? {
    val metrics = DisplayMetrics()
    getRealMetrics(metrics)
    val rotated = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270
    val mode = mode
    val width = if (rotated) mode.physicalHeight else mode.physicalWidth
    val height = if (rotated) mode.physicalWidth else mode.physicalHeight
    return physicalDiagonalInches(width, height, metrics.xdpi, metrics.ydpi,
        metrics.densityDpi, displayId != Display.DEFAULT_DISPLAY)
}

internal fun physicalDiagonalInches(
    width: Int, height: Int, xDpi: Float, yDpi: Float, logicalDpi: Int, external: Boolean
): Float? {
    if (width <= 0 || height <= 0 || xDpi !in 20f..1000f || yDpi !in 20f..1000f) return null
    if (external && abs(xDpi - yDpi) < 0.5f &&
        (abs(xDpi - logicalDpi) < 0.5f || xDpi in FALLBACK_DPIS)) return null
    val diagonal = hypot(width / xDpi, height / yDpi)
    return diagonal.takeIf { it in (if (external) 8f..120f else 4f..12f) }
}

internal fun desktopPointerScale(
    phoneShortSide: Int, desktopWidth: Int, phoneInches: Float? = null, desktopInches: Float? = null
): Float {
    if (desktopInches != null) {
        return (desktopInches / (phoneInches ?: 6.8f)).coerceIn(1f, 5f)
    }
    if (phoneShortSide <= 0 || desktopWidth <= 0) return 1f
    return (desktopWidth.toFloat() / phoneShortSide).coerceIn(1f, 3f)
}

private val FALLBACK_DPIS = setOf(72f, 96f, 160f, 213f, 240f, 320f)
