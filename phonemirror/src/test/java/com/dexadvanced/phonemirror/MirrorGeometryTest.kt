package com.dexadvanced.phonemirror

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorGeometryTest {
    @Test
    fun computeMirrorSizePreservesAspectRatioAndEvenDimensions() {
        val portrait = MirrorGeometry.computeMirrorSize(1440, 3120, 1920)
        assertEquals(886, portrait.width)
        assertEquals(1920, portrait.height)
        assertEquals(0, portrait.width % 2)
        assertEquals(0, portrait.height % 2)

        val landscape = MirrorGeometry.computeMirrorSize(3120, 1440, 1920)
        assertEquals(1920, landscape.width)
        assertEquals(886, landscape.height)

        val small = MirrorGeometry.computeMirrorSize(1080, 1920, 1920)
        assertEquals(1080, small.width)
        assertEquals(1920, small.height)
    }

    @Test
    fun mapPointerScalesAndClampsToPhoneBounds() {
        val center = MirrorGeometry.mapPointer(250f, 500f, 500, 1000, 1080, 2160)
        assertEquals(PhonePoint(540f, 1080f), center)

        val clampedLow = MirrorGeometry.mapPointer(-20f, -10f, 500, 1000, 1080, 2160)
        assertEquals(PhonePoint(0f, 0f), clampedLow)

        val clampedHigh = MirrorGeometry.mapPointer(600f, 1200f, 500, 1000, 1080, 2160)
        assertEquals(PhonePoint(1079f, 2159f), clampedHigh)

        assertNull(MirrorGeometry.mapPointer(10f, 10f, 0, 1000, 1080, 2160))
        assertNull(MirrorGeometry.mapPointer(Float.NaN, 10f, 500, 1000, 1080, 2160))
    }

    @Test
    fun navActionsAndKeyFilteringMatchExpectedKeys() {
        assertEquals(KeyEvent.KEYCODE_BACK, PhoneNavAction.keyCodeFor(PhoneNavAction.BACK))
        assertEquals(KeyEvent.KEYCODE_HOME, PhoneNavAction.keyCodeFor(PhoneNavAction.HOME))
        assertEquals(KeyEvent.KEYCODE_APP_SWITCH, PhoneNavAction.keyCodeFor(PhoneNavAction.RECENTS))
        assertEquals(KeyEvent.KEYCODE_WAKEUP, PhoneNavAction.keyCodeFor(PhoneNavAction.WAKE))
        assertEquals(KeyEvent.KEYCODE_POWER, PhoneNavAction.keyCodeFor(PhoneNavAction.POWER))
        assertNull(PhoneNavAction.keyCodeFor(99))

        assertTrue(MirrorGeometry.shouldForwardKeyCode(KeyEvent.KEYCODE_A))
        assertTrue(MirrorGeometry.shouldForwardKeyCode(KeyEvent.KEYCODE_ENTER))
        assertFalse(MirrorGeometry.shouldForwardKeyCode(KeyEvent.KEYCODE_VOLUME_UP))
        assertFalse(MirrorGeometry.shouldForwardKeyCode(KeyEvent.KEYCODE_UNKNOWN))
    }

    @Test
    fun computePipViewportSizeFitsWithinBoundsAndPreservesAspect() {
        val portrait = MirrorGeometry.computePipViewportSize(1080, 2340, 440, 900)
        assertTrue(portrait.width <= 440)
        assertTrue(portrait.height <= 900)
        assertEquals((portrait.height * (1080.0 / 2340.0)).toInt().toDouble(), portrait.width.toDouble(), 2.0)

        val landscape = MirrorGeometry.computePipViewportSize(2340, 1080, 440, 900)
        assertEquals(440, landscape.width)
        assertTrue(landscape.height <= 210)
    }

    @Test
    fun clampBottomRightOffsetStaysInsideDisplayBounds() {
        assertEquals(0, MirrorGeometry.clampBottomRightOffset(-40, 300, 1920))
        assertEquals(24, MirrorGeometry.clampBottomRightOffset(24, 300, 1920))
        assertEquals(1620, MirrorGeometry.clampBottomRightOffset(2000, 300, 1920))
        assertEquals(0, MirrorGeometry.clampBottomRightOffset(50, 500, 400))
    }

    @Test
    fun pipLongEdgePreservesAspectRatioAcrossRotationsAndDragResize() {
        val portrait = MirrorGeometry.computePipViewportByLongEdge(1080, 2340, 900, 280, 1200, 1000)
        assertEquals(900, portrait.height)
        assertEquals((900 * (1080.0 / 2340.0)).toInt().toDouble(), portrait.width.toDouble(), 2.0)

        val landscape = MirrorGeometry.computePipViewportByLongEdge(2340, 1080, 900, 280, 1200, 1000)
        assertEquals(900, landscape.width)
        assertEquals((900 * (1080.0 / 2340.0)).toInt().toDouble(), landscape.height.toDouble(), 2.0)

        // Dragging top-left handle leftwards (negative dx) increases long edge.
        val grown = MirrorGeometry.computePipLongEdgeFromDrag(1080, 2340, 300, 650, -100, 0)
        assertTrue(grown > 650)
        // Dragging top-left handle rightwards (positive dx) shrinks long edge.
        val shrunk = MirrorGeometry.computePipLongEdgeFromDrag(1080, 2340, 300, 650, 80, 0)
        assertTrue(shrunk < 650)
    }

    @Test
    fun pipWindowFrameKeepsViewportFixedAcrossChromeShowAndHide() {
        val displayW = 1920
        val displayH = 1080
        val viewportW = 240
        val viewportH = 520
        val border = 2
        val topChrome = 66
        val bottomChrome = 70

        // Test center, near bottom edge, and near top edge docking positions.
        for (desiredBottom in listOf(0, 120, 999)) {
            for (desiredRight in listOf(0, 80, 2000)) {
                val visible = MirrorGeometry.computePipWindowFrame(
                    viewportWidth = viewportW,
                    viewportHeight = viewportH,
                    borderPx = border,
                    topChromePx = topChrome,
                    bottomChromePx = bottomChrome,
                    desiredFrameRightOffset = desiredRight,
                    desiredFrameBottomOffset = desiredBottom,
                    displayWidth = displayW,
                    displayHeight = displayH,
                    chromeVisible = true,
                )
                val hidden = MirrorGeometry.computePipWindowFrame(
                    viewportWidth = viewportW,
                    viewportHeight = viewportH,
                    borderPx = border,
                    topChromePx = topChrome,
                    bottomChromePx = bottomChrome,
                    desiredFrameRightOffset = desiredRight,
                    desiredFrameBottomOffset = desiredBottom,
                    displayWidth = displayW,
                    displayHeight = displayH,
                    chromeVisible = false,
                )

                // Hidden window must shrink by exactly topChrome + bottomChrome (no invisible overlay padding).
                assertEquals(visible.windowWidth, hidden.windowWidth)
                assertEquals(visible.windowHeight - (topChrome + bottomChrome), hidden.windowHeight)
                assertEquals(visible.x, hidden.x)

                // Exact viewport screen bottom & top coordinates must be identical in both states.
                val visibleViewportBottomFromScreenBottom = visible.y + border + bottomChrome
                val hiddenViewportBottomFromScreenBottom = hidden.y + border
                assertEquals(visibleViewportBottomFromScreenBottom, hiddenViewportBottomFromScreenBottom)

                val visibleViewportTopFromScreenTop =
                    displayH - visible.y - visible.windowHeight + border + topChrome
                val hiddenViewportTopFromScreenTop =
                    displayH - hidden.y - hidden.windowHeight + border
                assertEquals(visibleViewportTopFromScreenTop, hiddenViewportTopFromScreenTop)

                // Both windows must fit completely inside display bounds.
                assertTrue(visible.x >= 0 && visible.x + visible.windowWidth <= displayW)
                assertTrue(visible.y >= 0 && visible.y + visible.windowHeight <= displayH)
                assertTrue(hidden.x >= 0 && hidden.x + hidden.windowWidth <= displayW)
                assertTrue(hidden.y >= 0 && hidden.y + hidden.windowHeight <= displayH)
            }
        }
    }
}
