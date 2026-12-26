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
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
 * Interactive live cursor preview with:
 * - Dark / Light background toggle
 * - Live `.ani` animation stepping (when an `.ani` asset is active)
 * - Direct touch/mouse drag & tap hotspot positioning right on the cursor preview
 */
@Composable
fun InteractiveCursorPreviewCard(
    context: Context,
    appearance: CursorAppearanceConfig,
    onHotspotChanged: (Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    var darkBg by remember { mutableStateOf(true) }
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }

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

    // Step ANI animation live in preview.
    var aniStepPos by remember(loadedAni) { mutableIntStateOf(0) }
    LaunchedEffect(loadedAni, appearance.aniPlaybackMode, appearance.aniStaticFrameIndex) {
        if (loadedAni == null || loadedAni.frames.size <= 1) return@LaunchedEffect
        if (appearance.aniPlaybackMode == AniPlaybackMode.STATIC_FRAME) {
            aniStepPos = appearance.aniStaticFrameIndex.coerceIn(0, loadedAni.frames.lastIndex)
            return@LaunchedEffect
        }
        while (true) {
            val stepDuration = loadedAni.stepDurationsMs.getOrElse(aniStepPos) { 100L }
            delay(stepDuration)
            aniStepPos = (aniStepPos + 1) % loadedAni.stepFrameIndices.size
        }
    }

    val sourceFrame: Bitmap? = when {
        loadedAni != null -> {
            val frameIdx = if (appearance.aniPlaybackMode == AniPlaybackMode.STATIC_FRAME) {
                appearance.aniStaticFrameIndex.coerceIn(0, loadedAni.frames.lastIndex)
            } else {
                loadedAni.stepFrameIndices.getOrElse(aniStepPos) { 0 }.coerceIn(0, loadedAni.frames.lastIndex)
            }
            loadedAni.frames[frameIdx].bitmap
        }
        else -> loadedStatic
    }

    val rendered = remember(appearance, sourceFrame) {
        CursorBitmapFactory.renderCursor(appearance, sourceFrame)
    }
    val imageBitmap = remember(rendered) { rendered.bitmap.asImageBitmap() }
    DisposableEffect(rendered) {
        onDispose { if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle() }
    }

    val bgColor = if (darkBg) Color(0xFF12161E) else Color(0xFFF1F5F9)
    val gridColor = if (darkBg) Color(0xFF1E2430) else Color(0xFFE2E8F0)

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.cfx_preview_heading),
                style = MaterialTheme.typography.titleMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = darkBg,
                    onClick = { darkBg = true },
                    label = { Text(stringResource(R.string.cfx_preview_dark)) },
                )
                FilterChip(
                    selected = !darkBg,
                    onClick = { darkBg = false },
                    label = { Text(stringResource(R.string.cfx_preview_light)) },
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(bgColor)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(appearance.rotationDegrees) {
                    detectTapGestures { offset ->
                        if (boxSize.width > 0 && boxSize.height > 0) {
                            val nx = (offset.x / boxSize.width.toFloat()).coerceIn(0f, 1f)
                            val ny = (offset.y / boxSize.height.toFloat()).coerceIn(0f, 1f)
                            onHotspotChanged(nx, ny)
                        }
                    }
                }
                .pointerInput(appearance.rotationDegrees) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        if (boxSize.width > 0 && boxSize.height > 0) {
                            val nx = (change.position.x / boxSize.width.toFloat()).coerceIn(0f, 1f)
                            val ny = (change.position.y / boxSize.height.toFloat()).coerceIn(0f, 1f)
                            onHotspotChanged(nx, ny)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Subtle checkerboard background so alpha transparency is clearly visible.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cell = 16.dp.toPx()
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

            Image(
                bitmap = imageBitmap,
                contentDescription = stringResource(R.string.cfx_preview_cd),
                filterQuality = FilterQuality.None,
                modifier = Modifier.fillMaxSize(),
            )

            // Live draggable hotspot crosshair indicator.
            Canvas(modifier = Modifier.fillMaxSize()) {
                val hx = (rendered.hotspotX / (rendered.bitmap.width - 1).coerceAtLeast(1)) * size.width
                val hy = (rendered.hotspotY / (rendered.bitmap.height - 1).coerceAtLeast(1)) * size.height
                drawLine(Color(0xFFFF1744), Offset(hx - 14f, hy), Offset(hx + 14f, hy), strokeWidth = 2.5f)
                drawLine(Color(0xFFFF1744), Offset(hx, hy - 14f), Offset(hx, hy + 14f), strokeWidth = 2.5f)
                drawCircle(Color.White, radius = 5f, center = Offset(hx, hy))
                drawCircle(Color(0xFFFF1744), radius = 3f, center = Offset(hx, hy))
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
 * Interactive live preview for motion effects (Trail, Sparkles, Neon Glow, Rainbow, Bubbles, Highlight Ring).
 * Auto-orbits smoothly and also tracks direct finger/mouse drag inside the preview box!
 */
@Composable
fun InteractiveEffectPreviewBox(
    config: MotionEffectConfig,
    modifier: Modifier = Modifier,
) {
    val engine = remember { MotionEffectEngine() }
    val density = LocalDensity.current.density
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var pointerOverride by remember { mutableStateOf<Offset?>(null) }
    var tickMs by remember { mutableLongStateOf(SystemClock.uptimeMillis()) }

    LaunchedEffect(config) {
        val previewConfig = config.copy(enabled = config.type != MotionEffectType.NONE)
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

    val previewConfig = config.copy(enabled = config.type != MotionEffectType.NONE)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(156.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF0E131A))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp))
            .onSizeChanged { boxSize = it }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { offset -> pointerOverride = offset },
                    onDragEnd = { pointerOverride = null },
                    onDragCancel = { pointerOverride = null },
                ) { change, _ ->
                    change.consume()
                    pointerOverride = change.position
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
            text = stringResource(R.string.cfx_effect_preview_hint),
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFFB0BEC5),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp),
        )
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
