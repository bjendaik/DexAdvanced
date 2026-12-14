package vn.spenairmouse.dex

import kotlin.math.abs

internal class AngularSweep {
    var started = false
        private set
    private var horizontal = 0f
    private var horizontalTravel = 0f
    private var vertical = 0f
    private var samples = 0

    fun start() {
        started = true
    }

    fun add(x: Float, y: Float, tuning: MotionTuning) {
        if (!started) return
        val dx = removeDeadZone(x - tuning.biasX, tuning.deadZone)
        horizontal += dx
        horizontalTravel += abs(dx)
        vertical += removeDeadZone(y - tuning.biasY, tuning.deadZone)
        if (dx != 0f) samples++
    }

    fun measuredSpan(): Float? {
        val span = abs(horizontal)
        return span.takeIf {
            samples >= 3 && span in 0.06f..180f &&
                span >= horizontalTravel * 0.65f && span >= abs(vertical) * 1.5f
        }
    }
}
