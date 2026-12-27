package com.dexadvanced.cursorfx

/**
 * Pure JVM-testable state machine for **Auto System Region Native Fallback** (DEV.4 Bug B).
 *
 * Why this exists:
 * - Even with `fitInsetsTypes = 0` and full-display bounds (`maximumWindowMetrics`), Samsung DeX's
 *   system taskbar window can sit at a higher WindowManager Z-order than `TYPE_APPLICATION_OVERLAY`.
 * - Rather than letting the cursor vanish underneath the taskbar or using privileged/root hacks,
 *   this policy dynamically reads live system bar / navigation bar / tappable insets (supporting
 *   auto-hide taskbar with zero hardcoded heights) and transitions native cursor visibility ONLY
 *   when crossing the region boundary.
 *
 * Guarantees:
 * - Zero per-frame Binder calls: `binderHideChange` is non-null ONLY on actual state transitions.
 * - Boundary hysteresis (`4px`) prevents flicker or double-cursor oscillation at the taskbar edge.
 * - Immediately reveals native cursor if cursor leaves the overlay's display bounds (e.g., moves to
 *   the phone screen) so `forceHideCursor(true)` never hides the cursor on an uncovered display.
 */
class TaskbarRegionFallbackPolicy(
    private val hysteresisPx: Float = DEFAULT_HYSTERESIS_PX,
) {
    enum class RegionState(val key: String) {
        OVERLAY_ACTIVE("overlay_active"),
        TASKBAR_NATIVE_FALLBACK("taskbar_native_fallback"),
        OUTSIDE_DISPLAY_FALLBACK("outside_display_fallback"),
        FULL_SCREEN_NO_INSET("full_screen_no_inset"),
    }

    data class RectFSimple(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
    ) {
        val isEmpty: Boolean get() = right <= left || bottom <= top
        val width: Float get() = (right - left).coerceAtLeast(0f)
        val height: Float get() = (bottom - top).coerceAtLeast(0f)

        fun contains(x: Float, y: Float, margin: Float = 0f): Boolean {
            if (isEmpty) return false
            return x >= (left - margin) && x <= (right + margin) &&
                y >= (top - margin) && y <= (bottom + margin)
        }

        fun formatCompact(): String = if (isEmpty) "none" else "[${left.toInt()},${top.toInt()}-${right.toInt()},${bottom.toInt()}]"
    }

    data class Decision(
        val regionState: RegionState,
        val drawOverlayHead: Boolean,
        val desiredNativeHidden: Boolean,
        val binderHideChange: Boolean?, // Non-null ONLY on transition!
        val activeTaskbarRect: RectFSimple,
    )

    private var currentState: RegionState = RegionState.OVERLAY_ACTIVE
    private var nativeHiddenConfirmed: Boolean = true

    fun reset(nativeInitiallyHidden: Boolean = true) {
        currentState = RegionState.OVERLAY_ACTIVE
        nativeHiddenConfirmed = nativeInitiallyHidden
    }

    fun currentRegionState(): RegionState = currentState

    fun isNativeCurrentlyHidden(): Boolean = nativeHiddenConfirmed

    /**
     * Dynamically computes the obstructed bottom/side taskbar region in display logical pixels
     * from live `WindowInsets` and overlay vs display bounds. Zero hardcoded taskbar height.
     */
    fun computeObstructedRegions(geometry: CursorCoordinateMapper.DisplayGeometry): List<RectFSimple> {
        val w = geometry.logicalWidth.coerceAtLeast(1).toFloat()
        val h = geometry.logicalHeight.coerceAtLeast(1).toFloat()
        val out = ArrayList<RectFSimple>(4)

        // Bottom bar (typical Samsung DeX taskbar): max of navBar, tappable, or un-covered overlay bottom gap.
        val overlayBottomGap = (geometry.logicalHeight - (geometry.overlayOriginY + geometry.overlayHeight)).coerceAtLeast(0)
        val bottomInset = maxOf(
            geometry.navBarInsets.bottom,
            geometry.tappableInsets.bottom,
            overlayBottomGap,
        )
        if (bottomInset > 0) {
            out.add(RectFSimple(0f, (h - bottomInset).coerceAtLeast(0f), w, h))
        }

        // Left / right navigation/taskbar bars (rotated display or side dock)
        val overlayLeftGap = geometry.overlayOriginX.coerceAtLeast(0)
        val leftInset = maxOf(geometry.navBarInsets.left, geometry.tappableInsets.left, overlayLeftGap)
        if (leftInset > 0) {
            out.add(RectFSimple(0f, 0f, leftInset.coerceAtMost(geometry.logicalWidth).toFloat(), h))
        }

        val overlayRightGap = (geometry.logicalWidth - (geometry.overlayOriginX + geometry.overlayWidth)).coerceAtLeast(0)
        val rightInset = maxOf(geometry.navBarInsets.right, geometry.tappableInsets.right, overlayRightGap)
        if (rightInset > 0) {
            out.add(RectFSimple((w - rightInset).coerceAtLeast(0f), 0f, w, h))
        }

        // Top uncovered gap if overlay window starts below y=0
        if (geometry.overlayOriginY > 0) {
            out.add(RectFSimple(0f, 0f, w, geometry.overlayOriginY.toFloat()))
        }

        return out
    }

    /** Primary taskbar rect (bottom bar if present, else first obstructed rect, else empty). */
    fun primaryTaskbarRect(geometry: CursorCoordinateMapper.DisplayGeometry): RectFSimple {
        val regions = computeObstructedRegions(geometry)
        return regions.firstOrNull() ?: EMPTY_RECT
    }

    /**
     * Evaluates the cursor's mapped display position and returns whether to draw the overlay head
     * and whether a **transition-only** `forceHideCursor` Binder call is required.
     */
    fun evaluate(
        displayX: Float,
        displayY: Float,
        inDisplayBounds: Boolean,
        geometry: CursorCoordinateMapper.DisplayGeometry,
        autoFallbackEnabled: Boolean,
        rendererHealthy: Boolean,
    ): Decision {
        val regions = computeObstructedRegions(geometry)
        val primaryRect = regions.firstOrNull() ?: EMPTY_RECT

        // 1. Out-of-display safety: NEVER hide native cursor if pointer moved off the DeX display
        // (e.g. onto the phone screen when overlay only covers DeX).
        if (!inDisplayBounds) {
            return transitionTo(
                nextState = RegionState.OUTSIDE_DISPLAY_FALLBACK,
                drawHead = false,
                desiredHidden = false,
                primaryRect = primaryRect,
            )
        }

        // 2. If user disabled Auto System Region Fallback, stay in pure Full Overlay while healthy.
        if (!autoFallbackEnabled) {
            val next = if (regions.isEmpty()) RegionState.FULL_SCREEN_NO_INSET else RegionState.OVERLAY_ACTIVE
            return transitionTo(
                nextState = next,
                drawHead = true,
                desiredHidden = rendererHealthy,
                primaryRect = primaryRect,
            )
        }

        // 3. Auto-hide taskbar hidden (zero obstructed regions) -> full display overlay!
        if (regions.isEmpty()) {
            return transitionTo(
                nextState = RegionState.FULL_SCREEN_NO_INSET,
                drawHead = rendererHealthy,
                desiredHidden = rendererHealthy,
                primaryRect = EMPTY_RECT,
            )
        }

        // 4. Hysteresis check against obstructed taskbar regions:
        //    - When currently in OVERLAY_ACTIVE: enter fallback as soon as cursor enters rect (margin = 0).
        //    - When currently in TASKBAR_NATIVE_FALLBACK: stay in fallback until cursor exits rect by >= hysteresisPx.
        val inTaskbar = if (currentState == RegionState.TASKBAR_NATIVE_FALLBACK) {
            regions.any { it.contains(displayX, displayY, margin = hysteresisPx) }
        } else {
            regions.any { it.contains(displayX, displayY, margin = 0f) }
        }

        if (inTaskbar) {
            return transitionTo(
                nextState = RegionState.TASKBAR_NATIVE_FALLBACK,
                drawHead = false,
                desiredHidden = false,
                primaryRect = primaryRect,
            )
        }

        // 5. Leaving taskbar back into guaranteed overlay area: ONLY re-hide native cursor if renderer is healthy!
        return if (rendererHealthy) {
            transitionTo(
                nextState = RegionState.OVERLAY_ACTIVE,
                drawHead = true,
                desiredHidden = true,
                primaryRect = primaryRect,
            )
        } else {
            transitionTo(
                nextState = RegionState.TASKBAR_NATIVE_FALLBACK,
                drawHead = false,
                desiredHidden = false,
                primaryRect = primaryRect,
            )
        }
    }

    /** Records whether the Binder transition succeeded so retries occur only if needed. */
    fun commitBinderHideState(hiddenNow: Boolean) {
        nativeHiddenConfirmed = hiddenNow
    }

    private fun transitionTo(
        nextState: RegionState,
        drawHead: Boolean,
        desiredHidden: Boolean,
        primaryRect: RectFSimple,
    ): Decision {
        currentState = nextState
        val binderChange = if (desiredHidden != nativeHiddenConfirmed) desiredHidden else null
        return Decision(
            regionState = nextState,
            drawOverlayHead = drawHead,
            desiredNativeHidden = desiredHidden,
            binderHideChange = binderChange,
            activeTaskbarRect = primaryRect,
        )
    }

    companion object {
        const val DEFAULT_HYSTERESIS_PX = 4f
        val EMPTY_RECT = RectFSimple(0f, 0f, 0f, 0f)
    }
}

/**
 * Minimal DEV.11 Rework helper projecting live Samsung `DisplayTopology` shared edges into
 * display-local [TaskbarRegionFallbackPolicy.RectFSimple] strips so [HybridCursorStateMachine]
 * reuses DEV.10's proven Taskbar Native Fallback when the cursor approaches a multi-monitor seam.
 *
 * Pure JVM-testable, zero hardcoded display IDs, resolutions, or directions, read-only topology.
 */
object DisplayTopologyEdgeRegions {
    const val EDGE_TOUCH_TOLERANCE_DP = 4f
    const val EDGE_TRIGGER_STRIP_DP = 18f
    const val MIN_STRIP_PX = 16f
    const val MAX_STRIP_PX = 48f

    data class TopologyTile(
        val displayId: Int,
        val xDp: Float,
        val yDp: Float,
        val widthDp: Float,
        val heightDp: Float,
    ) {
        val rightDp: Float get() = xDp + widthDp
        val bottomDp: Float get() = yDp + heightDp
    }

    data class TopologyEdgesResult(
        val totalDisplaysInTopology: Int = 0,
        val edgeRects: List<TaskbarRegionFallbackPolicy.RectFSimple> = emptyList(),
    ) {
        val isMultiDisplay: Boolean get() = totalDisplaysInTopology >= 2
    }

    fun encodeTiles(tiles: List<TopologyTile>): String {
        if (tiles.isEmpty()) return ""
        return tiles.joinToString(";") { t ->
            String.format(java.util.Locale.US, "%d,%.2f,%.2f,%.2f,%.2f", t.displayId, t.xDp, t.yDp, t.widthDp, t.heightDp)
        }
    }

    fun decodeTiles(raw: String?): List<TopologyTile> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<TopologyTile>(4)
        for (token in raw.split(';')) {
            if (token.isBlank()) continue
            val p = token.split(',')
            if (p.size < 5) continue
            val id = p[0].trim().toIntOrNull() ?: continue
            val x = p[1].trim().toFloatOrNull() ?: continue
            val y = p[2].trim().toFloatOrNull() ?: continue
            val w = p[3].trim().toFloatOrNull() ?: continue
            val h = p[4].trim().toFloatOrNull() ?: continue
            if (id >= 0 && w > 0f && h > 0f && x.isFinite() && y.isFinite() && w.isFinite() && h.isFinite()) {
                out.add(TopologyTile(id, x, y, w, h))
            }
        }
        return out
    }

    /**
     * Computes display-local pixel rects along ONLY the edges where [targetDisplayId] adjoins
     * another display in [tiles]. Returns empty list when fewer than 2 displays exist in topology.
     */
    fun computeSharedEdgeRects(
        tiles: List<TopologyTile>,
        targetDisplayId: Int,
        geometry: CursorCoordinateMapper.DisplayGeometry,
        stripDp: Float = EDGE_TRIGGER_STRIP_DP,
        touchToleranceDp: Float = EDGE_TOUCH_TOLERANCE_DP,
    ): TopologyEdgesResult {
        if (tiles.size < 2) {
            return TopologyEdgesResult(totalDisplaysInTopology = tiles.size, edgeRects = emptyList())
        }
        val self = tiles.firstOrNull { it.displayId == targetDisplayId }
            ?: return TopologyEdgesResult(totalDisplaysInTopology = tiles.size, edgeRects = emptyList())
        val logW = geometry.logicalWidth.coerceAtLeast(1).toFloat()
        val logH = geometry.logicalHeight.coerceAtLeast(1).toFloat()
        val pxPerDpX = logW / self.widthDp.coerceAtLeast(1f)
        val pxPerDpY = logH / self.heightDp.coerceAtLeast(1f)
        val stripW = (stripDp * pxPerDpX).coerceIn(MIN_STRIP_PX, MAX_STRIP_PX.coerceAtMost(logW * 0.25f))
        val stripH = (stripDp * pxPerDpY).coerceIn(MIN_STRIP_PX, MAX_STRIP_PX.coerceAtMost(logH * 0.25f))

        val rects = ArrayList<TaskbarRegionFallbackPolicy.RectFSimple>(4)
        for (other in tiles) {
            if (other.displayId == targetDisplayId) continue

            // Vertical overlap -> RIGHT or LEFT shared edge
            val ovYStart = maxOf(self.yDp, other.yDp)
            val ovYEnd = minOf(self.bottomDp, other.bottomDp)
            if (ovYEnd > ovYStart) {
                val topPx = ((ovYStart - self.yDp) * pxPerDpY).coerceIn(0f, logH)
                val botPx = ((ovYEnd - self.yDp) * pxPerDpY).coerceIn(0f, logH)
                if (botPx > topPx) {
                    if (kotlin.math.abs(self.rightDp - other.xDp) <= touchToleranceDp) {
                        rects.add(TaskbarRegionFallbackPolicy.RectFSimple(logW - stripW, topPx, logW, botPx))
                    }
                    if (kotlin.math.abs(self.xDp - other.rightDp) <= touchToleranceDp) {
                        rects.add(TaskbarRegionFallbackPolicy.RectFSimple(0f, topPx, stripW, botPx))
                    }
                }
            }

            // Horizontal overlap -> BOTTOM or TOP shared edge
            val ovXStart = maxOf(self.xDp, other.xDp)
            val ovXEnd = minOf(self.rightDp, other.rightDp)
            if (ovXEnd > ovXStart) {
                val leftPx = ((ovXStart - self.xDp) * pxPerDpX).coerceIn(0f, logW)
                val rightPx = ((ovXEnd - self.xDp) * pxPerDpX).coerceIn(0f, logW)
                if (rightPx > leftPx) {
                    if (kotlin.math.abs(self.bottomDp - other.yDp) <= touchToleranceDp) {
                        rects.add(TaskbarRegionFallbackPolicy.RectFSimple(leftPx, logH - stripH, rightPx, logH))
                    }
                    if (kotlin.math.abs(self.yDp - other.bottomDp) <= touchToleranceDp) {
                        rects.add(TaskbarRegionFallbackPolicy.RectFSimple(leftPx, 0f, rightPx, stripH))
                    }
                }
            }
        }
        return TopologyEdgesResult(totalDisplaysInTopology = tiles.size, edgeRects = rects)
    }
}
