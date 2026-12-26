package com.dexadvanced.cursorfx

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * Generates original built-in cursor Bitmaps and renders customized imported PNG/WebP/CUR/ANI
 * frames with size, aspect ratio, tint/fill color, opacity, border, shadow, rotation, and exact
 * scaled/rotated hotspot coordinates.
 */
object CursorBitmapFactory {
    const val CURSOR_SIZE_PX = 64
    const val HOTSPOT_X = 6f
    const val HOTSPOT_Y = 6f

    const val NEON_GREEN_ARGB: Int = 0xFF39FF14.toInt()
    const val BORDER_WHITE_ARGB: Int = 0xFFFFFFFF.toInt()
    const val BORDER_STROKE_WIDTH_PX: Float = 7f

    data class RenderedCursor(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
    )

    /**
     * Normalized 64x64 cursor arrow polygon vertices starting at the exact tip (HOTSPOT_X, HOTSPOT_Y).
     */
    fun arrowVertices(): List<Pair<Float, Float>> = listOf(
        HOTSPOT_X to HOTSPOT_Y,
        6f to 48f,
        18f to 37f,
        26f to 55f,
        34f to 51f,
        26f to 34f,
        42f to 34f,
    )

    /** Legacy DEV.1 default neon arrow helper (preserved for compatibility). */
    fun createNeonArrowBitmap(): Bitmap = renderCursor(CursorAppearanceConfig(), null).bitmap

    /**
     * Renders either a built-in original vector cursor or an imported bitmap with all user
     * customizations applied, returning both the final ARGB_8888 Bitmap and exact hotspot.
     */
    fun renderCursor(
        config: CursorAppearanceConfig,
        importedSource: Bitmap?,
    ): RenderedCursor {
        val c = config.clamped()
        val srcW = if (c.sourceKind != CursorSourceKind.BUILTIN && importedSource != null) {
            importedSource.width.coerceAtLeast(1)
        } else {
            CURSOR_SIZE_PX
        }
        val srcH = if (c.sourceKind != CursorSourceKind.BUILTIN && importedSource != null) {
            importedSource.height.coerceAtLeast(1)
        } else {
            CURSOR_SIZE_PX
        }

        val metrics = CursorGeometryMath.computeMetrics(srcW, srcH, c)
        val out = Bitmap.createBitmap(metrics.widthPx, metrics.heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val alphaInt = (c.opacity * 255f).roundToInt().coerceIn(1, 255)
        canvas.save()
        if (c.rotationDegrees != 0f) {
            canvas.rotate(c.rotationDegrees, (metrics.widthPx - 1) / 2f, (metrics.heightPx - 1) / 2f)
        }

        if (c.sourceKind != CursorSourceKind.BUILTIN && importedSource != null && !importedSource.isRecycled) {
            drawImportedBitmap(canvas, importedSource, metrics.widthPx, metrics.heightPx, c, alphaInt)
        } else {
            drawBuiltInStyle(canvas, c, metrics.widthPx, metrics.heightPx, alphaInt)
        }
        canvas.restore()

        return RenderedCursor(out, metrics.hotspotX, metrics.hotspotY)
    }

    private fun drawImportedBitmap(
        canvas: Canvas,
        source: Bitmap,
        targetW: Int,
        targetH: Int,
        c: CursorAppearanceConfig,
        alphaInt: Int,
    ) {
        val pad = if (c.shadowEnabled) (c.shadowRadiusPx * 0.5f).coerceAtMost(targetW * 0.12f) else 0f
        val dst = RectF(pad, pad, targetW - pad, targetH - pad)

        // Optional drop shadow rendered from source alpha silhouette.
        if (c.shadowEnabled && c.shadowRadiusPx > 0.5f) {
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(c.shadowColorArgb, PorterDuff.Mode.SRC_IN)
                alpha = ((Color.alpha(c.shadowColorArgb) / 255f) * alphaInt).roundToInt().coerceIn(0, 255)
                maskFilter = BlurMaskFilter(c.shadowRadiusPx.coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
            val shadowRect = RectF(dst).apply { offset(c.shadowRadiusPx * 0.35f, c.shadowRadiusPx * 0.45f) }
            canvas.drawBitmap(source, null, shadowRect, shadowPaint)
        }

        // Optional outer border around non-transparent pixels using 8-direction alpha outline.
        if (c.borderEnabled && c.borderWidthPx > 0.5f) {
            val b = (c.borderWidthPx * 0.65f).coerceIn(1f, 5f)
            val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(c.borderColorArgb, PorterDuff.Mode.SRC_IN)
                alpha = alphaInt
            }
            val offsets = arrayOf(
                -b to 0f, b to 0f, 0f to -b, 0f to b,
                -b * 0.7f to -b * 0.7f, b * 0.7f to -b * 0.7f,
                -b * 0.7f to b * 0.7f, b * 0.7f to b * 0.7f,
            )
            for ((ox, oy) in offsets) {
                val r = RectF(dst).apply { offset(ox, oy) }
                canvas.drawBitmap(source, null, r, outlinePaint)
            }
        }

        val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            alpha = alphaInt
            if (c.tintImported) {
                colorFilter = PorterDuffColorFilter(c.fillColorArgb, PorterDuff.Mode.SRC_ATOP)
            }
        }
        canvas.drawBitmap(source, null, dst, mainPaint)
    }

    private fun drawBuiltInStyle(
        canvas: Canvas,
        c: CursorAppearanceConfig,
        targetW: Int,
        targetH: Int,
        alphaInt: Int,
    ) {
        val sx = targetW / 64f
        val sy = targetH / 64f
        val scaleAvg = (sx + sy) * 0.5f

        val path = buildBuiltInPath(c.builtInStyle, sx, sy)
        val strokeW = (c.borderWidthPx * 2f * scaleAvg).coerceAtLeast(0f)

        if (c.shadowEnabled && c.shadowRadiusPx > 0.5f) {
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL_AND_STROKE
                strokeWidth = if (c.borderEnabled) strokeW * 0.8f else 0f
                color = c.shadowColorArgb
                alpha = ((Color.alpha(c.shadowColorArgb) / 255f) * alphaInt).roundToInt().coerceIn(0, 255)
                maskFilter = BlurMaskFilter((c.shadowRadiusPx * scaleAvg).coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
            canvas.save()
            canvas.translate(2f * scaleAvg, 2.5f * scaleAvg)
            canvas.drawPath(path, shadowPaint)
            canvas.restore()
        }

        when (c.builtInStyle) {
            BuiltInCursorStyle.CROSSHAIR_TARGET -> {
                drawCrosshair(canvas, c, sx, sy, scaleAvg, alphaInt)
                return
            }
            BuiltInCursorStyle.RING_DOT -> {
                drawRingDot(canvas, c, sx, sy, scaleAvg, alphaInt)
                return
            }
            else -> Unit
        }

        if (c.borderEnabled && strokeW > 0.2f) {
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = c.borderColorArgb
                alpha = alphaInt
                strokeWidth = strokeW
                strokeJoin = if (c.builtInStyle == BuiltInCursorStyle.PIXEL_RETRO) Paint.Join.MITER else Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
            }
            canvas.drawPath(path, borderPaint)
        }

        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = c.fillColorArgb
            alpha = alphaInt
        }
        canvas.drawPath(path, fillPaint)
    }

    private fun drawCrosshair(
        canvas: Canvas,
        c: CursorAppearanceConfig,
        sx: Float,
        sy: Float,
        scale: Float,
        alphaInt: Int,
    ) {
        val cx = 32f * sx
        val cy = 32f * sy
        val outer = 24f * scale
        val gap = 7f * scale

        fun drawLines(paint: Paint) {
            canvas.drawLine(cx - outer, cy, cx - gap, cy, paint)
            canvas.drawLine(cx + gap, cy, cx + outer, cy, paint)
            canvas.drawLine(cx, cy - outer, cx, cy - gap, paint)
            canvas.drawLine(cx, cy + gap, cx, cy + outer, paint)
            canvas.drawCircle(cx, cy, 13f * scale, paint)
        }

        if (c.borderEnabled && c.borderWidthPx > 0.2f) {
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = c.borderColorArgb
                alpha = alphaInt
                strokeWidth = (4.5f + c.borderWidthPx) * scale
                strokeCap = Paint.Cap.ROUND
            }
            drawLines(borderPaint)
        }

        val mainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = c.fillColorArgb
            alpha = alphaInt
            strokeWidth = 3.2f * scale
            strokeCap = Paint.Cap.ROUND
        }
        drawLines(mainPaint)

        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = c.fillColorArgb
            alpha = alphaInt
        }
        canvas.drawCircle(cx, cy, 2.8f * scale, dotPaint)
    }

    private fun drawRingDot(
        canvas: Canvas,
        c: CursorAppearanceConfig,
        sx: Float,
        sy: Float,
        scale: Float,
        alphaInt: Int,
    ) {
        val cx = 32f * sx
        val cy = 32f * sy
        val radius = 19f * scale

        if (c.borderEnabled && c.borderWidthPx > 0.2f) {
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = c.borderColorArgb
                alpha = alphaInt
                strokeWidth = (5f + c.borderWidthPx) * scale
            }
            canvas.drawCircle(cx, cy, radius, borderPaint)
        }

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = c.fillColorArgb
            alpha = alphaInt
            strokeWidth = 4f * scale
        }
        canvas.drawCircle(cx, cy, radius, ringPaint)

        val centerBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = c.borderColorArgb
            alpha = alphaInt
        }
        val centerDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = c.fillColorArgb
            alpha = alphaInt
        }
        if (c.borderEnabled) {
            canvas.drawCircle(cx, cy, 5.2f * scale, centerBorder)
        }
        canvas.drawCircle(cx, cy, 3.4f * scale, centerDot)
    }

    private fun buildBuiltInPath(style: BuiltInCursorStyle, sx: Float, sy: Float): Path {
        val pts: List<Pair<Float, Float>> = when (style) {
            BuiltInCursorStyle.NEON_ARROW -> arrowVertices()
            BuiltInCursorStyle.CYBER_ARROW -> listOf(
                7f to 6f,
                16f to 52f,
                25f to 36f,
                39f to 55f,
                45f to 49f,
                32f to 31f,
                50f to 26f,
            )
            BuiltInCursorStyle.MINIMAL_TRIANGLE -> listOf(
                8f to 7f,
                14f to 51f,
                27f to 34f,
                48f to 29f,
            )
            BuiltInCursorStyle.PIXEL_RETRO -> listOf(
                8f to 6f,
                8f to 48f,
                16f to 48f,
                16f to 40f,
                24f to 40f,
                24f to 54f,
                34f to 54f,
                34f to 38f,
                44f to 38f,
                44f to 30f,
                36f to 30f,
                36f to 22f,
                28f to 22f,
                28f to 14f,
                18f to 14f,
                18f to 6f,
            )
            BuiltInCursorStyle.CROSSHAIR_TARGET,
            BuiltInCursorStyle.RING_DOT -> arrowVertices()
        }
        return Path().apply {
            val first = pts.first()
            moveTo(first.first * sx, first.second * sy)
            for (i in 1 until pts.size) {
                lineTo(pts[i].first * sx, pts[i].second * sy)
            }
            close()
        }
    }

    fun encodePng(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream(4096)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    fun decodeArgb8888(pngBytes: ByteArray): Bitmap? {
        if (pngBytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts) ?: return null
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
        decoded.recycle()
        return copy
    }

    /** Safely decodes an image byte array while rejecting oversized images to prevent OOM. */
    fun decodeSafeImage(bytes: ByteArray, maxEdgePx: Int = 512): Bitmap? {
        if (bytes.isEmpty() || bytes.size > 8 * 1024 * 1024) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > 4096 || bounds.outHeight > 4096) return null

        var sample = 1
        while (bounds.outWidth / sample > maxEdgePx * 2 || bounds.outHeight / sample > maxEdgePx * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val argb = if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            val copy = raw.copy(Bitmap.Config.ARGB_8888, false)
            raw.recycle()
            copy
        }
        if (argb.width <= maxEdgePx && argb.height <= maxEdgePx) return argb
        val scale = maxEdgePx.toFloat() / maxOf(argb.width, argb.height).toFloat()
        val m = Matrix().apply { postScale(scale, scale) }
        val scaled = Bitmap.createBitmap(argb, 0, 0, argb.width, argb.height, m, true)
        if (scaled !== argb) argb.recycle()
        return scaled
    }
}
