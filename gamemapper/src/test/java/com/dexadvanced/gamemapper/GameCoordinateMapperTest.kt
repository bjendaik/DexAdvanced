package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameCoordinateMapperTest {

    @Test
    fun normalizedToPixels_respectsFreeformCaptionAndTaskbar_notHardcoded1080p() {
        val bounds = GameCoordinateMapper.deriveContentBounds(
            displayId = 2,
            displayWidthPx = 3840,
            displayHeightPx = 2160,
            workArea = PixelRect(0, 0, 3840, 2064),
            windowBounds = PixelRect(400, 120, 2400, 1520),
            appBounds = null,
            isFreeform = true,
            dpi = 320, // 34dp caption = 68px
            focused = true,
            source = "atm_bounds",
        )
        assertTrue(bounds.isReliable)
        assertEquals(400, bounds.contentBounds.left)
        assertEquals(188, bounds.contentBounds.top) // 120 + 68 caption bar
        assertEquals(2400, bounds.contentBounds.right)
        assertEquals(1520, bounds.contentBounds.bottom)

        val center = GameCoordinateMapper.toDisplayPixels(bounds, 0.5f, 0.5f)
        assertNotNull(center)
        assertEquals(1400f, center!!.x, 0.5f)
        assertEquals(854f, center.y, 0.5f)

        val roundTrip = GameCoordinateMapper.displayPixelsToNormalized(bounds, center.x, center.y)
        assertNotNull(roundTrip)
        assertEquals(0.5f, roundTrip!!.nx, 0.005f)
        assertEquals(0.5f, roundTrip.ny, 0.005f)
    }

    @Test
    fun appBounds_takesPrecedenceOverHeuristicCaption() {
        val bounds = GameCoordinateMapper.deriveContentBounds(
            displayId = 3,
            displayWidthPx = 3440,
            displayHeightPx = 1440,
            workArea = PixelRect(0, 0, 3440, 1380),
            windowBounds = PixelRect(200, 0, 3240, 1440),
            appBounds = PixelRect(240, 48, 3200, 1380), // letterboxed + top inset
            isFreeform = true,
            dpi = 240,
            focused = true,
            source = "atm_app_bounds",
        )
        assertEquals(PixelRect(240, 48, 3200, 1380), bounds.contentBounds)
    }

    @Test
    fun unreliableBounds_returnsNullToPauseMappingSafely() {
        val tiny = GameBounds(
            displayId = 2,
            displayWidthPx = 1920,
            displayHeightPx = 1080,
            windowBounds = PixelRect(0, 0, 40, 40),
            contentBounds = PixelRect(0, 0, 40, 40),
            focused = true,
        )
        assertFalse(tiny.isReliable)
        assertNull(GameCoordinateMapper.toDisplayPixels(tiny, 0.5f, 0.5f))
        assertNull(GameCoordinateMapper.lookRegionToPixels(tiny, MappingControl.Look()))
    }
}
