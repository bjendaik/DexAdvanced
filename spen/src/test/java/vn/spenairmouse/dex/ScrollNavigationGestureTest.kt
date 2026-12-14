package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollNavigationGestureTest {
    private val gesture = ScrollNavigationGesture()
    private val tuning = MotionTuning(1f, 0f, 0f, sweep90 = 1f)

    @Test fun swipingEmitsOneBackOrNextPerHold() {
        assertEquals(ScrollMotion.WAIT, gesture.move(-.1f, 0f, tuning))
        assertEquals(ScrollMotion.BACK, gesture.move(-.12f, 0f, tuning))
        assertEquals(ScrollMotion.WAIT, gesture.move(-.9f, 0f, tuning))
        gesture.reset()
        assertEquals(ScrollMotion.NEXT, gesture.move(.32f, .04f, tuning))
    }

    @Test fun aVerticalGestureContinuesScrollingDespiteHorizontalJitter() {
        assertEquals(ScrollMotion.VERTICAL, gesture.move(.01f, -.11f, tuning))
        assertEquals(ScrollMotion.VERTICAL, gesture.move(.25f, -.12f, tuning))
    }
}
