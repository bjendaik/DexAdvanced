package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpenColumnsTest {
    @Test fun narrowPhoneWidthsUseSingleColumnWithZeroWeightsAndGap() {
        val phone360 = SpenColumns.resolveLayoutSpec(availableWidthPx = 360 * 3, density = 3f)
        assertFalse(phone360.twoColumn)
        assertEquals(0f, phone360.leftWeight, 0f)
        assertEquals(0f, phone360.rightWeight, 0f)
        assertEquals(0, phone360.gapPx)

        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 412 * 3, density = 3f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 559 * 2, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 559, density = 1f))
    }

    @Test fun dexAndWideWindowsUseTwoColumnsWithOneToOnePointTwoRatio() {
        val atBreakpoint = SpenColumns.resolveLayoutSpec(availableWidthPx = 560 * 2, density = 2f)
        assertTrue(atBreakpoint.twoColumn)
        assertEquals(1f, atBreakpoint.leftWeight, 0f)
        assertEquals(1.2f, atBreakpoint.rightWeight, 0f)
        assertEquals(32, atBreakpoint.gapPx)

        val dex1920 = SpenColumns.resolveLayoutSpec(availableWidthPx = 1920, density = 1.5f)
        assertTrue(dex1920.twoColumn)
        assertEquals(1f, dex1920.leftWeight, 0f)
        assertEquals(1.2f, dex1920.rightWeight, 0f)
        assertEquals(24, dex1920.gapPx)
    }

    @Test fun dexWindowResizeSwitchesBetweenTwoColumnsAndSingleColumnCleanly() {
        val widthsDp = listOf(1280, 560, 559, 420, 960, 480, 720)
        val expectedTwoColumn = listOf(true, true, false, false, true, false, true)
        val density = 2f
        widthsDp.zip(expectedTwoColumn).forEach { (widthDp, expected) ->
            val spec = SpenColumns.resolveLayoutSpec(widthDp * 2, density)
            assertEquals("width=${widthDp}dp", expected, spec.twoColumn)
            if (expected) {
                assertEquals(1f, spec.leftWeight, 0f)
                assertEquals(1.2f, spec.rightWeight, 0f)
                assertEquals(32, spec.gapPx)
            } else {
                assertEquals(0f, spec.leftWeight, 0f)
                assertEquals(0f, spec.rightWeight, 0f)
                assertEquals(0, spec.gapPx)
            }
        }
    }

    @Test fun dividerHeightAlwaysResolvesToExactOneDpInPixels() {
        assertEquals(1, SpenColumns.dividerHeightPx(1f))
        assertEquals(2, SpenColumns.dividerHeightPx(1.5f))
        assertEquals(2, SpenColumns.dividerHeightPx(2f))
        assertEquals(3, SpenColumns.dividerHeightPx(2.625f))
        assertEquals(3, SpenColumns.dividerHeightPx(3f))
        assertEquals(4, SpenColumns.dividerHeightPx(4f))
        // Safe minimum of 1px for invalid densities
        assertEquals(1, SpenColumns.dividerHeightPx(0f))
        assertEquals(1, SpenColumns.dividerHeightPx(-2f))
        assertEquals(1, SpenColumns.dividerHeightPx(Float.NaN))
    }

    @Test fun invalidWidthOrDensityFallsBackToSingleColumn() {
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 0, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = -100, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 1200, density = 0f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 1200, density = Float.NaN))
    }
}
