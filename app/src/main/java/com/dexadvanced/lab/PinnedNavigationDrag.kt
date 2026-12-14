package com.dexadvanced.lab

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
internal fun rememberPinnedNavigationDrag(
    vertical: Boolean,
    onMove: (String, String) -> Unit,
): PinnedNavigationDrag {
    val latestMove by rememberUpdatedState(onMove)
    return remember(vertical) { PinnedNavigationDrag(vertical) { id, target -> latestMove(id, target) } }
}

internal class PinnedNavigationDrag(
    private val vertical: Boolean,
    private val onMove: (String, String) -> Unit,
) {
    private val items = mutableMapOf<String, LayoutCoordinates>()
    private var pointer = Offset.Zero
    private var lastMovedFrom: Float? = null
    var draggedId by mutableStateOf<String?>(null)
        private set

    fun itemModifier(item: NavDestination): Modifier {
        if (item.feature == null && item.activitySpec == null) return Modifier
        val id = item.id
        return Modifier
            .alpha(if (draggedId == id) 0.65f else 1f)
            .onGloballyPositioned { items[id] = it }
            .pointerInput(this, id) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { start ->
                        items[id]?.takeIf { it.isAttached }?.let {
                            pointer = it.localToRoot(start)
                            lastMovedFrom = null
                            draggedId = id
                        }
                    },
                    onDragCancel = { if (draggedId == id) draggedId = null },
                    onDragEnd = { if (draggedId == id) draggedId = null },
                ) { change, delta ->
                    if (draggedId == id) {
                        change.consume()
                        pointer += delta
                        moveAtPointer(id)
                    }
                }
            }
    }

    @Composable
    fun scrollModifier(scroll: ScrollableState): Modifier {
        var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        val edge = with(LocalDensity.current) { 40.dp.toPx() }
        val step = with(LocalDensity.current) { 8.dp.toPx() }
        val id = draggedId
        LaunchedEffect(id, scroll, edge, step, rtl) {
            if (id == null) return@LaunchedEffect
            while (draggedId == id) {
                withFrameNanos {}
                val bounds = viewport?.takeIf { it.isAttached }?.boundsInRoot() ?: continue
                val start = if (vertical) bounds.top else bounds.left
                val end = if (vertical) bounds.bottom else bounds.right
                val position = axis(pointer)
                val pressure = when {
                    position < start + edge -> (position - start - edge) / edge
                    position > end - edge -> (position - end + edge) / edge
                    else -> 0f
                }.coerceIn(-1f, 1f)
                val delta = step * if (!vertical && rtl) -pressure else pressure
                if (delta != 0f && scroll.scrollBy(delta) != 0f) moveAtPointer(id)
            }
        }
        return Modifier.onGloballyPositioned { viewport = it }
    }

    private fun moveAtPointer(id: String) {
        val center = itemCenter(items[id]) ?: return
        // Let layout place the moved item before evaluating a second target.
        if (center == lastMovedFrom) return
        val target = items.entries.mapNotNull { (key, coords) -> itemCenter(coords)?.let { key to it } }
            .minByOrNull { (_, coordinate) -> abs(coordinate - axis(pointer)) }?.first
        if (target != null && target != id) {
            lastMovedFrom = center
            onMove(id, target)
        }
    }

    private fun itemCenter(coords: LayoutCoordinates?): Float? {
        if (coords == null || !coords.isAttached || coords.boundsInRoot().isEmpty) return null
        return axis(coords.localToRoot(Offset(coords.size.width / 2f, coords.size.height / 2f)))
    }

    private fun axis(offset: Offset): Float = if (vertical) offset.y else offset.x
}
