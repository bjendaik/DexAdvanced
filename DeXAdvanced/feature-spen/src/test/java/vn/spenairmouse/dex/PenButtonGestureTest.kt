package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PenButtonGestureTest {
    private val gesture = PenButtonGesture()
    private val tuning = MotionTuning(1f, 0f, 0.008f)

    @Test fun aQuickTapClicksLeftOnRelease() {
        assertEquals(PenMotion.MOVE, gesture.motion(.04f, 0f, tuning))
        assertTrue(gesture.press(100L, scroll = false))
        assertEquals(PenAction.LEFT_CLICK, gesture.release(180L))
        assertEquals(PenAction.NONE, gesture.release(180L))
    }

    @Test fun stationaryHoldClicksRightOnceAtTheReleaseThreshold() {
        gesture.press(100L, scroll = false)
        assertEquals(PenAction.LEFT_CLICK, gesture.release(599L))
        gesture.press(1_000L, scroll = false)
        assertEquals(PenAction.RIGHT_CLICK, gesture.release(1_500L))
        assertEquals(PenAction.NONE, gesture.release(1_501L))
    }

    @Test fun smallJitterDuringAHoldStillAllowsRightClick() {
        gesture.press(0L, scroll = false)
        repeat(20) {
            assertEquals(PenMotion.WAIT, gesture.motion(.006f, -.006f, tuning))
        }
        assertEquals(PenAction.RIGHT_CLICK, gesture.release(650L))
    }

    @Test fun movingWhilePressedStartsLeftDragOnlyOnce() {
        gesture.press(0L, scroll = false)
        assertEquals(PenMotion.START_DRAG, gesture.motion(.05f, .01f, tuning))
        assertEquals(PenMotion.MOVE, gesture.motion(.05f, .02f, tuning))
        assertEquals(PenAction.LEFT_UP, gesture.release(750L))
    }

    @Test fun movementStillStartsALeftDragAfterHoldingStationary() {
        gesture.press(0L, scroll = false)
        assertEquals(PenMotion.WAIT, gesture.motion(0f, 0f, tuning))
        assertEquals(PenMotion.START_DRAG, gesture.motion(0f, -.05f, tuning))
        assertEquals(PenAction.LEFT_UP, gesture.release(1_100L))
    }

    @Test fun slowMovementCanAccumulateIntoALeftDrag() {
        gesture.press(0L, scroll = false)
        repeat(6) {
            assertEquals(PenMotion.WAIT, gesture.motion(.012f, 0f, tuning))
        }
        assertEquals(PenMotion.START_DRAG, gesture.motion(.013f, 0f, tuning))
        assertEquals(PenAction.LEFT_UP, gesture.release(750L))
    }

    @Test fun eachPressIsIndependentOfThePreviousTap() {
        gesture.press(50L, scroll = false)
        assertEquals(PenAction.LEFT_CLICK, gesture.release(100L))
        gesture.press(180L, scroll = false)
        assertFalse(gesture.press(450L, scroll = false))
        assertEquals(PenAction.RIGHT_CLICK, gesture.release(680L))
    }

    @Test fun movementInScrollModeEnablesScrollingWithoutLeftDrag() {
        gesture.press(50L, scroll = true)
        assertFalse(gesture.allowsScrollGesture)
        assertEquals(PenMotion.MOVE, gesture.motion(0f, .10f, tuning))
        assertTrue(gesture.allowsScrollGesture)
        assertEquals(PenAction.NONE, gesture.release(600L))
    }

    @Test fun stillPressesInScrollModeAllowBothMouseClicks() {
        gesture.press(50L, scroll = true)
        assertEquals(PenAction.LEFT_CLICK, gesture.release(100L))
        gesture.press(200L, scroll = true)
        assertEquals(PenAction.RIGHT_CLICK, gesture.release(710L))
    }

    @Test fun resetCancelsThePendingClick() {
        gesture.press(0L, scroll = false)
        gesture.reset()
        assertFalse(gesture.isPressed)
        assertEquals(PenAction.NONE, gesture.release(750L))
    }
}
