package com.dexadvanced.gamemapper

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure responsive layout calculator for the unified top Mapping Editor toolbar,
 * downward Add Control menu, hint banner, and floating Inspector card.
 *
 * Design guarantees:
 * - Zero hardcoded screen resolutions or Samsung DeX taskbar heights.
 * - Uses actual viewport dimensions and runtime system insets.
 * - Guarantees zero overlap between top toolbar, downward Add menu, and Inspector card.
 * - Adapts seamlessly between single-row (wide DeX) and two-row (narrow/phone) toolbars without clipping.
 */
object EditorLayoutGeometry {
    const val SINGLE_ROW_MIN_WIDTH_DP = 560f
    const val ADD_MENU_SINGLE_ROW_MIN_WIDTH_DP = 460f
    const val DEFAULT_EDGE_MARGIN_DP = 12f
    const val ELEMENT_GAP_DP = 8f
    const val INSPECTOR_PREFERRED_WIDTH_DP = 320f
    const val INSPECTOR_MIN_WIDTH_DP = 220f

    enum class ToolbarLayoutMode {
        SINGLE_ROW,
        TWO_ROW,
    }

    enum class AddMenuLayoutMode {
        SINGLE_ROW,
        TWO_BY_TWO,
    }

    data class InsetsPx(
        val left: Int = 0,
        val top: Int = 0,
        val right: Int = 0,
        val bottom: Int = 0,
    )

    data class EditorChromeSpec(
        val toolbarMode: ToolbarLayoutMode,
        val addMenuMode: AddMenuLayoutMode,
        val safeLeftPx: Int,
        val safeTopPx: Int,
        val safeRightPx: Int,
        val safeBottomPx: Int,
        val toolbarMaxWidthPx: Int,
        val addMenuTopPx: Int,
        val addMenuMaxWidthPx: Int,
        val addMenuMaxHeightPx: Int,
        val hintBannerTopPx: Int,
        val inspectorTopPx: Int,
        val inspectorWidthPx: Int,
        val inspectorMaxHeightPx: Int,
    )

    fun computeChromeSpec(
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        density: Float,
        insets: InsetsPx = InsetsPx(),
        measuredToolbarHeightPx: Int = 0,
        measuredSingleRowWidthPx: Int = 0,
    ): EditorChromeSpec {
        val safeDensity = if (density.isFinite() && density > 0f) density else 1f
        val safeW = viewportWidthPx.coerceAtLeast(1)
        val safeH = viewportHeightPx.coerceAtLeast(1)
        val edgeMargin = (DEFAULT_EDGE_MARGIN_DP * safeDensity).roundToInt()
        val gap = (ELEMENT_GAP_DP * safeDensity).roundToInt()

        val safeLeft = max(edgeMargin, insets.left.coerceAtLeast(0))
        val safeTop = max(edgeMargin, insets.top.coerceAtLeast(0))
        val safeRight = max(edgeMargin, insets.right.coerceAtLeast(0))
        val safeBottom = max(edgeMargin, insets.bottom.coerceAtLeast(0))

        val availableWidth = (safeW - safeLeft - safeRight).coerceAtLeast(1)
        val availableWidthDp = availableWidth / safeDensity

        val toolbarMode = when {
            measuredSingleRowWidthPx > 0 -> {
                if (measuredSingleRowWidthPx <= availableWidth) ToolbarLayoutMode.SINGLE_ROW
                else ToolbarLayoutMode.TWO_ROW
            }
            availableWidthDp >= SINGLE_ROW_MIN_WIDTH_DP -> ToolbarLayoutMode.SINGLE_ROW
            else -> ToolbarLayoutMode.TWO_ROW
        }

        val addMenuMode = if (availableWidthDp >= ADD_MENU_SINGLE_ROW_MIN_WIDTH_DP) {
            AddMenuLayoutMode.SINGLE_ROW
        } else {
            AddMenuLayoutMode.TWO_BY_TWO
        }

        val estimatedToolbarHeight = if (measuredToolbarHeightPx > 0) {
            measuredToolbarHeightPx
        } else {
            val estDp = if (toolbarMode == ToolbarLayoutMode.SINGLE_ROW) 48f else 92f
            (estDp * safeDensity).roundToInt()
        }

        val belowToolbarTop = safeTop + estimatedToolbarHeight + gap
        val clampedBelowTop = belowToolbarTop.coerceAtMost((safeH - safeBottom - gap).coerceAtLeast(safeTop))
        val remainingHeight = (safeH - clampedBelowTop - safeBottom).coerceAtLeast((64f * safeDensity).roundToInt())

        val preferredInspectorW = (INSPECTOR_PREFERRED_WIDTH_DP * safeDensity).roundToInt()
        val minInspectorW = (INSPECTOR_MIN_WIDTH_DP * safeDensity).roundToInt()
        val inspectorWidth = min(preferredInspectorW, availableWidth).coerceAtLeast(min(minInspectorW, availableWidth))

        return EditorChromeSpec(
            toolbarMode = toolbarMode,
            addMenuMode = addMenuMode,
            safeLeftPx = safeLeft,
            safeTopPx = safeTop,
            safeRightPx = safeRight,
            safeBottomPx = safeBottom,
            toolbarMaxWidthPx = availableWidth,
            addMenuTopPx = clampedBelowTop,
            addMenuMaxWidthPx = availableWidth,
            addMenuMaxHeightPx = remainingHeight,
            hintBannerTopPx = clampedBelowTop,
            inspectorTopPx = clampedBelowTop,
            inspectorWidthPx = inspectorWidth,
            inspectorMaxHeightPx = remainingHeight,
        )
    }
}
