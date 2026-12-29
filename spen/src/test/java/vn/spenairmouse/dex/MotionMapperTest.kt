package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionMapperTest {
    private val mapper = MotionMapper()
    private val tuning = MotionTuning(sensitivity = 1f, smoothing = 0f, deadZone = 0.01f)

    @Test fun sensitivityAcceptsOneThroughFourTimesAndClampsLegacyValues() {
        assertEquals(100, normalizeSpenSensitivity(30))
        assertEquals(100, normalizeSpenSensitivity(100))
        assertEquals(110, normalizeSpenSensitivity(105))
        assertEquals(110, normalizeSpenSensitivity(114))
        assertEquals(120, normalizeSpenSensitivity(115))
        assertEquals(250, normalizeSpenSensitivity(250))
        assertEquals(400, normalizeSpenSensitivity(400))
        assertEquals(400, normalizeSpenSensitivity(450))
    }

    @Test fun sensitivityStepsCoverAllTenthsFromOnePointZeroToFourPointZero() {
        assertEquals(30, SPEN_SENSITIVITY_MAX_STEP)
        for (step in 0..SPEN_SENSITIVITY_MAX_STEP) {
            val expectedPercent = 100 + step * 10
            assertEquals(expectedPercent, sensitivityPercentFromStep(step))
            assertEquals(step, sensitivityStepFromPercent(expectedPercent))
            val expectedLabel = "×${expectedPercent / 100}.${(expectedPercent % 100) / 10}"
            assertEquals(expectedLabel, formatSpenSensitivity(expectedPercent))
        }
        assertEquals("×1.0", formatSpenSensitivity(100))
        assertEquals("×1.1", formatSpenSensitivity(110))
        assertEquals("×1.2", formatSpenSensitivity(120))
        assertEquals("×1.3", formatSpenSensitivity(130))
        assertEquals("×3.9", formatSpenSensitivity(390))
        assertEquals("×4.0", formatSpenSensitivity(400))
    }

    @Test fun sdkCoordinatesAndInversion() {
        assertEquals(MouseDelta(50, -50, 0), mapper.map(0.5f, 0.5f, tuning, false))
        mapper.reset()
        assertEquals(MouseDelta(-50, 50, 0), mapper.map(
            0.5f, 0.5f, tuning.copy(invertX = true, invertY = true), false
        ))
    }

    @Test fun biasAndDeadZoneStopJitter() {
        val centered = tuning.copy(biasX = 0.023f, biasY = -0.03f, smoothing = 0.65f)
        assertTrue(mapper.map(0.25f, 0.5f, centered, false).changed())
        repeat(40) {
            assertEquals(MouseDelta(0, 0, 0), mapper.map(0.026f, -0.037f, centered, false))
        }
    }

    @Test fun wheelUsesVerticalMotionAndKeepsFractionalSteps() {
        val moves = List(4) { mapper.map(0.9f, 0.04f, tuning, true) }
        assertTrue(moves.all { it.x == 0 && it.y == 0 })
        assertEquals(-1, moves.sumOf { it.wheel })
    }

    @Test fun downwardPenMotionScrollsUpEvenWhenPointerYAxisIsInverted() {
        val move = mapper.map(0f, -0.5f, tuning.copy(invertY = true), scroll = true)
        assertEquals(MouseDelta(0, 0, 4), move)
    }

    @Test fun desktopScaleSpeedsUpPointerWithoutChangingWheel() {
        val baseline = mapper.map(0.5f, 0.5f, tuning, scroll = false)
        mapper.reset()
        val scaled = mapper.map(0.5f, 0.5f, tuning, scroll = false, pointerScale = 2f)
        assertTrue(scaled.x > baseline.x)
        assertTrue(scaled.y < baseline.y)
        mapper.reset()
        val wheel = mapper.map(0f, 0.5f, tuning, scroll = true, pointerScale = 3f)
        assertEquals(MouseDelta(0, 0, -4), wheel)
    }

    @Test fun desktopScaleUsesResolutionWithSafeBounds() {
        assertEquals(2f, desktopPointerScale(1080, 2160), 0f)
        assertEquals(1f, desktopPointerScale(1440, 1280), 0f)
        assertEquals(1f, desktopPointerScale(0, 2560), 0f)
        assertEquals(3f, desktopPointerScale(1080, 7680), 0f)
    }

    @Test fun fasterSamplesAccelerateWhileSmallMotionStaysPrecise() {
        mapper.map(0f, 0f, tuning, scroll = false, pointerScale = 3f, sampleNanos = 1_000_000L)
        val fast = mapper.map(.06f, 0f, tuning, scroll = false, pointerScale = 3f, sampleNanos = 9_000_000L)
        mapper.reset()
        mapper.map(0f, 0f, tuning, scroll = false, pointerScale = 3f, sampleNanos = 1_000_000L)
        val slow = mapper.map(.06f, 0f, tuning, scroll = false, pointerScale = 3f, sampleNanos = 49_000_000L)
        assertTrue(fast.x > slow.x * 2)
        mapper.reset()
        val slowPhone = mapper.map(.02f, 0f, tuning, scroll = false)
        mapper.reset()
        val slowDesktop = mapper.map(.02f, 0f, tuning, scroll = false, pointerScale = 3f)
        assertEquals(slowPhone, slowDesktop)
    }

    @Test fun physicalDiagonalUsesDpiAndRejectsLogicalDensity() {
        assertEquals(27f, physicalDiagonalInches(2560, 1440, 108.8f, 108.8f, 160, true)!!, .1f)
        assertEquals(null, physicalDiagonalInches(2560, 1440, 160f, 160f, 160, true))
        assertEquals(4f, desktopPointerScale(1080, 2560, 6.75f, 27f), 0f)
    }

    @Test fun reportsFitTheHidRange() {
        val high = tuning.copy(sensitivity = 4f, deadZone = 0f)
        assertEquals(MouseDelta(127, -127, 0), mapper.map(1f, 1f, high, false))
    }

    @Test fun rapidCalibratedSweepMatchesTheTargetExtent() {
        val calibrated = tuning.copy(sweep90 = 2f, deadZone = 0f)
        val screen = PointerExtent(1920, 1080)
        val x = List(10) { mapper.map(.2f, 0f, calibrated, false, screen = screen) }.sumOf { it.x }
        mapper.reset()
        val y = List(10) { mapper.map(0f, -.2f, calibrated, false, screen = screen) }.sumOf { it.y }
        assertEquals(1920, x)
        assertEquals(1080, y)
    }
}
