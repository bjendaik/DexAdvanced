package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorLayoutGeometryTest {

    @Test
    fun wideDexWindow_usesSingleRowToolbarAndDownwardMenuWithoutOverlap() {
        val spec = EditorLayoutGeometry.computeChromeSpec(
            viewportWidthPx = 2560,
            viewportHeightPx = 1440,
            density = 1.5f,
            insets = EditorLayoutGeometry.InsetsPx(left = 0, top = 0, right = 0, bottom = 72),
            measuredToolbarHeightPx = 74,
        )
        assertEquals(EditorLayoutGeometry.ToolbarLayoutMode.SINGLE_ROW, spec.toolbarMode)
        assertEquals(EditorLayoutGeometry.AddMenuLayoutMode.SINGLE_ROW, spec.addMenuMode)
        assertTrue(spec.safeBottomPx >= 72)
        // Add Control menu and Inspector both open strictly below the top toolbar
        val toolbarBottom = spec.safeTopPx + 74
        assertTrue(spec.addMenuTopPx > toolbarBottom)
        assertTrue(spec.inspectorTopPx > toolbarBottom)
        assertTrue(spec.hintBannerTopPx > toolbarBottom)
        // Inspector + Add menu stay strictly above bottom DeX taskbar inset
        assertTrue(spec.inspectorTopPx + spec.inspectorMaxHeightPx <= 1440 - spec.safeBottomPx)
        assertTrue(spec.addMenuTopPx + spec.addMenuMaxHeightPx <= 1440 - spec.safeBottomPx)
    }

    @Test
    fun narrowWindow_adaptsToTwoRowToolbarAndTwoByTwoAddMenuWithoutOverflow() {
        val spec = EditorLayoutGeometry.computeChromeSpec(
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            density = 3.0f, // 360dp wide portrait phone
            insets = EditorLayoutGeometry.InsetsPx(left = 0, top = 96, right = 0, bottom = 144),
            measuredToolbarHeightPx = 276, // 92dp two-row toolbar
        )
        assertEquals(EditorLayoutGeometry.ToolbarLayoutMode.TWO_ROW, spec.toolbarMode)
        assertEquals(EditorLayoutGeometry.AddMenuLayoutMode.TWO_BY_TWO, spec.addMenuMode)
        assertEquals(96, spec.safeTopPx)
        assertEquals(144, spec.safeBottomPx)
        // Toolbar, Add menu, and Inspector never exceed available horizontal width
        val availableW = 1080 - spec.safeLeftPx - spec.safeRightPx
        assertEquals(availableW, spec.toolbarMaxWidthPx)
        assertEquals(availableW, spec.addMenuMaxWidthPx)
        assertTrue(spec.inspectorWidthPx <= availableW)
        // Strictly below 2-row toolbar
        assertTrue(spec.inspectorTopPx > spec.safeTopPx + 276)
        assertTrue(spec.addMenuTopPx > spec.safeTopPx + 276)
    }

    @Test
    fun measuredSingleRowOverflow_forcesTwoRowEvenOnMediumWindow() {
        val spec = EditorLayoutGeometry.computeChromeSpec(
            viewportWidthPx = 1200,
            viewportHeightPx = 800,
            density = 2.0f, // 600dp
            insets = EditorLayoutGeometry.InsetsPx(),
            measuredToolbarHeightPx = 96,
            measuredSingleRowWidthPx = 1190, // wider than 1200 - 48 = 1152
        )
        assertEquals(EditorLayoutGeometry.ToolbarLayoutMode.TWO_ROW, spec.toolbarMode)
    }
}
