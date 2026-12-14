package vn.spenairmouse.dex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AngularSweepTest {
    private val tuning = MotionTuning(1f, 0f, .01f, biasX = .01f)

    @Test fun measuresEitherDirectionUsingNetFilteredDisplacement() {
        val sweep = AngularSweep()
        sweep.add(.5f, 0f, tuning)
        assertNull(sweep.measuredSpan())
        sweep.start()
        repeat(10) { sweep.add(-.1f, 0f, tuning) }
        assertEquals(1f, sweep.measuredSpan()!!, .001f)
    }

    @Test fun rejectsBacktrackingOrVerticalMovement() {
        val sweep = AngularSweep()
        sweep.start()
        repeat(5) { sweep.add(.18f, .5f, tuning) }
        repeat(3) { sweep.add(-.12f, .5f, tuning) }
        assertNull(sweep.measuredSpan())
    }
}
