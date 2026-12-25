package com.dexadvanced.multimonitor

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex

private data class ScreenTile(val geometry: PointerLayout.Tile, val name: String, val type: Int, val editable: Boolean)
private data class DraggedTile(val id: Int, val offset: Offset, val released: Boolean = false)

@Composable
internal fun PointerLayoutPanel(
    layout: Bundle,
    enabled: Boolean,
    onApply: (String, Int, Float, Float) -> Unit,
) {
    val revision = layout.getString("revision").orEmpty()
    val primaryDisplayId = layout.getInt("primaryDisplayId", -1)
    val sizeChanged = layout.getBoolean("sizeChanged")
    val excluded = layout.getIntegerArrayList("excluded").orEmpty()
    val tiles = remember(revision) {
        layout.rows("tiles").map { row ->
            ScreenTile(
                PointerLayout.Tile(row.getInt("id"), row.getFloat("x"), row.getFloat("y"),
                    row.getFloat("width"), row.getFloat("height")),
                row.getString("name").orEmpty(), row.getInt("type"), row.getBoolean("editable")
            )
        }
    }
    val apply by rememberUpdatedState(onApply)
    var drag by remember(revision) { mutableStateOf<DraggedTile?>(null) }

    LaunchedEffect(enabled) {
        if (enabled && drag?.released == true) drag = null
    }

    Text(stringResource(if (tiles.size >= 2) R.string.mm_arrange_drag else R.string.mm_arrange_waiting))
    if (tiles.any { !it.editable }) Text(stringResource(R.string.mm_arrange_fixed_tiles), style = MaterialTheme.typography.bodySmall)
    if (excluded.isNotEmpty()) {
        Text(stringResource(R.string.mm_arrange_excluded, excluded.joinToString { "#$it" }),
            style = MaterialTheme.typography.bodySmall)
    }

    if (tiles.isNotEmpty()) {
        val left = tiles.minOf { it.geometry.x() }
        val top = tiles.minOf { it.geometry.y() }
        val width = tiles.maxOf { it.geometry.right() } - left
        val height = tiles.maxOf { it.geometry.bottom() } - top
        val xPadding = tiles.maxOf { it.geometry.width() } * .52f
        val yPadding = tiles.maxOf { it.geometry.height() } * .52f
        val colors = MaterialTheme.colorScheme
        BoxWithConstraints(
            Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(14.dp))
                .padding(8.dp),
            contentAlignment = Alignment.Center
        ) {
            val boardWidth = width + 2 * xPadding
            val boardHeight = height + 2 * yPadding
            val maxBoardHeight = if (tiles.size == 1) 180f else if (tiles.size >= 3) 320f else 300f
            val scale = if (maxWidth.value > 0f && boardWidth > 0f && boardHeight > 0f) {
                minOf(maxWidth.value / boardWidth, maxBoardHeight / boardHeight)
            } else 0f
            val pxPerUnit = with(LocalDensity.current) { scale.dp.toPx() }
            val originX = left - xPadding
            val originY = top - yPadding

            if (scale > 0f && scale.isFinite()) {
                Box(Modifier.size((boardWidth * scale).dp, (boardHeight * scale).dp).clipToBounds()) {
                    for (tile in tiles) {
                        val box = tile.geometry
                        val moving = drag?.takeIf { it.id == box.id() }
                        val dx = moving?.offset?.x ?: 0f
                        val dy = moving?.offset?.y ?: 0f
                        val background = when {
                            moving != null -> colors.primary
                            !tile.editable -> colors.surface
                            else -> colors.primaryContainer
                        }
                        val foreground = when {
                            moving != null -> colors.onPrimary
                            !tile.editable -> colors.onSurfaceVariant
                            else -> colors.onPrimaryContainer
                        }
                        DisplayTile(
                            tile,
                            isPrimary = box.id() == primaryDisplayId,
                            Modifier.offset(((box.x() - originX + dx) * scale).dp, ((box.y() - originY + dy) * scale).dp)
                                .size((box.width() * scale).dp, (box.height() * scale).dp)
                                .zIndex(if (moving == null) 0f else 1f),
                            background,
                            foreground,
                        )
                    }
                    if (enabled && tiles.size >= 2 && pxPerUnit > 0f) for (tile in tiles.filter { it.editable }) {
                        val box = tile.geometry
                        // Keep the hit area fixed while its preview moves so drag deltas stay in one coordinate space.
                        Box(Modifier.offset(((box.x() - originX) * scale).dp, ((box.y() - originY) * scale).dp)
                            .size((box.width() * scale).dp, (box.height() * scale).dp).zIndex(2f)
                            .pointerInput(revision, box.id(), pxPerUnit) {
                                detectDragGestures(
                                    onDragStart = { drag = DraggedTile(box.id(), Offset.Zero) },
                                    onDragCancel = { if (drag?.id == box.id()) drag = null },
                                    onDragEnd = {
                                        drag?.takeIf { it.id == box.id() }?.let { position ->
                                            if (position.offset.getDistance() < 1f) {
                                                drag = null
                                            } else {
                                                drag = position.copy(released = true)
                                                apply(revision, box.id(), box.x() + position.offset.x, box.y() + position.offset.y)
                                            }
                                        }
                                    },
                                    onDrag = { change, delta ->
                                        change.consume()
                                        drag?.takeIf { it.id == box.id() }?.let { position ->
                                            drag = position.copy(offset = position.offset + delta / pxPerUnit)
                                        }
                                    }
                                )
                            })
                    }
                }
            }
        }
    }
    if (sizeChanged) Text(stringResource(R.string.mm_arrange_size_changed), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun DisplayTile(
    tile: ScreenTile,
    isPrimary: Boolean,
    modifier: Modifier,
    background: Color,
    foreground: Color,
) {
    val shape = RoundedCornerShape(6.dp)
    val label = when (tile.type) {
        1 -> R.string.mm_phone
        MiracastPlatform.TYPE_WIRED -> R.string.mm_wired
        MiracastPlatform.TYPE_WIFI -> R.string.mm_wireless
        else -> R.string.mm_arrange_other
    }
    Box(
        modifier.background(background, shape)
            .border(if (isPrimary) 2.dp else 1.dp, foreground.copy(alpha = if (isPrimary) .85f else .45f), shape)
            .padding(3.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(tile.name.ifEmpty { stringResource(label) }, color = foreground,
                style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("#" + tile.geometry.id(), color = foreground, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
