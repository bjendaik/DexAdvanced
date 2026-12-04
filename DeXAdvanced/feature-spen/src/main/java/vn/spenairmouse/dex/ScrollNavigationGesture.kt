package vn.spenairmouse.dex

import kotlin.math.abs

internal enum class ScrollMotion { WAIT, VERTICAL, BACK, NEXT }

internal class ScrollNavigationGesture {
    private enum class Direction { UNDECIDED, VERTICAL, HORIZONTAL, SENT }
    private var direction = Direction.UNDECIDED
    private var xTotal = 0f
    private var yTotal = 0f

    fun move(x: Float, y: Float, tuning: MotionTuning): ScrollMotion {
        if (direction == Direction.SENT) return ScrollMotion.WAIT
        if (direction == Direction.VERTICAL) return ScrollMotion.VERTICAL

        xTotal += removeDeadZone(x - tuning.biasX, tuning.deadZone)
        yTotal += removeDeadZone(y - tuning.biasY, tuning.deadZone)
        if (direction == Direction.UNDECIDED && maxOf(abs(xTotal), abs(yTotal)) >= 0.045f) {
            direction = if (abs(xTotal) >= abs(yTotal) * 1.5f) Direction.HORIZONTAL else Direction.VERTICAL
        }
        if (direction == Direction.VERTICAL) return ScrollMotion.VERTICAL
        val swipeThreshold = if (tuning.sweep90 > 0f) {
            (tuning.sweep90 * 0.20f).coerceIn(0.055f, 2f)
        } else 0.18f
        if (direction == Direction.HORIZONTAL && abs(xTotal) >= swipeThreshold) {
            direction = Direction.SENT
            return if (xTotal < 0f) ScrollMotion.BACK else ScrollMotion.NEXT
        }
        return ScrollMotion.WAIT
    }

    fun reset() {
        direction = Direction.UNDECIDED
        xTotal = 0f
        yTotal = 0f
    }
}
