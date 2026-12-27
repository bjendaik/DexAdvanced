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
import androidx.compose.material3.Slider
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal val CURSORFX_COLOR_PALETTE: List<Int> = listOf(
    CursorClickHighlight.DEFAULT_LEFT_CLICK_COLOR,  // #38A7FF Sky Blue
    CursorClickHighlight.DEFAULT_RIGHT_CLICK_COLOR, // #FF5265 Coral Red
    0xFF39FF14.toInt(), // Neon Green
    0xFF00E5FF.toInt(), // Electric Cyan
    0xFFFF3D71.toInt(), // Neon Pink
    0xFFFFD600.toInt(), // Amber Yellow
    0xFFB388FF.toInt(), // Electric Violet
    0xFF2979FF.toInt(), // Cobalt Blue
    0xFFFF6D00.toInt(), // Bright Orange
    0xFFFFFFFF.toInt(), // Pure White
    0xFF111827.toInt(), // Deep Black
)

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

    // System Light/Dark adaptive preview surface & checkerboard (zero hardcoded dark lock!).
    val bgColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surfaceContainerLowest
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val gridColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surfaceContainerHigh
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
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
            style = MaterialTheme.typography.titleMedium,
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
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * Interactive live preview for motion effects AND Mouse Click Highlight:
 * - Adapts automatically to Samsung system Light/Dark theme.
 * - For [MotionEffectType.CLICK_HIGHLIGHT]: tapping the preview or pressing Left/Right test buttons
 *   triggers crisp click highlight ripples at the synced Samsung cursor size (idle when no ripple runs).
 * - For [MotionEffectType.NONE]: shows a clean quiet preview with zero background animation loop.
 * - For motion effects (Trail, Sparkles, Neon Glow, Rainbow, Bubbles, Highlight Ring): auto-orbits and tracks drag.
 */
@OptIn(ExperimentalLayoutApi::class)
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
    var clickPulseTrigger by remember { mutableIntStateOf(0) }

    val previewConfig = remember(config) { config.withSelectedType(config.type) }

    fun fireTestClick(button: CursorClickHighlight.ClickButton, pos: Offset? = null) {
        val w = boxSize.width.coerceAtLeast(1).toFloat()
        val h = boxSize.height.coerceAtLeast(1).toFloat()
        val cx = pos?.x ?: if (button == CursorClickHighlight.ClickButton.LEFT) w * 0.36f else w * 0.64f
        val cy = pos?.y ?: (h * 0.48f)
        val color = if (button == CursorClickHighlight.ClickButton.LEFT) {
            previewConfig.leftClickColorArgb
        } else {
            previewConfig.rightClickColorArgb
        }
        val radiusPx = CursorClickHighlight.rippleMaxRadiusPx(effectivePointerSizePx)
        val now = SystemClock.uptimeMillis()
        engine.emitClickHighlight(cx, cy, now, color, radiusPx)
        tickMs = now
        clickPulseTrigger++
    }

    LaunchedEffect(previewConfig.type, previewConfig.animationSpeed, previewConfig.targetFps, clickPulseTrigger) {
        when (previewConfig.type) {
            MotionEffectType.NONE -> {
                engine.reset()
                tickMs = SystemClock.uptimeMillis()
            }
            MotionEffectType.CLICK_HIGHLIGHT -> {
                while (engine.hasActiveClickRipples) {
                    val now = SystemClock.uptimeMillis()
                    engine.step(now, null, null, previewConfig, density)
                    tickMs = now
                    delay(16L)
                }
                tickMs = SystemClock.uptimeMillis()
            }
            else -> {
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
        }
    }

    val surfaceColor = if (systemDarkTheme) {
        MaterialTheme.colorScheme.surfaceContainerLowest
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    val hintText = when (previewConfig.type) {
        MotionEffectType.NONE -> stringResource(R.string.cfx_effect_none_preview_hint)
        MotionEffectType.CLICK_HIGHLIGHT -> stringResource(R.string.cfx_click_preview_hint)
        else -> stringResource(R.string.cfx_effect_preview_hint)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(144.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(surfaceColor)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(previewConfig.type, previewConfig.leftClickColorArgb, effectivePointerSizePx) {
                    if (previewConfig.type == MotionEffectType.CLICK_HIGHLIGHT) {
                        detectTapGestures { offset ->
                            fireTestClick(CursorClickHighlight.ClickButton.LEFT, offset)
                        }
                    } else if (previewConfig.type != MotionEffectType.NONE) {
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

        if (previewConfig.type == MotionEffectType.CLICK_HIGHLIGHT) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(onClick = { fireTestClick(CursorClickHighlight.ClickButton.LEFT) }) {
                    Box(
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(Color(previewConfig.leftClickColorArgb)),
                    )
                    Text(stringResource(R.string.cfx_btn_test_left_click))
                }
                OutlinedButton(onClick = { fireTestClick(CursorClickHighlight.ClickButton.RIGHT) }) {
                    Box(
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(Color(previewConfig.rightClickColorArgb)),
                    )
                    Text(stringResource(R.string.cfx_btn_test_right_click))
                }
            }
        }
    }
}

/**
 * Independent Left/Right Click Highlight Color control with quick palette swatches,
 * live HEX display, and full Color Picker dialog (RGB sliders + HEX entry).
 */
@Composable
fun ClickColorControlRow(
    label: String,
    selectedArgb: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    var showPicker by remember { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color(selectedArgb))
                        .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
                )
                Column {
                    Text(text = label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(selectedArgb),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            OutlinedButton(onClick = { showPicker = true }) {
                Text(stringResource(R.string.cfx_btn_pick_color))
            }
        }
        ColorSwatchRow(selectedArgb = selectedArgb, onSelect = onSelect)
    }

    if (showPicker) {
        HexColorPickerDialog(
            title = label,
            initialArgb = selectedArgb,
            onDismiss = { showPicker = false },
            onConfirm = { chosen ->
                showPicker = false
                onSelect(chosen)
            },
        )
    }
}

@Composable
fun HexColorPickerDialog(
    title: String,
    initialArgb: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var r by remember(initialArgb) { mutableFloatStateOf(((initialArgb shr 16) and 0xFF).toFloat()) }
    var g by remember(initialArgb) { mutableFloatStateOf(((initialArgb shr 8) and 0xFF).toFloat()) }
    var b by remember(initialArgb) { mutableFloatStateOf((initialArgb and 0xFF).toFloat()) }
    var hexInput by remember(initialArgb) {
        mutableStateOf(CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(initialArgb))
    }
    var hexError by remember { mutableStateOf(false) }

    fun currentArgb(): Int =
        (0xFF shl 24) or
            ((r.roundToInt().coerceIn(0, 255)) shl 16) or
            ((g.roundToInt().coerceIn(0, 255)) shl 8) or
            (b.roundToInt().coerceIn(0, 255))

    fun applyArgb(argb: Int) {
        r = ((argb shr 16) and 0xFF).toFloat()
        g = ((argb shr 8) and 0xFF).toFloat()
        b = (argb and 0xFF).toFloat()
        hexInput = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(argb)
        hexError = false
    }

    val liveArgb = currentArgb()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(liveArgb))
                            .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
                    )
                    OutlinedTextField(
                        value = hexInput,
                        onValueChange = { raw ->
                            hexInput = raw
                            val parsed = CursorClickHighlight.ClickHighlightColorUtil.parseHexColorArgb(raw)
                            if (parsed != null) {
                                r = ((parsed shr 16) and 0xFF).toFloat()
                                g = ((parsed shr 8) and 0xFF).toFloat()
                                b = (parsed and 0xFF).toFloat()
                                hexError = false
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
                        modifier = Modifier.weight(1f),
                    )
                }

                ColorSwatchRow(selectedArgb = liveArgb, onSelect = { applyArgb(it) })

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("R: ${r.roundToInt()}", style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = r,
                        onValueChange = {
                            r = it
                            hexInput = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(currentArgb())
                            hexError = false
                        },
                        valueRange = 0f..255f,
                    )
                    Text("G: ${g.roundToInt()}", style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = g,
                        onValueChange = {
                            g = it
                            hexInput = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(currentArgb())
                            hexError = false
                        },
                        valueRange = 0f..255f,
                    )
                    Text("B: ${b.roundToInt()}", style = MaterialTheme.typography.labelSmall)
                    Slider(
                        value = b,
                        onValueChange = {
                            b = it
                            hexInput = CursorClickHighlight.ClickHighlightColorUtil.formatHexRgb(currentArgb())
                            hexError = false
                        },
                        valueRange = 0f..255f,
                    )
                }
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
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cfx_btn_cancel))
            }
        },
    )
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
