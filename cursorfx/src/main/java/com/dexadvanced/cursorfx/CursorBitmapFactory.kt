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
 * Generates original built-in cursor Bitmaps for all cursor styles & contextual roles,
 * and renders customized imported PNG/WebP/CUR/ANI frames with size, aspect ratio,
 * color/tint, opacity, border, shadow, rotation, and exact scaled/rotated hotspots.
 */
object CursorBitmapFactory {
    const val CURSOR_SIZE_PX = 64
    const val HOTSPOT_X = 6f
    const val HOTSPOT_Y = 6f

    const val NEON_GREEN_ARGB: Int = 0xFF39FF14.toInt()
    const val BORDER_WHITE_ARGB: Int = 0xFFFFFFFF.toInt()
    const val BORDER_STROKE_WIDTH_PX: Float = 7f

    const val DEFAULT_ALPHA_BOUNDS_THRESHOLD = 16

    data class AlphaBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
    ) {
        val width: Int get() = (right - left).coerceAtLeast(0)
        val height: Int get() = (bottom - top).coerceAtLeast(0)
        val isEmpty: Boolean get() = width <= 0 || height <= 0
    }

    data class PaddedNativeLayout(
        val canvasWidth: Int,
        val canvasHeight: Int,
        val drawLeft: Float,
        val drawTop: Float,
        val drawWidth: Float,
        val drawHeight: Float,
        val scale: Float,
        val hotspotX: Float,
        val hotspotY: Float,
        val appliedPadding: Boolean,
    )

    data class RenderedCursor(
        val bitmap: Bitmap,
        val hotspotX: Float,
        val hotspotY: Float,
        val sourceWidth: Int = bitmap.width,
        val sourceHeight: Int = bitmap.height,
        val sourceHotspotX: Float = hotspotX,
        val sourceHotspotY: Float = hotspotY,
    )

    /**
     * Pure JVM-testable Alpha Bounds scanner (called ONLY during cache build, never per frame).
     * Measures tight bounding box for pixels with `alpha >= alphaThreshold`; if all visible pixels
     * are fainter than the threshold, falls back to `alpha > 0` so faint cursors stay accurate.
     */
    fun computeAlphaBoundsFromPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        alphaThreshold: Int = DEFAULT_ALPHA_BOUNDS_THRESHOLD,
    ): AlphaBounds? {
        if (width <= 0 || height <= 0 || pixels.size < width * height) return null
        val thr = alphaThreshold.coerceIn(1, 255)
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        var anyMinX = width
        var anyMinY = height
        var anyMaxX = -1
        var anyMaxY = -1

        var idx = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val a = (pixels[idx++] ushr 24) and 0xFF
                if (a > 0) {
                    if (x < anyMinX) anyMinX = x
                    if (y < anyMinY) anyMinY = y
                    if (x > anyMaxX) anyMaxX = x
                    if (y > anyMaxY) anyMaxY = y
                    if (a >= thr) {
                        if (x < minX) minX = x
                        if (y < minY) minY = y
                        if (x > maxX) maxX = x
                        if (y > maxY) maxY = y
                    }
                }
            }
        }
        return when {
            maxX >= minX && maxY >= minY -> AlphaBounds(minX, minY, maxX + 1, maxY + 1)
            anyMaxX >= anyMinX && anyMaxY >= anyMinY -> AlphaBounds(anyMinX, anyMinY, anyMaxX + 1, anyMaxY + 1)
            else -> null
        }
    }

    /** Measures both visible (`alpha >= threshold`) and full (`alpha > 0`) bounds in one `getPixels` pass. */
    fun computeAlphaBoundsPair(
        bitmap: Bitmap,
        alphaThreshold: Int = DEFAULT_ALPHA_BOUNDS_THRESHOLD,
    ): Pair<AlphaBounds?, AlphaBounds?> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null to null
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val visible = computeAlphaBoundsFromPixels(pixels, w, h, alphaThreshold)
        val full = computeAlphaBoundsFromPixels(pixels, w, h, 1)
        return visible to full
    }

    /**
     * Pure JVM-testable Transparent Padding layout calculator aligning Native Bitmap visible
     * Alpha Bounds with Full Overlay inside Samsung's verified sprite buffer (`32 + (step - 1) * 16`).
     *
     * Guarantees:
     * - Step 1: no extra padding (`appliedPadding = false`), matching DEV3 baseline exactly.
     * - Steps 2..9: square canvas == Samsung native sprite buffer (`48..160px`) so SurfaceFlinger
     *   stays 1:1 without upscaling blur or aspect-ratio distortion.
     * - Preserves ALL `alpha > 0` pixels (including semi-transparent borders and shadows).
     * - Preserves aspect ratio and anchors near Full Overlay's own visible origin (never blindly
     *   centers arrow cursors in a way that breaks visual tip alignment), recalculating hotspot
     *   from the exact final scale and offset.
     */
    fun computePaddedNativeLayout(
        sourceWidth: Int,
        sourceHeight: Int,
        sourceVisibleBounds: AlphaBounds?,
        sourceFullBounds: AlphaBounds?,
        sourceHotspotX: Float,
        sourceHotspotY: Float,
        targetCanvasWidth: Int,
        targetCanvasHeight: Int,
        targetVisibleBounds: AlphaBounds?,
        samsungRawStep: Int,
    ): PaddedNativeLayout {
        val cleanStep = SamsungPointerSizeSync.clampRawStep(samsungRawStep)
        val srcW = sourceWidth.coerceAtLeast(1)
        val srcH = sourceHeight.coerceAtLeast(1)
        val dstW = targetCanvasWidth.coerceAtLeast(1)
        val dstH = targetCanvasHeight.coerceAtLeast(1)

        if (cleanStep <= 1) {
            val scale = minOf(dstW.toFloat() / srcW.toFloat(), dstH.toFloat() / srcH.toFloat())
            val drawW = srcW * scale
            val drawH = srcH * scale
            val hx = (sourceHotspotX * scale).coerceIn(0f, (dstW - 1).toFloat())
            val hy = (sourceHotspotY * scale).coerceIn(0f, (dstH - 1).toFloat())
            return PaddedNativeLayout(
                canvasWidth = dstW,
                canvasHeight = dstH,
                drawLeft = 0f,
                drawTop = 0f,
                drawWidth = drawW,
                drawHeight = drawH,
                scale = scale,
                hotspotX = hx,
                hotspotY = hy,
                appliedPadding = false,
            )
        }

        val bufferPx = SamsungPointerSizeSync.nativeBufferSizePxForRawStep(cleanStep)
        val srcVis = sourceVisibleBounds?.takeIf { !it.isEmpty } ?: AlphaBounds(0, 0, srcW, srcH)
        val srcFull = sourceFullBounds?.takeIf { !it.isEmpty } ?: srcVis
        val tgtVis = targetVisibleBounds?.takeIf { !it.isEmpty } ?: AlphaBounds(0, 0, dstW, dstH)

        // When Samsung buffer >= Full Overlay canvas (steps 7..9: 128/144/160 vs 128), match exact
        // visible pixels inside transparent padding. For steps 2..6 (48..112 vs 65..128), preserve
        // Full Overlay's exact visible fill ratio inside Samsung's fixed buffer.
        val targetMaxEdge = maxOf(dstW, dstH).toFloat().coerceAtLeast(1f)
        val denom = maxOf(bufferPx.toFloat(), targetMaxEdge)
        val anchorRatio = bufferPx.toFloat() / denom

        val desiredVisW = tgtVis.width.toFloat() * anchorRatio
        val desiredVisH = tgtVis.height.toFloat() * anchorRatio
        var scale = minOf(
            desiredVisW / srcVis.width.toFloat().coerceAtLeast(1f),
            desiredVisH / srcVis.height.toFloat().coerceAtLeast(1f),
        ).coerceAtLeast(0.01f)

        // Prevent clipping ANY semi-transparent (alpha > 0) edge or shadow pixel.
        val fullW = srcFull.width.toFloat().coerceAtLeast(1f)
        val fullH = srcFull.height.toFloat().coerceAtLeast(1f)
        val maxScaleToFit = minOf(bufferPx.toFloat() / fullW, bufferPx.toFloat() / fullH)
        if (scale > maxScaleToFit) {
            scale = maxScaleToFit
        }

        // Anchor visible bounds proportionally to Full Overlay's own visible origin so arrows stay
        // anchored at top-left while crosshairs/rings stay naturally centered.
        val preferredDrawLeft = (tgtVis.left.toFloat() * anchorRatio) - (srcVis.left.toFloat() * scale)
        val preferredDrawTop = (tgtVis.top.toFloat() * anchorRatio) - (srcVis.top.toFloat() * scale)

        val minDrawLeft = -srcFull.left.toFloat() * scale
        val maxDrawLeft = bufferPx.toFloat() - srcFull.right.toFloat() * scale
        val rawLeft = if (minDrawLeft <= maxDrawLeft) {
            preferredDrawLeft.coerceIn(minDrawLeft, maxDrawLeft)
        } else {
            (bufferPx.toFloat() - srcW * scale) * 0.5f
        }

        val minDrawTop = -srcFull.top.toFloat() * scale
        val maxDrawTop = bufferPx.toFloat() - srcFull.bottom.toFloat() * scale
        val rawTop = if (minDrawTop <= maxDrawTop) {
            preferredDrawTop.coerceIn(minDrawTop, maxDrawTop)
        } else {
            (bufferPx.toFloat() - srcH * scale) * 0.5f
        }

        // Snap near-integer positions only when full alpha bounds stay completely inside canvas.
        val snappedLeft = if (minDrawLeft <= maxDrawLeft) {
            rawLeft.roundToInt().toFloat().coerceIn(minDrawLeft, maxDrawLeft)
        } else {
            rawLeft
        }
        val snappedTop = if (minDrawTop <= maxDrawTop) {
            rawTop.roundToInt().toFloat().coerceIn(minDrawTop, maxDrawTop)
        } else {
            rawTop
        }

        val hotspotX = (snappedLeft + sourceHotspotX * scale).coerceIn(0f, (bufferPx - 1).toFloat())
        val hotspotY = (snappedTop + sourceHotspotY * scale).coerceIn(0f, (bufferPx - 1).toFloat())

        return PaddedNativeLayout(
            canvasWidth = bufferPx,
            canvasHeight = bufferPx,
            drawLeft = snappedLeft,
            drawTop = snappedTop,
            drawWidth = srcW * scale,
            drawHeight = srcH * scale,
            scale = scale,
            hotspotX = hotspotX,
            hotspotY = hotspotY,
            appliedPadding = true,
        )
    }

    /**
     * Single-pass render from highest-quality [source] onto a transparent Samsung-buffer-aligned
     * canvas using [computePaddedNativeLayout]. Zero intermediate downscale/upscale passes; disables
     * bilinear filtering on exact 1:1 pixel-aligned copies for crisp borders.
     */
    fun renderPaddedNativeBitmap(
        source: Bitmap,
        sourceHotspotX: Float,
        sourceHotspotY: Float,
        targetCanvasWidth: Int,
        targetCanvasHeight: Int,
        targetVisibleBounds: AlphaBounds?,
        samsungRawStep: Int,
        opacity: Float = 1.0f,
    ): RenderedCursor {
        val (srcVis, srcFull) = computeAlphaBoundsPair(source)
        val layout = computePaddedNativeLayout(
            sourceWidth = source.width,
            sourceHeight = source.height,
            sourceVisibleBounds = srcVis,
            sourceFullBounds = srcFull,
            sourceHotspotX = sourceHotspotX,
            sourceHotspotY = sourceHotspotY,
            targetCanvasWidth = targetCanvasWidth,
            targetCanvasHeight = targetCanvasHeight,
            targetVisibleBounds = targetVisibleBounds,
            samsungRawStep = samsungRawStep,
        )
        val out = Bitmap.createBitmap(layout.canvasWidth, layout.canvasHeight, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
        }
        val canvas = Canvas(out)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val exactOneToOne = kotlin.math.abs(layout.scale - 1.0f) < 0.005f &&
            kotlin.math.abs(layout.drawLeft - layout.drawLeft.roundToInt()) < 0.01f &&
            kotlin.math.abs(layout.drawTop - layout.drawTop.roundToInt()) < 0.01f
        val flags = if (exactOneToOne) {
            Paint.ANTI_ALIAS_FLAG
        } else {
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
        }
        val paint = Paint(flags).apply {
            alpha = (opacity.coerceIn(0.15f, 1.0f) * 255f).roundToInt().coerceIn(1, 255)
        }
        val dst = RectF(
            layout.drawLeft,
            layout.drawTop,
            layout.drawLeft + layout.drawWidth,
            layout.drawTop + layout.drawHeight,
        )
        canvas.drawBitmap(source, null, dst, paint)
        return RenderedCursor(
            bitmap = out,
            hotspotX = layout.hotspotX,
            hotspotY = layout.hotspotY,
            sourceWidth = source.width,
            sourceHeight = source.height,
            sourceHotspotX = sourceHotspotX,
            sourceHotspotY = sourceHotspotY,
        )
    }

    fun arrowVertices(): List<Pair<Float, Float>> = listOf(
        HOTSPOT_X to HOTSPOT_Y,
        6f to 48f,
        18f to 37f,
        26f to 55f,
        34f to 51f,
        26f to 34f,
        42f to 34f,
    )

    fun createNeonArrowBitmap(): Bitmap = renderCursor(CursorAppearanceConfig(), null).bitmap

    fun renderCursor(
        config: CursorAppearanceConfig,
        importedSource: Bitmap?,
        exactSourceHotspot: Pair<Float, Float>? = null,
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
        val out = Bitmap.createBitmap(metrics.widthPx, metrics.heightPx, Bitmap.Config.ARGB_8888).apply {
            // CRITICAL DEV.4 FIX: Prevent Canvas.drawBitmap from applying phone-vs-DeX density scaling
            // (e.g. 480dpi phone bitmap drawn onto 149dpi DeX overlay canvas).
            density = Bitmap.DENSITY_NONE
        }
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

        val srcHx: Float
        val srcHy: Float
        val finalHx: Float
        val finalHy: Float
        if (exactSourceHotspot != null && c.rotationDegrees == 0f) {
            srcHx = exactSourceHotspot.first
            srcHy = exactSourceHotspot.second
            val unified = CursorCoordinateMapper.UnifiedHotspot.create(
                sourceWidth = srcW,
                sourceHeight = srcH,
                sourceHotspotX = srcHx,
                sourceHotspotY = srcHy,
                renderedWidth = metrics.widthPx,
                renderedHeight = metrics.heightPx,
            )
            finalHx = unified.scaledHotspotX
            finalHy = unified.scaledHotspotY
        } else {
            srcHx = exactSourceHotspot?.first ?: (c.hotspotNormX * srcW)
            srcHy = exactSourceHotspot?.second ?: (c.hotspotNormY * srcH)
            finalHx = metrics.hotspotX
            finalHy = metrics.hotspotY
        }

        return RenderedCursor(
            bitmap = out,
            hotspotX = finalHx,
            hotspotY = finalHy,
            sourceWidth = srcW,
            sourceHeight = srcH,
            sourceHotspotX = srcHx,
            sourceHotspotY = srcHy,
        )
    }

    /**
     * Renders a crisp, color-matched built-in vector cursor for any contextual [CursorRole]
     * (used when a theme does not supply a custom file for that role).
     */
    fun renderBuiltInRoleCursor(role: CursorRole, baseConfig: CursorAppearanceConfig): RenderedCursor {
        if (role == CursorRole.NORMAL) {
            return renderCursor(baseConfig.copy(sourceKind = CursorSourceKind.BUILTIN), null)
        }
        val c = baseConfig.clamped()
        val size = c.sizePx.coerceIn(24, 128)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
        }
        val canvas = Canvas(out)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        val alphaInt = (c.opacity * 255f).roundToInt().coerceIn(1, 255)
        val s = size / 64f
        val fillColor = c.fillColorArgb
        val borderColor = if (c.borderEnabled) c.borderColorArgb else Color.TRANSPARENT

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = borderColor
            alpha = alphaInt
            strokeWidth = (5.5f * s).coerceAtLeast(2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = fillColor
            alpha = alphaInt
            strokeWidth = (3.2f * s).coerceAtLeast(1.5f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
            alpha = alphaInt
        }

        fun drawPathWithOutline(p: Path) {
            if (c.borderEnabled) {
                strokePaint.strokeWidth = (c.borderWidthPx * 1.8f * s).coerceAtLeast(2.5f)
                canvas.drawPath(p, strokePaint)
            }
            canvas.drawPath(p, fillPaint)
        }

        fun drawLinesWithOutline(drawBlock: (Paint) -> Unit) {
            if (c.borderEnabled) {
                strokePaint.strokeWidth = (6.2f * s).coerceAtLeast(3f)
                drawBlock(strokePaint)
            }
            drawBlock(fillStrokePaint)
        }

        var hx = size * 0.5f
        var hy = size * 0.5f

        when (role) {
            CursorRole.TEXT -> {
                drawLinesWithOutline { p ->
                    canvas.drawLine(32f * s, 10f * s, 32f * s, 54f * s, p)
                    canvas.drawLine(22f * s, 10f * s, 42f * s, 10f * s, p)
                    canvas.drawLine(22f * s, 54f * s, 42f * s, 54f * s, p)
                    canvas.drawLine(27f * s, 32f * s, 37f * s, 32f * s, p)
                }
            }
            CursorRole.VERTICAL_TEXT -> {
                drawLinesWithOutline { p ->
                    canvas.drawLine(10f * s, 32f * s, 54f * s, 32f * s, p)
                    canvas.drawLine(10f * s, 22f * s, 10f * s, 42f * s, p)
                    canvas.drawLine(54f * s, 22f * s, 54f * s, 42f * s, p)
                }
            }
            CursorRole.PRECISION -> {
                drawCrosshair(canvas, c, s, s, s, alphaInt)
            }
            CursorRole.CELL -> {
                val p = Path().apply {
                    addRect(26f * s, 10f * s, 38f * s, 54f * s, Path.Direction.CW)
                    addRect(10f * s, 26f * s, 54f * s, 38f * s, Path.Direction.CW)
                }
                drawPathWithOutline(p)
            }
            CursorRole.LINK -> {
                // Pointing finger hand silhouette; fingertip at (22, 8)
                hx = 22f * s
                hy = 8f * s
                val p = Path().apply {
                    moveTo(22f * s, 8f * s)
                    lineTo(27f * s, 8f * s)
                    lineTo(27f * s, 26f * s)
                    lineTo(35f * s, 24f * s)
                    lineTo(35f * s, 28f * s)
                    lineTo(42f * s, 26f * s)
                    lineTo(42f * s, 31f * s)
                    lineTo(48f * s, 30f * s)
                    lineTo(48f * s, 46f * s)
                    lineTo(40f * s, 56f * s)
                    lineTo(20f * s, 56f * s)
                    lineTo(12f * s, 40f * s)
                    lineTo(17f * s, 35f * s)
                    lineTo(22f * s, 38f * s)
                    close()
                }
                drawPathWithOutline(p)
            }
            CursorRole.GRAB, CursorRole.GRABBING -> {
                val p = Path().apply {
                    val top = if (role == CursorRole.GRABBING) 22f else 14f
                    addRoundRect(
                        RectF(16f * s, top * s, 48f * s, 52f * s),
                        10f * s,
                        10f * s,
                        Path.Direction.CW,
                    )
                }
                drawPathWithOutline(p)
            }
            CursorRole.RESIZE_EW -> {
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, 0f, s, c.borderEnabled, strokePaint, fillStrokePaint)
            }
            CursorRole.RESIZE_NS -> {
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, 90f, s, c.borderEnabled, strokePaint, fillStrokePaint)
            }
            CursorRole.RESIZE_NWSE -> {
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, 45f, s, c.borderEnabled, strokePaint, fillStrokePaint)
            }
            CursorRole.RESIZE_NESW -> {
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, -45f, s, c.borderEnabled, strokePaint, fillStrokePaint)
            }
            CursorRole.MOVE -> {
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, 0f, s, c.borderEnabled, strokePaint, fillStrokePaint)
                drawDoubleArrow(canvas, 32f * s, 32f * s, 22f * s, 90f, s, c.borderEnabled, strokePaint, fillStrokePaint)
            }
            CursorRole.UNAVAILABLE -> {
                drawLinesWithOutline { p ->
                    canvas.drawCircle(32f * s, 32f * s, 19f * s, p)
                    canvas.drawLine(19f * s, 19f * s, 45f * s, 45f * s, p)
                }
            }
            CursorRole.BUSY, CursorRole.WORKING_BG -> {
                val p = Path().apply {
                    moveTo(18f * s, 12f * s)
                    lineTo(46f * s, 12f * s)
                    lineTo(35f * s, 32f * s)
                    lineTo(46f * s, 52f * s)
                    lineTo(18f * s, 52f * s)
                    lineTo(29f * s, 32f * s)
                    close()
                }
                drawPathWithOutline(p)
            }
            CursorRole.ZOOM_IN, CursorRole.ZOOM_OUT -> {
                hx = 26f * s
                hy = 26f * s
                drawLinesWithOutline { p ->
                    canvas.drawCircle(26f * s, 26f * s, 15f * s, p)
                    canvas.drawLine(37f * s, 37f * s, 53f * s, 53f * s, p)
                    canvas.drawLine(19f * s, 26f * s, 33f * s, 26f * s, p)
                    if (role == CursorRole.ZOOM_IN) {
                        canvas.drawLine(26f * s, 19f * s, 26f * s, 33f * s, p)
                    }
                }
            }
            CursorRole.HANDWRITING -> {
                hx = 12f * s
                hy = 52f * s
                val p = Path().apply {
                    moveTo(12f * s, 52f * s)
                    lineTo(18f * s, 36f * s)
                    lineTo(44f * s, 10f * s)
                    lineTo(54f * s, 20f * s)
                    lineTo(28f * s, 46f * s)
                    close()
                }
                drawPathWithOutline(p)
            }
            CursorRole.HELP, CursorRole.COPY, CursorRole.ALIAS, CursorRole.CONTEXT_MENU -> {
                // Arrow + distinct bottom-right badge
                hx = HOTSPOT_X * s
                hy = HOTSPOT_Y * s
                drawBuiltInStyle(canvas, c.copy(sourceKind = CursorSourceKind.BUILTIN), size, size, alphaInt)
                val badgeCx = 46f * s
                val badgeCy = 46f * s
                val badgeR = 11f * s
                val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = when (role) {
                        CursorRole.COPY -> 0xFF00C853.toInt()
                        CursorRole.ALIAS -> 0xFF2979FF.toInt()
                        CursorRole.HELP -> 0xFFFFAB00.toInt()
                        else -> 0xFF7C4DFF.toInt()
                    }
                    alpha = alphaInt
                }
                val badgeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    color = Color.WHITE
                    strokeWidth = (2.2f * s).coerceAtLeast(1.5f)
                    alpha = alphaInt
                }
                canvas.drawCircle(badgeCx, badgeCy, badgeR, badgeBg)
                canvas.drawCircle(badgeCx, badgeCy, badgeR, badgeRing)
                val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    alpha = alphaInt
                    strokeWidth = (2.4f * s).coerceAtLeast(1.5f)
                    strokeCap = Paint.Cap.ROUND
                }
                when (role) {
                    CursorRole.COPY -> {
                        canvas.drawLine(badgeCx - 5f * s, badgeCy, badgeCx + 5f * s, badgeCy, glyph)
                        canvas.drawLine(badgeCx, badgeCy - 5f * s, badgeCx, badgeCy + 5f * s, glyph)
                    }
                    CursorRole.ALIAS -> {
                        canvas.drawLine(badgeCx - 4f * s, badgeCy + 4f * s, badgeCx + 4f * s, badgeCy - 4f * s, glyph)
                    }
                    CursorRole.HELP -> {
                        canvas.drawCircle(badgeCx, badgeCy + 4f * s, 1.4f * s, glyph)
                        canvas.drawLine(badgeCx, badgeCy - 4f * s, badgeCx, badgeCy + 0.5f * s, glyph)
                    }
                    else -> {
                        canvas.drawLine(badgeCx - 4.5f * s, badgeCy - 3f * s, badgeCx + 4.5f * s, badgeCy - 3f * s, glyph)
                        canvas.drawLine(badgeCx - 4.5f * s, badgeCy, badgeCx + 4.5f * s, badgeCy, glyph)
                        canvas.drawLine(badgeCx - 4.5f * s, badgeCy + 3f * s, badgeCx + 4.5f * s, badgeCy + 3f * s, glyph)
                    }
                }
            }
            CursorRole.NORMAL -> Unit
        }

        return RenderedCursor(
            bitmap = out,
            hotspotX = hx.coerceIn(0f, (size - 1).toFloat()),
            hotspotY = hy.coerceIn(0f, (size - 1).toFloat()),
        )
    }

    private fun drawDoubleArrow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        halfLen: Float,
        deg: Float,
        s: Float,
        drawBorder: Boolean,
        borderPaint: Paint,
        fillPaint: Paint,
    ) {
        canvas.save()
        canvas.rotate(deg, cx, cy)
        val head = 8f * s
        fun render(p: Paint) {
            canvas.drawLine(cx - halfLen, cy, cx + halfLen, cy, p)
            canvas.drawLine(cx - halfLen, cy, cx - halfLen + head, cy - head * 0.7f, p)
            canvas.drawLine(cx - halfLen, cy, cx - halfLen + head, cy + head * 0.7f, p)
            canvas.drawLine(cx + halfLen, cy, cx + halfLen - head, cy - head * 0.7f, p)
            canvas.drawLine(cx + halfLen, cy, cx + halfLen - head, cy + head * 0.7f, p)
        }
        if (drawBorder) {
            borderPaint.strokeWidth = (6.2f * s).coerceAtLeast(3f)
            render(borderPaint)
        }
        render(fillPaint)
        canvas.restore()
    }

    private fun drawImportedBitmap(
        canvas: Canvas,
        source: Bitmap,
        targetW: Int,
        targetH: Int,
        c: CursorAppearanceConfig,
        alphaInt: Int,
    ) {
        // Keep dst aligned strictly to (0, 0, targetW, targetH) so scaledHotspotX/Y always
        // match the exact rendered pixel without shadow-induced offset drift.
        val dst = RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())

        if (c.shadowEnabled && c.shadowRadiusPx > 0.5f) {
            val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = PorterDuffColorFilter(c.shadowColorArgb, PorterDuff.Mode.SRC_IN)
                alpha = ((Color.alpha(c.shadowColorArgb) / 255f) * alphaInt).roundToInt().coerceIn(0, 255)
                maskFilter = BlurMaskFilter(c.shadowRadiusPx.coerceAtLeast(1f), BlurMaskFilter.Blur.NORMAL)
            }
            val shadowRect = RectF(dst).apply { offset(c.shadowRadiusPx * 0.35f, c.shadowRadiusPx * 0.45f) }
            canvas.drawBitmap(source, null, shadowRect, shadowPaint)
        }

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

        val exactOneToOne = targetW == source.width && targetH == source.height && c.rotationDegrees == 0f
        val mainFlags = if (exactOneToOne) {
            Paint.ANTI_ALIAS_FLAG
        } else {
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
        }
        val mainPaint = Paint(mainFlags).apply {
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
                7f to 6f, 16f to 52f, 25f to 36f, 39f to 55f, 45f to 49f, 32f to 31f, 50f to 26f,
            )
            BuiltInCursorStyle.MINIMAL_TRIANGLE -> listOf(
                8f to 7f, 14f to 51f, 27f to 34f, 48f to 29f,
            )
            BuiltInCursorStyle.PIXEL_RETRO -> listOf(
                8f to 6f, 8f to 48f, 16f to 48f, 16f to 40f, 24f to 40f, 24f to 54f,
                34f to 54f, 34f to 38f, 44f to 38f, 44f to 30f, 36f to 30f, 36f to 22f,
                28f to 22f, 28f to 14f, 18f to 14f, 18f to 6f,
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
            inScaled = false
        }
        val decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts) ?: return null
        val out = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            val copy = decoded.copy(Bitmap.Config.ARGB_8888, false)
            decoded.recycle()
            copy
        }
        out.density = Bitmap.DENSITY_NONE
        return out
    }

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
            inScaled = false
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val argb = if (raw.config == Bitmap.Config.ARGB_8888) {
            raw
        } else {
            val copy = raw.copy(Bitmap.Config.ARGB_8888, false)
            raw.recycle()
            copy
        }
        argb.density = Bitmap.DENSITY_NONE
        if (argb.width <= maxEdgePx && argb.height <= maxEdgePx) return argb
        val scale = maxEdgePx.toFloat() / maxOf(argb.width, argb.height).toFloat()
        val m = Matrix().apply { postScale(scale, scale) }
        val scaled = Bitmap.createBitmap(argb, 0, 0, argb.width, argb.height, m, true)
        scaled.density = Bitmap.DENSITY_NONE
        if (scaled !== argb) argb.recycle()
        return scaled
    }
}
