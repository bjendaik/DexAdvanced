package vn.spenairmouse.dex

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpenColumnsTest {
    @Test fun narrowPhoneWidthsUseSingleColumn() {
        // Standard phones (360dp, 412dp, 559dp) across common densities
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 360 * 3, density = 3f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 412 * 3, density = 3f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 559 * 2, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 559, density = 1f))
    }

    @Test fun dexAndWideWindowsUseTwoColumnsAtBreakpointAndAbove() {
        // Exact 560dp breakpoint and wider Samsung DeX desktop widths
        assertTrue(SpenColumns.fitsSideBySide(availableWidthPx = 560, density = 1f))
        assertTrue(SpenColumns.fitsSideBySide(availableWidthPx = 560 * 2, density = 2f))
        assertTrue(SpenColumns.fitsSideBySide(availableWidthPx = 840, density = 1.5f))
        assertTrue(SpenColumns.fitsSideBySide(availableWidthPx = 1280, density = 1f))
        assertTrue(SpenColumns.fitsSideBySide(availableWidthPx = 1920, density = 1.5f))
    }

    @Test fun invalidWidthOrDensityFallsBackToSingleColumn() {
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 0, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = -100, density = 2f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 1200, density = 0f))
        assertFalse(SpenColumns.fitsSideBySide(availableWidthPx = 1200, density = Float.NaN))
    }
}
