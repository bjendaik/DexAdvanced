package com.dexadvanced.cursorfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DEV.11 Rework Unit Tests — Taskbar Fallback Compatibility Fix for Multi Monitor:
 * - Projects live `DisplayTopology` shared edges (LEFT, RIGHT, TOP, BOTTOM) into display-local
 *   `RectFSimple` fallback strips without hardcoding display IDs, resolutions, or orientations.
 * - Single-display topology produces zero edge strips (100% identical to DEV.10).
 * - Reuses `HybridCursorStateMachine` `NATIVE_SYSTEM_REGION` fallback on shared edges with
 *   anti-oscillation exit hysteresis (`24px`) and dwell debounce (`220ms`).
 * - Keeps native cursor safely active via `outside_dex_display` when pointer crosses onto another
 *   monitor and cleanly resumes `FULL_OVERLAY` when pointer returns into display interior.
 */
class CursorFxDev11Test {

    private fun dexGeometry(displayId: Int = 7): CursorCoordinateMapper.DisplayGeometry =
        CursorCoordinateMapper.DisplayGeometry(
            displayId = displayId,
            logicalWidth = 2560,
            logicalHeight = 1440,
            physicalWidth = 2560,
            physicalHeight = 1440,
            rotation = 0,
            densityDpi = 149,
            refreshRateHz = 60f,
            overlayWidth = 2560,
            overlayHeight = 1440,
            navBarInsets = CursorCoordinateMapper.InsetsRect(bottom = 72),
        )

    private fun visiblePopups() = HybridCursorStateMachine.SystemPopupSnapshot(
        overlayVisibility = OverlayVisibilityMonitor.OverlayVisibility.VISIBLE,
        overlayVisibilityReason = "visible",
    )

    @Test
    fun displayTopologyEdgeRegions_computesAllFourSidesAndRoundTripsEncoding() {
        val geom = dexGeometry(7)
        val tilesLR = listOf(
            DisplayTopologyEdgeRegions.TopologyTile(7, 0f, 0f, 2748.99f, 1546.31f),
            DisplayTopologyEdgeRegions.TopologyTile(9, 2748.99f, 0f, 1920f, 1080f),
        )
        val resLR = DisplayTopologyEdgeRegions.computeSharedEdgeRects(tilesLR, targetDisplayId = 7, geometry = geom)
        assertTrue(resLR.isMultiDisplay)
        assertEquals(1, resLR.edgeRects.size)
        val rightRect = resLR.edgeRects.single()
        assertEquals(2560f, rightRect.right, 0.1f)
        assertTrue(rightRect.left < 2560f && rightRect.left >= 2512f)
        assertEquals(0f, rightRect.top, 0.1f)
        assertTrue(rightRect.bottom in 950f..1050f) // Partial vertical overlap mapped proportionally to 1440px

        // TOP / BOTTOM / LEFT shared edges
        val tilesMulti = listOf(
            DisplayTopologyEdgeRegions.TopologyTile(7, 0f, 0f, 1600f, 900f),
            DisplayTopologyEdgeRegions.TopologyTile(8, -1600f, 0f, 1600f, 900f), // LEFT
            DisplayTopologyEdgeRegions.TopologyTile(9, 0f, -900f, 1600f, 900f),  // TOP
            DisplayTopologyEdgeRegions.TopologyTile(10, 0f, 900f, 1600f, 900f),  // BOTTOM
        )
        val resMulti = DisplayTopologyEdgeRegions.computeSharedEdgeRects(tilesMulti, targetDisplayId = 7, geometry = geom)
        assertEquals(4, resMulti.totalDisplaysInTopology)
        assertEquals(3, resMulti.edgeRects.size)
        assertTrue(resMulti.edgeRects.any { it.left == 0f && it.right <= 48f })       // LEFT strip
        assertTrue(resMulti.edgeRects.any { it.top == 0f && it.bottom <= 48f })       // TOP strip
        assertTrue(resMulti.edgeRects.any { it.bottom == 1440f && it.top >= 1392f })  // BOTTOM strip

        // Encode/decode round-trip
        val encoded = DisplayTopologyEdgeRegions.encodeTiles(tilesLR)
        val decoded = DisplayTopologyEdgeRegions.decodeTiles(encoded)
        assertEquals(2, decoded.size)
        assertEquals(7, decoded[0].displayId)
        assertEquals(9, decoded[1].displayId)
    }

    @Test
    fun singleDisplayTopology_producesZeroEdgeStrips() {
        val geom = dexGeometry(7)
        val single = listOf(DisplayTopologyEdgeRegions.TopologyTile(7, 0f, 0f, 2748.99f, 1546.31f))
        val res = DisplayTopologyEdgeRegions.computeSharedEdgeRects(single, targetDisplayId = 7, geometry = geom)
        assertFalse(res.isMultiDisplay)
        assertTrue(res.edgeRects.isEmpty())
    }

    @Test
    fun hybridStateMachine_reusesTaskbarFallbackOnSharedEdge_andSurvivesCrossDisplayTrip() {
        val geom = dexGeometry(7)
        val edgeStrip = TaskbarRegionFallbackPolicy.RectFSimple(2532f, 0f, 2560f, 1440f)
        val edges = listOf(edgeStrip)
        val fsm = HybridCursorStateMachine()
        fsm.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)

        // 1. Interior of d7 -> stays FULL_OVERLAY (zero Binder calls)
        val interior = fsm.evaluate(
            displayX = 1200f, displayY = 700f, inDisplayBounds = true,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 1_000L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, interior.state)
        assertTrue(interior.drawOverlayHead)
        assertNull(interior.binderHideChange)

        // 2. Pointer approaches shared right edge -> triggers EXACT taskbar fallback (forceHideCursor(false))
        val atEdge = fsm.evaluate(
            displayX = 2545f, displayY = 700f, inDisplayBounds = true,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 1_050L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_SYSTEM_REGION, atEdge.state)
        assertEquals(HybridCursorStateMachine.REASON_DISPLAY_EDGE, atEdge.reason)
        assertFalse(atEdge.drawOverlayHead)
        assertEquals(false, atEdge.binderHideChange)
        fsm.commitBinderHideState(false)

        // 3. Dwelling at edge for 1000ms (Multi Monitor window drag RESET delay) -> stays in fallback, zero Binder calls
        val dwell = fsm.evaluate(
            displayX = 2558f, displayY = 700f, inDisplayBounds = true,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 2_050L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_SYSTEM_REGION, dwell.state)
        assertNull(dwell.binderHideChange)

        // 4. Pointer crosses onto d9 (`inDisplayBounds = false`) -> keeps native cursor active safely
        val onOtherDisplay = fsm.evaluate(
            displayX = -1f, displayY = -1f, inDisplayBounds = false,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 2_100L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_SYSTEM_REGION, onOtherDisplay.state)
        assertEquals(HybridCursorStateMachine.REASON_OUTSIDE_DISPLAY, onOtherDisplay.reason)
        assertFalse(onOtherDisplay.drawOverlayHead)
        assertNull(onOtherDisplay.binderHideChange)

        // 5. Pointer returns onto d7 but still within 24px anti-oscillation margin -> stays in fallback (no flicker!)
        val nearSeamReturn = fsm.evaluate(
            displayX = 2515f, displayY = 700f, inDisplayBounds = true,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 3_000L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_SYSTEM_REGION, nearSeamReturn.state)
        assertNull(nearSeamReturn.binderHideChange)

        // 6. Pointer moves clearly back into d7 interior -> resumes FULL_OVERLAY (triggers Frame Readiness Handshake!)
        val resumed = fsm.evaluate(
            displayX = 2400f, displayY = 700f, inDisplayBounds = true,
            geometry = geom, popups = visiblePopups(), fullOverlayCapable = true,
            rendererHealthy = true, faultActive = false, nowMs = 3_100L,
            displayEdgeRegions = edges,
        )
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, resumed.state)
        assertTrue(resumed.drawOverlayHead)
        assertEquals(true, resumed.binderHideChange)
    }

    @Test
    fun hybridStateMachine_debouncesQuickEdgeJitterWithoutFlickering() {
        val geom = dexGeometry(7)
        val edges = listOf(TaskbarRegionFallbackPolicy.RectFSimple(2532f, 0f, 2560f, 1440f))
        val fsm = HybridCursorStateMachine()
        fsm.reset(HybridCursorStateMachine.HybridState.FULL_OVERLAY, nativeInitiallyHidden = true)

        // Touch shared edge at t=1000ms
        fsm.evaluate(2540f, 500f, true, geom, visiblePopups(), true, true, false, 1_000L, displayEdgeRegions = edges)
        fsm.commitBinderHideState(false)

        // Pull back quickly at t=1100ms (< 220ms edge dwell) -> stays in fallback to avoid flicker
        val tooSoon = fsm.evaluate(2450f, 500f, true, geom, visiblePopups(), true, true, false, 1_100L, displayEdgeRegions = edges)
        assertEquals(HybridCursorStateMachine.HybridState.NATIVE_SYSTEM_REGION, tooSoon.state)
        assertNull(tooSoon.binderHideChange)

        // After 220ms dwell passes -> cleanly resumes FULL_OVERLAY
        val settled = fsm.evaluate(2450f, 500f, true, geom, visiblePopups(), true, true, false, 1_250L, displayEdgeRegions = edges)
        assertEquals(HybridCursorStateMachine.HybridState.FULL_OVERLAY, settled.state)
        assertEquals(true, settled.binderHideChange)
    }
}
