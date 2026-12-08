package com.dexadvanced.multimonitor

import android.os.Bundle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun PointerLayoutPanel(
    layout: Bundle,
    wired: Bundle,
    wireless: Bundle,
    enabled: Boolean,
    onApply: (String, Float) -> Unit,
) {
    val currentSide = layout.getString("side")
    val currentAlignment = layout.getFloat("alignment", .5f)
    val wiredKey = wired.getString("uniqueId")
    val wifiKey = wireless.getString("uniqueId")
    var side by rememberSaveable(wiredKey, wifiKey, currentSide, currentAlignment) {
        mutableStateOf(currentSide ?: "right")
    }
    var alignment by rememberSaveable(wiredKey, wifiKey, currentSide, currentAlignment) {
        mutableStateOf(currentAlignment)
    }
    val wiredTile = PointerLayout.Tile(wired.getInt("id"), 0f, 0f,
        layout.getFloat("wiredWidth"), layout.getFloat("wiredHeight"))
    val wifiTile = PointerLayout.Tile(wireless.getInt("id"), 0f, 0f,
        layout.getFloat("wirelessWidth"), layout.getFloat("wirelessHeight"))
    val preview = PointerLayout.place(wiredTile, wifiTile, side, alignment)
    val sizeChanged = layout.getBoolean("sizeChanged")
    val dirty = sizeChanged || currentSide != side || abs(currentAlignment - alignment) > .001f

    Text(stringResource(R.string.mm_arrangement), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.mm_arrange_description))
    LayoutPreview(wiredTile, preview,
        wired.getString("name").orEmpty(), wireless.getString("name").orEmpty())
    Text(stringResource(
        if (dirty) R.string.mm_arrange_preview else R.string.mm_arrange_applied
    ), style = MaterialTheme.typography.bodySmall)
    if (sizeChanged) Text(stringResource(R.string.mm_arrange_size_changed))
    Column {
        listOf(
            listOf("left" to R.string.mm_left, "right" to R.string.mm_right),
            listOf("top" to R.string.mm_above, "bottom" to R.string.mm_below)
        ).forEach { edges ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                edges.forEach { (edge, label) ->
                    FilterChip(
                        selected = side == edge,
                        onClick = {
                            side = edge
                            alignment = .5f
                        },
                        enabled = enabled,
                        label = { Text(stringResource(label)) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
    Text(stringResource(if (side == "left" || side == "right") R.string.mm_align_vertical else R.string.mm_align_horizontal))
    Slider(value = alignment, onValueChange = { alignment = it }, enabled = enabled)
    Button(onClick = { onApply(side, alignment) }, enabled = enabled) {
        Text(stringResource(if (dirty) R.string.mm_arrange_apply else R.string.mm_arrange_refresh))
    }
}

@Composable
private fun LayoutPreview(wired: PointerLayout.Tile, wifi: PointerLayout.Tile, wiredName: String, wifiName: String) {
    val left = minOf(wired.x(), wifi.x())
    val top = minOf(wired.y(), wifi.y())
    val width = maxOf(wired.right(), wifi.right()) - left
    val height = maxOf(wired.bottom(), wifi.bottom()) - top
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(14.dp)).padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        val scale = minOf(maxWidth.value / width, 170f / height)
        Box(Modifier.size((width * scale).dp, (height * scale).dp)) {
            DisplayTile(wired, left, top, scale, stringResource(R.string.mm_wired), wiredName,
                colors.secondaryContainer, colors.onSecondaryContainer)
            DisplayTile(wifi, left, top, scale, stringResource(R.string.mm_wireless), wifiName,
                colors.primaryContainer, colors.onPrimaryContainer)
        }
    }
}

@Composable
private fun DisplayTile(tile: PointerLayout.Tile, left: Float, top: Float, scale: Float,
                        label: String, name: String, background: Color, foreground: Color) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        Modifier.offset(((tile.x() - left) * scale).dp, ((tile.y() - top) * scale).dp)
            .size((tile.width() * scale).dp, (tile.height() * scale).dp)
            .background(background, shape)
            .border(1.dp, foreground.copy(alpha = .4f), shape)
            .padding(3.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = foreground, style = MaterialTheme.typography.labelMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(name, color = foreground, style = MaterialTheme.typography.labelSmall,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
