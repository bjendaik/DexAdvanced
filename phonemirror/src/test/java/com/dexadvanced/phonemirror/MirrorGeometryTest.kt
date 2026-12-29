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

    @Test
    fun detectPipResizeEdgeRecognizesAllFourEdgesFourCornersAndInterior() {
        val w = 300
        val h = 600
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_LEFT or MirrorGeometry.RESIZE_EDGE_TOP,
            MirrorGeometry.detectPipResizeEdge(4f, 4f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_RIGHT or MirrorGeometry.RESIZE_EDGE_TOP,
            MirrorGeometry.detectPipResizeEdge(295f, 5f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_LEFT or MirrorGeometry.RESIZE_EDGE_BOTTOM,
            MirrorGeometry.detectPipResizeEdge(6f, 595f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_RIGHT or MirrorGeometry.RESIZE_EDGE_BOTTOM,
            MirrorGeometry.detectPipResizeEdge(296f, 596f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_LEFT,
            MirrorGeometry.detectPipResizeEdge(4f, 300f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_RIGHT,
            MirrorGeometry.detectPipResizeEdge(296f, 300f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_TOP,
            MirrorGeometry.detectPipResizeEdge(150f, 3f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_BOTTOM,
            MirrorGeometry.detectPipResizeEdge(150f, 597f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_NONE,
            MirrorGeometry.detectPipResizeEdge(150f, 300f, w, h, 8, 6, 12),
        )
        assertEquals(
            MirrorGeometry.RESIZE_EDGE_NONE,
            MirrorGeometry.detectPipResizeEdge(-5f, 100f, w, h, 8, 6, 12),
        )
    }

    @Test
    fun computePipResizeResultPreservesAspectRatioAndOppositeAnchorAcrossAllEdges() {
        val displayW = 1920
        val displayH = 1080
        val border = 2
        val topChrome = 66
        val bottomChrome = 70
        val startW = 240
        val startH = 520
        val startRight = 300
        val startBottom = 200

        // Dragging left edge leftwards (-60px) grows viewport while keeping right edge fixed.
        val leftGrow = MirrorGeometry.computePipResizeResult(
            edgeMask = MirrorGeometry.RESIZE_EDGE_LEFT,
            phoneWidth = 1080,
            phoneHeight = 2340,
            startViewportWidth = startW,
            startViewportHeight = startH,
            startFrameRightOffset = startRight,
            startFrameBottomOffset = startBottom,
            dragDeltaX = -60,
            dragDeltaY = 0,
            borderPx = border,
            topChromePx = topChrome,
            bottomChromePx = bottomChrome,
            minShortEdgePx = 152,
            maxViewportWidthPx = 1600,
            maxViewportHeightPx = 800,
            displayWidth = displayW,
            displayHeight = displayH,
            chromeVisible = true,
        )
        assertTrue(leftGrow.viewportWidth > startW)
        assertEquals(startRight, leftGrow.frame.frameRightOffset)
        assertEquals(
            (leftGrow.viewportHeight * (1080.0 / 2340.0)).toInt().toDouble(),
            leftGrow.viewportWidth.toDouble(),
            2.0,
        )

        // Dragging right edge rightwards (+60px) grows viewport while keeping left edge fixed.
        val rightGrow = MirrorGeometry.computePipResizeResult(
            edgeMask = MirrorGeometry.RESIZE_EDGE_RIGHT,
            phoneWidth = 1080,
            phoneHeight = 2340,
            startViewportWidth = startW,
            startViewportHeight = startH,
            startFrameRightOffset = startRight,
            startFrameBottomOffset = startBottom,
            dragDeltaX = 60,
            dragDeltaY = 0,
            borderPx = border,
            topChromePx = topChrome,
            bottomChromePx = bottomChrome,
            minShortEdgePx = 152,
            maxViewportWidthPx = 1600,
            maxViewportHeightPx = 800,
            displayWidth = displayW,
            displayHeight = displayH,
            chromeVisible = true,
        )
        assertTrue(rightGrow.viewportWidth > startW)
        // Left edge distance from screen right = frameRightOffset + viewportWidth must stay unchanged.
        assertEquals(startRight + startW, rightGrow.frame.frameRightOffset + rightGrow.viewportWidth)

        // Dragging bottom edge downwards (+80px) grows landscape viewport while keeping top edge fixed.
        val bottomGrowLandscape = MirrorGeometry.computePipResizeResult(
            edgeMask = MirrorGeometry.RESIZE_EDGE_BOTTOM,
            phoneWidth = 2340,
            phoneHeight = 1080,
            startViewportWidth = 520,
            startViewportHeight = 240,
            startFrameRightOffset = 300,
            startFrameBottomOffset = 300,
            dragDeltaX = 0,
            dragDeltaY = 80,
            borderPx = border,
            topChromePx = topChrome,
            bottomChromePx = bottomChrome,
            minShortEdgePx = 152,
            maxViewportWidthPx = 1600,
            maxViewportHeightPx = 800,
            displayWidth = displayW,
            displayHeight = displayH,
            chromeVisible = false,
        )
        assertTrue(bottomGrowLandscape.viewportHeight > 240)
        // Top edge distance from screen bottom = frameBottomOffset + viewportHeight must stay unchanged.
        assertEquals(300 + 240, bottomGrowLandscape.frame.frameBottomOffset + bottomGrowLandscape.viewportHeight)
    }

    @Test
    fun rotationControllerTogglesBetweenPortraitAndLandscape() {
        assertEquals(
            android.view.Surface.ROTATION_90,
            PhoneRotationController.computeTargetRotation(android.view.Surface.ROTATION_0, 1080, 2340),
        )
        assertEquals(
            android.view.Surface.ROTATION_0,
            PhoneRotationController.computeTargetRotation(android.view.Surface.ROTATION_90, 2340, 1080),
        )
        assertEquals(
            android.view.Surface.ROTATION_0,
            PhoneRotationController.computeTargetRotation(android.view.Surface.ROTATION_270, 2340, 1080),
        )
    }

    @Test
    fun mapComposeScrollDeltaConvertsAxesAndSanitizesNonFinite() {
        // Compose scrollDelta.y > 0 (scroll down) maps to Android AXIS_VSCROLL < 0; X keeps sign.
        assertEquals(PhonePoint(1.5f, -2.0f), MirrorGeometry.mapComposeScrollDelta(1.5f, 2.0f))
        assertEquals(PhonePoint(-1.0f, 3.0f), MirrorGeometry.mapComposeScrollDelta(-1.0f, -3.0f))
        assertEquals(PhonePoint(0f, 0f), MirrorGeometry.mapComposeScrollDelta(Float.NaN, Float.POSITIVE_INFINITY))
    }
}
