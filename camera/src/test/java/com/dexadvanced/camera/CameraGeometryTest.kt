package com.dexadvanced.camera

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CameraGeometryTest {
    @Test
    fun rotationNormalizationAndSteppingCycleThroughRightAngles() {
        assertEquals(0, CameraGeometry.normalizeRotation(0))
        assertEquals(90, CameraGeometry.normalizeRotation(90))
        assertEquals(270, CameraGeometry.normalizeRotation(-90))
        assertEquals(90, CameraGeometry.nextRotation(0))
        assertEquals(180, CameraGeometry.nextRotation(90))
        assertEquals(270, CameraGeometry.nextRotation(180))
        assertEquals(0, CameraGeometry.nextRotation(270))
    }

    @Test
    fun baseAndTotalRotationCompensatePhoneDisplayButPreserveSensorOrientationOnDex() {
        assertEquals(90, CameraGeometry.displayRotationDegrees(Surface.ROTATION_90))
        assertEquals(90, CameraGeometry.baseSensorRotation(90, 0, onPhoneDisplay = true))
        assertEquals(0, CameraGeometry.baseSensorRotation(90, 90, onPhoneDisplay = true))
        assertEquals(180, CameraGeometry.baseSensorRotation(270, 90, onPhoneDisplay = true))
        assertEquals(270, CameraGeometry.baseSensorRotation(270, 90, onPhoneDisplay = false))
        assertEquals(0, CameraGeometry.totalRotation(270, 0, onPhoneDisplay = false, userRotationDegrees = 90))
    }

    @Test
    fun orientedSizeSwapsDimensionsAtRightAngles() {
        assertEquals(CameraViewportSize(1920, 1080), CameraGeometry.orientedSize(1920, 1080, 0))
        assertEquals(CameraViewportSize(1080, 1920), CameraGeometry.orientedSize(1920, 1080, 90))
        assertEquals(CameraViewportSize(1920, 1080), CameraGeometry.orientedSize(1920, 1080, 180))
        assertEquals(CameraViewportSize(1080, 1920), CameraGeometry.orientedSize(1920, 1080, 270))
    }

    @Test
    fun textureTransformSupportsFitFillAndStretchModesWithRotationAndFlip() {
        assertNull(CameraGeometry.computeTextureTransform(0, 100, 1920, 1080, 0, false, false))

        // Oriented buffer is 1080x1920 inside 1000x1000 view.
        val fit = CameraGeometry.computeTextureTransform(
            viewWidth = 1000,
            viewHeight = 1000,
            bufferWidth = 1920,
            bufferHeight = 1080,
            totalRotationDegrees = 90,
            flipHorizontal = true,
            flipVertical = false,
            scaleMode = CameraScaleMode.FIT,
        )!!
        assertEquals(90f, fit.rotationDegrees, 0.001f)
        assertEquals(1000f / 1920f, abs(fit.finalScaleX), 0.0001f)
        assertEquals(1000f / 1920f, abs(fit.finalScaleY), 0.0001f)
        assertTrue(fit.finalScaleX < 0f)
        assertTrue(fit.finalScaleY > 0f)

        val fill = CameraGeometry.computeTextureTransform(
            viewWidth = 1000,
            viewHeight = 1000,
            bufferWidth = 1920,
            bufferHeight = 1080,
            totalRotationDegrees = 90,
            flipHorizontal = false,
            flipVertical = true,
            scaleMode = CameraScaleMode.FILL,
        )!!
        assertEquals(1000f / 1080f, abs(fill.finalScaleX), 0.0001f)
        assertEquals(1000f / 1080f, abs(fill.finalScaleY), 0.0001f)
        assertTrue(fill.finalScaleX > 0f)
        assertTrue(fill.finalScaleY < 0f)

        val stretch = CameraGeometry.computeTextureTransform(
            viewWidth = 800,
            viewHeight = 400,
            bufferWidth = 1920,
            bufferHeight = 1080,
            totalRotationDegrees = 90,
            flipHorizontal = false,
            flipVertical = false,
            scaleMode = CameraScaleMode.STRETCH,
        )!!
        assertEquals(800f / 1080f, stretch.finalScaleX, 0.0001f)
        assertEquals(400f / 1920f, stretch.finalScaleY, 0.0001f)
    }

    @Test
    fun resolutionSelectionPrefers1080pCapAndSortsDescending() {
        val list = listOf(
            CameraResolution(640, 480),
            CameraResolution(3840, 2160),
            CameraResolution(1280, 720),
            CameraResolution(1920, 1080),
            CameraResolution(1920, 1080),
        )
        val sorted = CameraGeometry.sortResolutionsDescending(list)
        assertEquals(4, sorted.size)
        assertEquals(CameraResolution(3840, 2160), sorted.first())
        assertEquals(CameraResolution(1920, 1080), CameraGeometry.selectDefaultResolution(list))
        assertNull(CameraGeometry.selectDefaultResolution(emptyList()))
    }

    @Test
    fun freeResizeHandlesAllEdgesAndCornersIndependentlyWithinBounds() {
        val start = OverlayWindowBounds(x = 400, y = 300, width = 500, height = 400)
        val minW = 200
        val minH = 150
        val dispW = 1920
        val dispH = 1080

        // Drag left edge left by 100 -> x=300, width=600, height unchanged.
        assertEquals(
            OverlayWindowBounds(300, 300, 600, 400),
            CameraGeometry.resizeBounds(start, ResizeEdge.LEFT, -100, 99, minW, minH, dispW, dispH),
        )
        // Drag right edge past minW -> width clamps to 200, x stays 400.
        assertEquals(
            OverlayWindowBounds(400, 300, 200, 400),
            CameraGeometry.resizeBounds(start, ResizeEdge.RIGHT, -450, 0, minW, minH, dispW, dispH),
        )
        // Drag top-left corner inward -> clamps to minW/minH while keeping bottom-right at (900, 700).
        assertEquals(
            OverlayWindowBounds(700, 550, 200, 150),
            CameraGeometry.resizeBounds(start, ResizeEdge.TOP_LEFT, 500, 500, minW, minH, dispW, dispH),
        )
        // Drag bottom-right corner beyond display bounds -> clamps at display edge.
        assertEquals(
            OverlayWindowBounds(400, 300, 1520, 780),
            CameraGeometry.resizeBounds(start, ResizeEdge.BOTTOM_RIGHT, 2000, 2000, minW, minH, dispW, dispH),
        )
        // Drag bottom-left and top-right corners independently.
        assertEquals(
            OverlayWindowBounds(350, 300, 550, 520),
            CameraGeometry.resizeBounds(start, ResizeEdge.BOTTOM_LEFT, -50, 120, minW, minH, dispW, dispH),
        )
        assertEquals(
            OverlayWindowBounds(400, 220, 650, 480),
            CameraGeometry.resizeBounds(start, ResizeEdge.TOP_RIGHT, 150, -80, minW, minH, dispW, dispH),
        )

        // Move window clamps inside display bounds.
        assertEquals(
            OverlayWindowBounds(0, 680, 500, 400),
            CameraGeometry.moveBounds(start, -999, 999, dispW, dispH),
        )
    }

    @Test
    fun legacyLongEdgeMigratesToIndependentBounds() {
        val migrated = CameraGeometry.sizeFromLegacyLongEdge(
            contentWidth = 1080,
            contentHeight = 1920,
            longEdgePx = 800,
            minWidthPx = 220,
            minHeightPx = 150,
            displayWidthPx = 1920,
            displayHeightPx = 1080,
        )
        assertEquals(450, migrated.width)
        assertEquals(800, migrated.height)
    }
}
