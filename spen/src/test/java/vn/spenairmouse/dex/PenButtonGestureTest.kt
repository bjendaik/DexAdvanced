package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PenButtonGestureTest {
    private val gesture = PenButtonGesture()
    private val tuning = MotionTuning(1f, 0f, 0.008f)

    @Test fun singleTapFiresLeftClickOnlyAfterMultiClickWindow() {
        assertEquals(PenMotion.MOVE, gesture.motion(.04f, 0f, tuning))
        val pressed = gesture.press(100L, scroll = false)
        assertTrue(pressed.accepted)
        assertEquals(PenGestureEvent.None, pressed.flushed)

        val released = gesture.release(180L)
        assertEquals(PenGestureEvent.None, released.event)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, released.timeoutDelayMillis)
        assertTrue(gesture.hasPendingMultiClick)

        // Before deadline: nothing fires yet.
        assertEquals(PenGestureEvent.None, gesture.onTimeout(479L))
        // At deadline: single click fires once.
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), gesture.onTimeout(480L))
        assertFalse(gesture.hasPendingMultiClick)
        // Repeated timeout or release produces nothing.
        assertEquals(PenGestureEvent.None, gesture.onTimeout(500L))
        assertEquals(PenGestureEvent.None, gesture.release(500L).event)
    }

    @Test fun doubleTapFiresDoubleClickWithoutFiringSingleClick() {
        assertTrue(gesture.press(100L, scroll = false).accepted)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, gesture.release(170L).timeoutDelayMillis)

        // Second tap within timeout cancels single-click without emitting it.
        val secondPress = gesture.press(260L, scroll = false)
        assertTrue(secondPress.accepted)
        assertEquals(PenGestureEvent.None, secondPress.flushed)

        val secondRelease = gesture.release(330L)
        assertEquals(PenGestureEvent.None, secondRelease.event)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, secondRelease.timeoutDelayMillis)

        // After timeout, only DOUBLE_CLICK fires.
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.DOUBLE_CLICK), gesture.onTimeout(630L))
        assertEquals(PenGestureEvent.None, gesture.onTimeout(900L))
    }

    @Test fun tripleTapFiresToggleScrollImmediatelyWithoutSingleOrDoubleClick() {
        assertTrue(gesture.press(0L, scroll = false).accepted)
        assertEquals(PenGestureEvent.None, gesture.release(60L).event)

        assertTrue(gesture.press(140L, scroll = false).accepted)
        assertEquals(PenGestureEvent.None, gesture.release(200L).event)

        assertTrue(gesture.press(280L, scroll = false).accepted)
        val thirdRelease = gesture.release(340L)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.TOGGLE_SCROLL), thirdRelease.event)
        assertNull(thirdRelease.timeoutDelayMillis)
        assertFalse(gesture.hasPendingMultiClick)

        // No trailing clicks after timeout.
        assertEquals(PenGestureEvent.None, gesture.onTimeout(1_000L))
    }

    @Test fun fourthTapAfterTripleClickStartsAFreshSequence() {
        // Complete triple click first
        gesture.press(0L, scroll = false)
        gesture.release(50L)
        gesture.press(100L, scroll = false)
        gesture.release(150L)
        gesture.press(200L, scroll = false)
        assertEquals(
            PenGestureEvent.Triggered(PenButtonAction.TOGGLE_SCROLL),
            gesture.release(250L).event,
        )

        // 4th tap starts a new single-click sequence
        val fourthPress = gesture.press(320L, scroll = false)
        assertTrue(fourthPress.accepted)
        assertEquals(PenGestureEvent.None, fourthPress.flushed)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, gesture.release(370L).timeoutDelayMillis)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), gesture.onTimeout(670L))
    }

    @Test fun singleTapFiresImmediatelyWhenDoubleAndTripleAreDisabled() {
        val bindings = PenButtonBindings(
            singleClick = PenButtonAction.LEFT_CLICK,
            doubleClick = PenButtonAction.NONE,
            tripleClick = PenButtonAction.NONE,
            longPress = PenButtonAction.RIGHT_CLICK,
        )
        gesture.press(100L, scroll = false, bindings = bindings)
        val released = gesture.release(160L, bindings = bindings)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), released.event)
        assertNull(released.timeoutDelayMillis)
        assertFalse(gesture.hasPendingMultiClick)
    }

    @Test fun doubleTapFiresImmediatelyWhenTripleIsDisabled() {
        val bindings = PenButtonBindings(
            singleClick = PenButtonAction.LEFT_CLICK,
            doubleClick = PenButtonAction.MIDDLE_CLICK,
            tripleClick = PenButtonAction.NONE,
            longPress = PenButtonAction.RIGHT_CLICK,
        )
        gesture.press(0L, scroll = false, bindings = bindings)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, gesture.release(50L, bindings = bindings).timeoutDelayMillis)

        gesture.press(120L, scroll = false, bindings = bindings)
        val secondRelease = gesture.release(170L, bindings = bindings)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.MIDDLE_CLICK), secondRelease.event)
        assertNull(secondRelease.timeoutDelayMillis)
        assertFalse(gesture.hasPendingMultiClick)
    }

    @Test fun pressAfterTimeoutFlushesPreviousTapAndStartsFreshSequence() {
        gesture.press(100L, scroll = false)
        gesture.release(150L) // pending deadline = 450L

        val latePress = gesture.press(500L, scroll = false)
        assertTrue(latePress.accepted)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), latePress.flushed)

        val release = gesture.release(560L)
        assertEquals(PenGestureEvent.None, release.event)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, release.timeoutDelayMillis)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), gesture.onTimeout(860L))
    }

    @Test fun stationaryHoldClicksRightImmediatelyAtThreshold() {
        gesture.press(100L, scroll = false)
        val justShort = gesture.release(599L)
        assertEquals(PenGestureEvent.None, justShort.event)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), gesture.onTimeout(900L))

        gesture.press(1_000L, scroll = false)
        val held = gesture.release(1_500L)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.RIGHT_CLICK), held.event)
        assertNull(held.timeoutDelayMillis)
        assertEquals(PenGestureEvent.None, gesture.release(1_501L).event)
    }

    @Test fun tapFollowedByLongPressIsNotConfusedWithDoubleClick() {
        gesture.press(0L, scroll = false)
        assertEquals(PenButtonGesture.MULTI_CLICK_TIMEOUT_MILLIS, gesture.release(70L).timeoutDelayMillis)

        // Second press arrives within multi-click window, then held >= 500ms
        val secondPress = gesture.press(160L, scroll = false)
        assertTrue(secondPress.accepted)
        assertEquals(PenGestureEvent.None, secondPress.flushed)

        val longRelease = gesture.release(700L)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.RIGHT_CLICK), longRelease.event)
        assertNull(longRelease.timeoutDelayMillis)
        assertFalse(gesture.hasPendingMultiClick)
        assertEquals(PenGestureEvent.None, gesture.onTimeout(1_200L))
    }

    @Test fun smallJitterDuringHoldStillAllowsLongPress() {
        gesture.press(0L, scroll = false)
        repeat(20) {
            assertEquals(PenMotion.WAIT, gesture.motion(.006f, -.006f, tuning))
        }
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.RIGHT_CLICK), gesture.release(650L).event)
    }

    @Test fun movingWhilePressedStartsLeftDragOnlyOnce() {
        gesture.press(0L, scroll = false)
        assertEquals(PenMotion.START_DRAG, gesture.motion(.05f, .01f, tuning))
        assertEquals(PenMotion.MOVE, gesture.motion(.05f, .02f, tuning))
        assertEquals(PenGestureEvent.DragEnd, gesture.release(750L).event)
    }

    @Test fun movementStillStartsLeftDragAfterHoldingStationary() {
        gesture.press(0L, scroll = false)
        assertEquals(PenMotion.WAIT, gesture.motion(0f, 0f, tuning))
        assertEquals(PenMotion.START_DRAG, gesture.motion(0f, -.05f, tuning))
        assertEquals(PenGestureEvent.DragEnd, gesture.release(1_100L).event)
    }

    @Test fun slowMovementAccumulatesIntoLeftDrag() {
        gesture.press(0L, scroll = false)
        repeat(6) {
            assertEquals(PenMotion.WAIT, gesture.motion(.012f, 0f, tuning))
        }
        assertEquals(PenMotion.START_DRAG, gesture.motion(.013f, 0f, tuning))
        assertEquals(PenGestureEvent.DragEnd, gesture.release(750L).event)
    }

    @Test fun tapFollowedByDragDoesNotEmitStrayMultiClick() {
        gesture.press(0L, scroll = false)
        gesture.release(60L)

        gesture.press(140L, scroll = false)
        assertEquals(PenMotion.START_DRAG, gesture.motion(.06f, 0f, tuning))
        val endDrag = gesture.release(500L)
        assertEquals(PenGestureEvent.DragEnd, endDrag.event)
        assertNull(endDrag.timeoutDelayMillis)
        assertEquals(PenGestureEvent.None, gesture.onTimeout(1_000L))
    }

    @Test fun movementInScrollModeEnablesScrollingWithoutLeftDrag() {
        gesture.press(50L, scroll = true)
        assertFalse(gesture.allowsScrollGesture)
        assertEquals(PenMotion.MOVE, gesture.motion(0f, .10f, tuning))
        assertTrue(gesture.allowsScrollGesture)
        assertEquals(PenGestureEvent.None, gesture.release(600L).event)
    }

    @Test fun stationaryPressesInScrollModeSupportAllConfiguredButtonActions() {
        // Single click
        gesture.press(50L, scroll = true)
        gesture.release(100L)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.LEFT_CLICK), gesture.onTimeout(400L))

        // Triple click to exit scroll mode
        gesture.press(500L, scroll = true)
        gesture.release(550L)
        gesture.press(620L, scroll = true)
        gesture.release(670L)
        gesture.press(740L, scroll = true)
        assertEquals(
            PenGestureEvent.Triggered(PenButtonAction.TOGGLE_SCROLL),
            gesture.release(790L).event,
        )

        // Long press
        gesture.press(900L, scroll = true)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.RIGHT_CLICK), gesture.release(1_410L).event)
    }

    @Test fun customButtonBindingsExecuteMappedActions() {
        val custom = PenButtonBindings(
            singleClick = PenButtonAction.MIDDLE_CLICK,
            doubleClick = PenButtonAction.BACK,
            tripleClick = PenButtonAction.FORWARD,
            longPress = PenButtonAction.TOGGLE_SCROLL,
        )
        // Single -> MIDDLE_CLICK
        gesture.press(0L, scroll = false, bindings = custom)
        gesture.release(50L, bindings = custom)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.MIDDLE_CLICK), gesture.onTimeout(350L, bindings = custom))

        // Double -> BACK
        gesture.press(500L, scroll = false, bindings = custom)
        gesture.release(540L, bindings = custom)
        gesture.press(600L, scroll = false, bindings = custom)
        gesture.release(640L, bindings = custom)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.BACK), gesture.onTimeout(940L, bindings = custom))

        // Triple -> FORWARD
        gesture.press(1_000L, scroll = false, bindings = custom)
        gesture.release(1_040L, bindings = custom)
        gesture.press(1_100L, scroll = false, bindings = custom)
        gesture.release(1_140L, bindings = custom)
        gesture.press(1_200L, scroll = false, bindings = custom)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.FORWARD), gesture.release(1_240L, bindings = custom).event)

        // Long press -> TOGGLE_SCROLL
        gesture.press(1_500L, scroll = false, bindings = custom)
        assertEquals(PenGestureEvent.Triggered(PenButtonAction.TOGGLE_SCROLL), gesture.release(2_050L, bindings = custom).event)
    }

    @Test fun disconnectResetCancelsPendingMultiClickAndActivePress() {
        // Disconnect while waiting for multi-click timeout
        gesture.press(0L, scroll = false)
        gesture.release(60L)
        assertTrue(gesture.hasPendingMultiClick)
        gesture.reset()
        assertFalse(gesture.hasPendingMultiClick)
        assertEquals(PenGestureEvent.None, gesture.onTimeout(500L))

        // Disconnect while pressed / dragging
        gesture.press(600L, scroll = false)
        gesture.motion(.05f, 0f, tuning)
        gesture.reset()
        assertFalse(gesture.isPressed)
        assertEquals(PenGestureEvent.None, gesture.release(1_200L).event)
    }
}
