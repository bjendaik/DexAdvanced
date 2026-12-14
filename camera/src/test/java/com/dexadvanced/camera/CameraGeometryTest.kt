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
    fun textureTransformPreservesAspectRatioAndAppliesFlips() {
        assertNull(CameraGeometry.computeTextureTransform(0, 100, 1920, 1080, 0, false, false))
        val rotated = CameraGeometry.computeTextureTransform(
            viewWidth = 1000,
            viewHeight = 1000,
            bufferWidth = 1920,
            bufferHeight = 1080,
            totalRotationDegrees = 90,
            flipHorizontal = true,
            flipVertical = false,
        )
        assertNotNull(rotated)
        rotated!!
        assertEquals(90f, rotated.rotationDegrees, 0.001f)
        assertEquals(1920f / 1000f, rotated.undoScaleX, 0.001f)
        assertEquals(1080f / 1000f, rotated.undoScaleY, 0.001f)
        // Oriented buffer is 1080x1920 inside 1000x1000 -> uniform fitScale = 1000 / 1920.
        assertEquals(1000f / 1920f, abs(rotated.finalScaleX), 0.0001f)
        assertEquals(1000f / 1920f, abs(rotated.finalScaleY), 0.0001f)
        assertTrue(rotated.finalScaleX < 0f)
        assertTrue(rotated.finalScaleY > 0f)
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
    fun overlayViewportPreservesAspectRatioDuringCornerDragAndClampsOffsets() {
        val viewport = CameraGeometry.computeOverlayViewportByLongEdge(
            contentWidth = 1080,
            contentHeight = 1920,
            desiredLongEdgePx = 800,
            minShortEdgePx = 200,
            maxWidthPx = 1600,
            maxHeightPx = 1000,
        )
        assertEquals(800, viewport.height)
        assertEquals(450, viewport.width)

        val dragged = CameraGeometry.computeOverlayLongEdgeFromDrag(
            contentWidth = 1080,
            contentHeight = 1920,
            startWidthPx = 450,
            startHeightPx = 800,
            dragDeltaX = -20,
            dragDeltaY = -100,
        )
        assertEquals(900, dragged)
        assertEquals(0, CameraGeometry.clampBottomRightOffset(-50, 400, 1920))
        assertEquals(1520, CameraGeometry.clampBottomRightOffset(2000, 400, 1920))
    }
}
