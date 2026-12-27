package com.dexadvanced.cursorfx

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal val CURSORFX_COLOR_PALETTE: List<Int> = listOf(
    0xFF39FF14.toInt(), // Neon Green
    0xFF00E5FF.toInt(), // Electric Cyan
    0xFF38A7FF.toInt(), // Sky Blue
    0xFF2979FF.toInt(), // Cobalt Blue
    0xFFB388FF.toInt(), // Electric Violet
    0xFFFF3D71.toInt(), // Neon Pink
    0xFFFF5265.toInt(), // Coral Red
    0xFFFF6D00.toInt(), // Bright Orange
    0xFFFFD600.toInt(), // Amber Yellow
    0xFF10B981.toInt(), // Emerald Green
    0xFFFFFFFF.toInt(), // Pure White
    0xFF111827.toInt(), // Deep Black
)

/**
 * Pure JVM-testable HSV <-> ARGB conversion math used by the reusable CursorFX Color Picker.
 */
object CursorFxColorMath {
    data class Hsv(val hue: Float, val saturation: Float, val value: Float)

    fun argbToHsv(argb: Int): Hsv {
        val r = ((argb shr 16) and 0xFF) / 255f
        val g = ((argb shr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC

        val h = when {
            delta <= 1e-6f -> 0f
            maxC == r -> 60f * (((g - b) / delta) % 6f)
            maxC == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val s = if (maxC <= 1e-6f) 0f else delta / maxC
        return Hsv(hue = h.coerceIn(0f, 360f), saturation = s.coerceIn(0f, 1f), value = maxC.coerceIn(0f, 1f))
    }

    fun hsvToArgb(hue: Float, saturation: Float, value: Float): Int {
        val h = ((hue % 360f) + 360f) % 360f
        val s = saturation.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)
        val c = v * s
        val x = c * (1f - abs((h / 60f) % 2f - 1f))
        val m = v - c
        val (rp, gp, bp) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val r = ((rp + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((gp + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((bp + m) * 255f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    fun formatHex(argb: Int): String = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(argb)

    fun parseHex(input: String?): Int? = CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb(input)
}

/**
 * DEV.10 Real-Size Interactive Live Cursor Preview:
 * - Renders the cursor at its true real-world size synced with Samsung DeX pointer size & display density
 *   (NEVER stretches bitmaps to fill the preview card, NEVER distorts aspect ratio).
 * - Automatically adapts its surface and checkerboard to Samsung's system Light/Dark theme.
 * - Plays multi-frame `.ani` animations cleanly at real frame durations without clipping frames.
 * - Maps tap & drag hotspot adjustments directly onto the centered cursor's exact bounding rectangle.
 */
@Composable
fun InteractiveCursorPreviewCard(
    context: Context,
    appearance: CursorAppearanceConfig,
    onHotspotChanged: (Float, Float) -> Unit,
    modifier: Modifier = Modifier,
    targetDisplayDensityDpi: Int = 160,
    systemDarkTheme: Boolean = isSystemInDarkTheme(),
) {
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    val localDensity = LocalDensity.current

    // Load imported static bitmap or animated ANI frames cleanly with lifecycle disposal.
    val loadedAni = remember(appearance.sourceKind, appearance.assetFile, appearance.sizePx) {
        if (appearance.sourceKind == CursorSourceKind.IMPORTED_ANI && !appearance.assetFile.isNullOrBlank()) {
            CursorFxProfileStore.decodeAssetAni(context, appearance.assetFile, appearance.sizePx)
        } else {
            null
        }
    }
    DisposableEffect(loadedAni) {
        onDispose { loadedAni?.recycle() }
    }

    val loadedStatic = remember(appearance.sourceKind, appearance.assetFile, appearance.sizePx) {
        if (appearance.sourceKind == CursorSourceKind.IMPORTED_STATIC && !appearance.assetFile.isNullOrBlank()) {
            CursorFxProfileStore.decodeAssetStaticBitmap(context, appearance.assetFile, appearance.sizePx)
        } else {
            null
        }
    }
    DisposableEffect(loadedStatic) {
        onDispose { loadedStatic?.let { if (!it.isRecycled) it.recycle() } }
    }

    // Automatically play multi-frame ANI animation at exact real frame durations.
    var aniStepPos by remember(loadedAni) { mutableIntStateOf(0) }
    LaunchedEffect(loadedAni) {
        if (loadedAni == null || loadedAni.frames.size <= 1) return@LaunchedEffect
        while (true) {
            val stepDuration = loadedAni.stepDurationsMs.getOrElse(aniStepPos) { 100L }
            delay(stepDuration)
            aniStepPos = (aniStepPos + 1) % loadedAni.stepFrameIndices.size
        }
    }

    val sourceFrame: Bitmap? = when {
        loadedAni != null -> {
            val frameIdx = loadedAni.stepFrameIndices.getOrElse(aniStepPos) { 0 }.coerceIn(0, loadedAni.frames.lastIndex)
            loadedAni.frames[frameIdx].bitmap
        }
        else -> loadedStatic
    }

    val cleanAppearance = remember(appearance) { appearance.normalizedForDev5(appearance.sizePx) }
    val rendered = remember(cleanAppearance, sourceFrame) {
        CursorBitmapFactory.renderCursor(cleanAppearance, sourceFrame)
    }
    val imageBitmap = remember(rendered) { rendered.bitmap.asImageBitmap() }
    DisposableEffect(rendered) {
        onDispose { if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle() }
    }

    // Compute exact real-size preview dp from rendered bitmap + target DeX display density (never stretched!).
    val previewMetrics = remember(rendered.bitmap.width, rendered.bitmap.height, targetDisplayDensityDpi) {
        CursorClickHighlight.CursorPreviewSizing.computeRealSizeDp(
            bitmapWidthPx = rendered.bitmap.width,
            bitmapHeightPx = rendered.bitmap.height,
            targetDisplayDensityDpi = targetDisplayDensityDpi,
        )
    }
    val iconWidthPx = with(localDensity) { previewMetrics.cursorWidthDp.dp.toPx() }.coerceAtLeast(1f)
    val iconHeightPx = with(localDensity) { previewMetrics.cursorHeightDp.dp.toPx() }.coerceAtLeast(1f)

    // System Light/Dark adaptive preview surface & checkerboard using DexAdvanced palette tokens.
    val bgColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surface
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val gridColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surfaceContainer
    } else {
        MaterialTheme.colorScheme.surfaceContainerHigh
    }

    fun mapOffsetToHotspot(offset: Offset): Pair<Float, Float> {
        val left = ((boxSize.width - iconWidthPx) * 0.5f).coerceAtLeast(0f)
        val top = ((boxSize.height - iconHeightPx) * 0.5f).coerceAtLeast(0f)
        val nx = ((offset.x - left) / iconWidthPx).coerceIn(0f, 1f)
        val ny = ((offset.y - top) / iconHeightPx).coerceIn(0f, 1f)
        return nx to ny
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(R.string.cfx_preview_heading),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(previewMetrics.containerHeightDp.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(bgColor)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(iconWidthPx, iconHeightPx, boxSize) {
                    detectTapGestures { offset ->
                        val (nx, ny) = mapOffsetToHotspot(offset)
                        onHotspotChanged(nx, ny)
                    }
                }
                .pointerInput(iconWidthPx, iconHeightPx, boxSize) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val (nx, ny) = mapOffsetToHotspot(change.position)
                        onHotspotChanged(nx, ny)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Subtle system-adaptive checkerboard so transparent edges remain crisp in both Light & Dark themes.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cell = 12.dp.toPx()
                var y = 0f
                var row = 0
                while (y < size.height) {
                    var x = if (row % 2 == 0) 0f else cell
                    while (x < size.width) {
                        drawRect(gridColor, topLeft = Offset(x, y), size = androidx.compose.ui.geometry.Size(cell, cell))
                        x += cell * 2f
                    }
                    y += cell
                    row++
                }
            }

            // Real-size cursor centered without upscaling to box bounds or altering aspect ratio.
            Image(
                bitmap = imageBitmap,
                contentDescription = stringResource(R.string.cfx_preview_cd),
                filterQuality = FilterQuality.Low,
                contentScale = ContentScale.Fit,
                modifier = Modifier.size(
                    width = previewMetrics.cursorWidthDp.dp,
                    height = previewMetrics.cursorHeightDp.dp,
                ),
            )

            // Hotspot crosshair anchored accurately to the centered real-size cursor rectangle.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val left = (size.width - iconWidthPx) * 0.5f
                val top = (size.height - iconHeightPx) * 0.5f
                val hx = left + (rendered.hotspotX / (rendered.bitmap.width - 1).coerceAtLeast(1)) * iconWidthPx
                val hy = top + (rendered.hotspotY / (rendered.bitmap.height - 1).coerceAtLeast(1)) * iconHeightPx
                val arm = 8.dp.toPx()
                drawLine(Color(0xFFFF1744), Offset(hx - arm, hy), Offset(hx + arm, hy), strokeWidth = 2f)
                drawLine(Color(0xFFFF1744), Offset(hx, hy - arm), Offset(hx, hy + arm), strokeWidth = 2f)
                drawCircle(Color.White, radius = 3.5.dp.toPx(), center = Offset(hx, hy))
                drawCircle(Color(0xFFFF1744), radius = 2.dp.toPx(), center = Offset(hx, hy))
            }
        }

        val aniSuffix = if (loadedAni != null) " · ANI (${loadedAni.frames.size}f)" else ""
        Text(
            text = stringResource(
                R.string.cfx_preview_live_meta,
                rendered.bitmap.width,
                rendered.bitmap.height,
                rendered.hotspotX.roundToInt(),
                rendered.hotspotY.roundToInt(),
            ) + aniSuffix,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = stringResource(R.string.cfx_hotspot_drag_hint),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Interactive live preview for motion effects:
 * - Adapts automatically to Samsung system Light/Dark theme.
 * - For [MotionEffectType.NONE]: shows a clean quiet preview with zero background animation loop.
 * - For motion effects (Trail, Sparkles, Neon Glow, Rainbow, Bubbles, Highlight Ring): auto-orbits and tracks drag.
 */
@Composable
fun InteractiveEffectPreviewBox(
    config: MotionEffectConfig,
    effectivePointerSizePx: Int,
    modifier: Modifier = Modifier,
    systemDarkTheme: Boolean = isSystemInDarkTheme(),
) {
    val engine = remember { MotionEffectEngine() }
    val density = LocalDensity.current.density
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var pointerOverride by remember { mutableStateOf<Offset?>(null) }
    var tickMs by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }

    val previewConfig = remember(config) { config.withSelectedType(config.type) }

    LaunchedEffect(previewConfig.type, previewConfig.animationSpeed, previewConfig.targetFps) {
        if (previewConfig.type == MotionEffectType.NONE) {
            engine.reset()
            tickMs = SystemClock.uptimeMillis()
            return@LaunchedEffect
        }
        var angle = 0.0
        while (true) {
            val now = SystemClock.uptimeMillis()
            val pos = pointerOverride ?: run {
                val w = boxSize.width.coerceAtLeast(1).toFloat()
                val h = boxSize.height.coerceAtLeast(1).toFloat()
                angle += 0.055 * previewConfig.animationSpeed
                val x = w * 0.5f + (cos(angle) * w * 0.34f).toFloat()
                val y = h * 0.5f + (sin(angle * 2.0) * h * 0.26f).toFloat()
                Offset(x, y)
            }
            engine.step(now, pos.x, pos.y, previewConfig, density)
            tickMs = now
            delay((1000L / previewConfig.targetFps.coerceIn(30, 60)).coerceAtLeast(16L))
        }
    }

    val surfaceColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surface
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val hintText = if (previewConfig.type == MotionEffectType.NONE) {
        stringResource(R.string.cfx_effect_none_preview_hint)
    } else {
        stringResource(R.string.cfx_effect_preview_hint)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(144.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(surfaceColor)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
            .onSizeChanged { boxSize = it }
            .pointerInput(previewConfig.type, effectivePointerSizePx) {
                if (previewConfig.type != MotionEffectType.NONE) {
                    detectDragGestures(
                        onDragStart = { offset -> pointerOverride = offset },
                        onDragEnd = { pointerOverride = null },
                        onDragCancel = { pointerOverride = null },
                    ) { change, _ ->
                        change.consume()
                        pointerOverride = change.position
                    }
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val now = tickMs
            drawIntoCanvas { canvas ->
                engine.draw(canvas.nativeCanvas, now, previewConfig, density)
            }
        }
        Text(
            text = hintText,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp),
        )
    }
}

/**
 * Reusable CursorFX color selector combining quick popular swatches with a full HSV Color Picker dialog.
 * Applies and auto-saves immediately via [onSelect] without restarting CursorFX runtime or overlay.
 */
@Composable
fun CursorFxColorPickerControl(
    label: String,
    selectedArgb: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    systemDarkTheme: Boolean = isSystemInDarkTheme(),
    tooltip: @Composable (String, @Composable () -> Unit) -> Unit = { _, content -> content() },
) {
    var showPicker by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { showPicker = true }
                    .padding(end = 6.dp, top = 2.dp, bottom = 2.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(Color(selectedArgb))
                        .border(1.5.dp, MaterialTheme.colorScheme.outline, CircleShape),
                )
                Column {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = CursorFxColorMath.formatHex(selectedArgb),
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            tooltip(stringResource(R.string.cfx_tip_color_picker)) {
                OutlinedButton(onClick = { showPicker = true }) {
                    Text(stringResource(R.string.cfx_btn_pick_color))
                }
            }
        }
        ColorSwatchRow(selectedArgb = selectedArgb, onSelect = onSelect)
    }

    if (showPicker) {
        CursorFxColorPickerDialog(
            title = label,
            initialArgb = selectedArgb,
            systemDarkTheme = systemDarkTheme,
            onColorChanged = onSelect,
            onDismiss = { showPicker = false },
            onConfirm = { chosen ->
                showPicker = false
                if (chosen != selectedArgb) onSelect(chosen)
            },
        )
    }
}

/**
 * Full interactive HSV Color Picker dialog:
 * - Side-by-side Current vs Selected color comparison with HEX labels.
 * - Lightweight static live preview strip (zero extra render loop).
 * - 2D Saturation × Brightness (Value) gradient pad with tap & drag.
 * - Hue spectrum slider bar (0–360°) with tap & drag.
 * - Popular color preset grid + validated HEX input field.
 * - Commits immediately on swatch tap, valid HEX entry, or drag release to avoid redundant Binder calls.
 */
@Composable
fun CursorFxColorPickerDialog(
    title: String,
    initialArgb: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
    onColorChanged: (Int) -> Unit = {},
    systemDarkTheme: Boolean = isSystemInDarkTheme(),
) {
    val originalArgb = remember { initialArgb }
    val initialHsv = remember { CursorFxColorMath.argbToHsv(initialArgb) }
    var hue by remember { mutableFloatStateOf(initialHsv.hue) }
    var sat by remember { mutableFloatStateOf(initialHsv.saturation) }
    var value by remember { mutableFloatStateOf(initialHsv.value) }
    var hexInput by remember { mutableStateOf(CursorFxColorMath.formatHex(initialArgb)) }
    var hexError by remember { mutableStateOf(false) }
    var lastCommittedArgb by remember { mutableIntStateOf(initialArgb) }

    val liveArgb = CursorFxColorMath.hsvToArgb(hue, sat, value)

    fun commitIfChanged(argb: Int) {
        if (argb != lastCommittedArgb) {
            lastCommittedArgb = argb
            onColorChanged(argb)
        }
    }

    fun applyArgb(argb: Int, commitNow: Boolean) {
        val hsv = CursorFxColorMath.argbToHsv(argb)
        hue = hsv.hue
        sat = hsv.saturation
        value = hsv.value
        hexInput = CursorFxColorMath.formatHex(argb)
        hexError = false
        if (commitNow) commitIfChanged(argb)
    }

    val previewSurface = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surface
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }

    AlertDialog(
        onDismissRequest = {
            if (lastCommittedArgb != originalArgb) onColorChanged(originalArgb)
            onDismiss()
        },
        title = {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // Current vs Selected comparison
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ColorComparisonTile(
                        label = stringResource(R.string.cfx_color_current),
                        argb = originalArgb,
                        modifier = Modifier.weight(1f),
                    )
                    ColorComparisonTile(
                        label = stringResource(R.string.cfx_color_selected),
                        argb = liveArgb,
                        modifier = Modifier.weight(1f),
                    )
                }

                // Static lightweight live preview strip (zero animation loop)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(previewSurface)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                        val c = Color(liveArgb)
                        val cy = size.height * 0.5f
                        val startX = 10.dp.toPx()
                        val endX = size.width - 28.dp.toPx()
                        drawLine(
                            brush = Brush.horizontalGradient(listOf(c.copy(alpha = 0f), c.copy(alpha = 0.55f), c)),
                            start = Offset(startX, cy),
                            end = Offset(endX, cy),
                            strokeWidth = 5.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                        drawCircle(c.copy(alpha = 0.22f), radius = 15.dp.toPx(), center = Offset(endX, cy))
                        drawCircle(c.copy(alpha = 0.5f), radius = 10.dp.toPx(), center = Offset(endX, cy))
                        drawCircle(c, radius = 5.5.dp.toPx(), center = Offset(endX, cy))
                    }
                    Text(
                        text = stringResource(R.string.cfx_color_live_preview),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterStart).padding(start = 12.dp),
                    )
                }

                // 2D Saturation × Brightness (Value) pad
                SaturationValuePad(
                    hue = hue,
                    saturation = sat,
                    value = value,
                    onChange = { nextS, nextV ->
                        sat = nextS
                        value = nextV
                        hexInput = CursorFxColorMath.formatHex(CursorFxColorMath.hsvToArgb(hue, nextS, nextV))
                        hexError = false
                    },
                    onCommit = {
                        commitIfChanged(CursorFxColorMath.hsvToArgb(hue, sat, value))
                    },
                )

                // Hue spectrum slider bar (0–360°)
                HueSliderBar(
                    hue = hue,
                    onChange = { nextH ->
                        hue = nextH
                        hexInput = CursorFxColorMath.formatHex(CursorFxColorMath.hsvToArgb(nextH, sat, value))
                        hexError = false
                    },
                    onCommit = {
                        commitIfChanged(CursorFxColorMath.hsvToArgb(hue, sat, value))
                    },
                )

                // HEX input
                OutlinedTextField(
                    value = hexInput,
                    onValueChange = { raw ->
                        hexInput = raw
                        val parsed = CursorFxColorMath.parseHex(raw)
                        if (parsed != null) {
                            val hsv = CursorFxColorMath.argbToHsv(parsed)
                            hue = hsv.hue
                            sat = hsv.saturation
                            value = hsv.value
                            hexError = false
                            commitIfChanged(parsed)
                        } else {
                            hexError = true
                        }
                    },
                    label = { Text(stringResource(R.string.cfx_label_hex_color)) },
                    singleLine = true,
                    isError = hexError,
                    supportingText = if (hexError) {
                        { Text(stringResource(R.string.cfx_hex_invalid)) }
                    } else null,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )

                // Popular quick swatches
                Text(
                    text = stringResource(R.string.cfx_color_quick_presets),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ColorSwatchRow(
                    selectedArgb = liveArgb,
                    onSelect = { applyArgb(it, commitNow = true) },
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(liveArgb) },
                enabled = !hexError,
            ) {
                Text(stringResource(R.string.cfx_btn_save))
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (lastCommittedArgb != originalArgb) onColorChanged(originalArgb)
                onDismiss()
            }) {
                Text(stringResource(R.string.cfx_btn_cancel))
            }
        },
    )
}

@Composable
private fun ColorComparisonTile(
    label: String,
    argb: Int,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Color(argb))
                .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(7.dp)),
        )
        Column {
            Text(text = label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                text = CursorFxColorMath.formatHex(argb),
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun SaturationValuePad(
    hue: Float,
    saturation: Float,
    value: Float,
    onChange: (sat: Float, value: Float) -> Unit,
    onCommit: () -> Unit,
) {
    var padSize by remember { mutableStateOf(IntSize(1, 1)) }
    val latestOnChange by androidx.compose.runtime.rememberUpdatedState(onChange)
    val latestOnCommit by androidx.compose.runtime.rememberUpdatedState(onCommit)
    val pureHueColor = Color(CursorFxColorMath.hsvToArgb(hue, 1f, 1f))
    val selectedColor = Color(CursorFxColorMath.hsvToArgb(hue, saturation, value))

    fun updateFromOffset(offset: Offset) {
        val nextS = (offset.x / padSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
        val nextV = 1f - (offset.y / padSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
        latestOnChange(nextS, nextV)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(172.dp)
            .clip(RoundedCornerShape(12.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
            .onSizeChanged { padSize = it }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    updateFromOffset(offset)
                    latestOnCommit()
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = { latestOnCommit() },
                    onDragCancel = { latestOnCommit() },
                ) { change, _ ->
                    change.consume()
                    updateFromOffset(change.position)
                }
            },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRoundRect(
                brush = Brush.horizontalGradient(listOf(Color.White, pureHueColor)),
                cornerRadius = CornerRadius(12.dp.toPx()),
            )
            drawRoundRect(
                brush = Brush.verticalGradient(listOf(Color.Transparent, Color.Black)),
                cornerRadius = CornerRadius(12.dp.toPx()),
            )
            val cx = (saturation * size.width).coerceIn(0f, size.width)
            val cy = ((1f - value) * size.height).coerceIn(0f, size.height)
            drawCircle(color = selectedColor, radius = 9.dp.toPx(), center = Offset(cx, cy))
            drawCircle(color = Color.White, radius = 9.5.dp.toPx(), center = Offset(cx, cy), style = Stroke(width = 2.5.dp.toPx()))
            drawCircle(color = Color.Black.copy(alpha = 0.45f), radius = 11.dp.toPx(), center = Offset(cx, cy), style = Stroke(width = 1.dp.toPx()))
        }
    }
}

@Composable
private fun HueSliderBar(
    hue: Float,
    onChange: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    var barWidth by remember { mutableIntStateOf(1) }
    val latestOnChange by androidx.compose.runtime.rememberUpdatedState(onChange)
    val latestOnCommit by androidx.compose.runtime.rememberUpdatedState(onCommit)
    val spectrumColors = remember {
        listOf(
            Color(0xFFFF0000),
            Color(0xFFFFFF00),
            Color(0xFF00FF00),
            Color(0xFF00FFFF),
            Color(0xFF0000FF),
            Color(0xFFFF00FF),
            Color(0xFFFF0000),
        )
    }
    val thumbColor = Color(CursorFxColorMath.hsvToArgb(hue, 1f, 1f))

    fun updateFromX(x: Float) {
        val fraction = (x / barWidth.coerceAtLeast(1)).coerceIn(0f, 1f)
        latestOnChange(fraction * 360f)
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .onSizeChanged { barWidth = it.width.coerceAtLeast(1) }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    updateFromX(offset.x)
                    latestOnCommit()
                }
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = { latestOnCommit() },
                    onDragCancel = { latestOnCommit() },
                ) { change, _ ->
                    change.consume()
                    updateFromX(change.position.x)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val trackHeight = 16.dp.toPx()
            val trackTop = (size.height - trackHeight) * 0.5f
            val r = trackHeight * 0.5f
            drawRoundRect(
                brush = Brush.horizontalGradient(spectrumColors),
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(r, r),
            )
            drawRoundRect(
                color = Color.Black.copy(alpha = 0.14f),
                topLeft = Offset(0f, trackTop),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(r, r),
                style = Stroke(width = 1.dp.toPx()),
            )
            val thumbRadius = 11.dp.toPx()
            val usableW = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
            val cx = thumbRadius + (hue.coerceIn(0f, 360f) / 360f) * usableW
            val cy = size.height * 0.5f
            drawCircle(color = thumbColor, radius = thumbRadius - 1.dp.toPx(), center = Offset(cx, cy))
            drawCircle(color = Color.White, radius = thumbRadius, center = Offset(cx, cy), style = Stroke(width = 2.5.dp.toPx()))
            drawCircle(color = Color.Black.copy(alpha = 0.35f), radius = thumbRadius + 1.2.dp.toPx(), center = Offset(cx, cy), style = Stroke(width = 1.dp.toPx()))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorSwatchRow(
    selectedArgb: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (argb in CURSORFX_COLOR_PALETTE) {
            val selected = argb == selectedArgb
            Box(
                modifier = Modifier
                    .size(if (selected) 32.dp else 28.dp)
                    .clip(CircleShape)
                    .background(Color(argb))
                    .border(
                        width = if (selected) 3.dp else 1.dp,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        shape = CircleShape,
                    )
                    .clickable { onSelect(argb) },
            )
        }
    }
}
