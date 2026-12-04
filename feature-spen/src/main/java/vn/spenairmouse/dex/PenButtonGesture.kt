package vn.spenairmouse.dex

import kotlin.math.abs

internal enum class PenAction { NONE, LEFT_CLICK, LEFT_UP, RIGHT_CLICK }
internal enum class PenMotion { WAIT, MOVE, START_DRAG }

internal class PenButtonGesture {
    private enum class State { UP, POINTER_PRESS, SCROLL_PRESS, DRAGGING, SCROLLING }
    private var state = State.UP
    private var pressedAt = 0L
    private var displacementX = 0f
    private var displacementY = 0f

    val isPressed: Boolean get() = state != State.UP
    val allowsScrollGesture: Boolean get() = state == State.SCROLLING

    fun press(now: Long, scroll: Boolean): Boolean {
        if (isPressed) return false
        state = if (scroll) State.SCROLL_PRESS else State.POINTER_PRESS
        pressedAt = now
        displacementX = 0f
        displacementY = 0f
        return true
    }

    fun motion(x: Float, y: Float, tuning: MotionTuning): PenMotion {
        if (state != State.POINTER_PRESS && state != State.SCROLL_PRESS) return PenMotion.MOVE
        displacementX += removeDeadZone(x - tuning.biasX, tuning.deadZone)
        displacementY += removeDeadZone(y - tuning.biasY, tuning.deadZone)
        if (maxOf(abs(displacementX), abs(displacementY)) < MOTION_THRESHOLD) return PenMotion.WAIT
        if (state == State.SCROLL_PRESS) {
            state = State.SCROLLING
            return PenMotion.MOVE
        }
        state = State.DRAGGING
        return PenMotion.START_DRAG
    }

    fun release(now: Long): PenAction {
        val released = state
        state = State.UP
        return when (released) {
            State.DRAGGING -> PenAction.LEFT_UP
            State.POINTER_PRESS, State.SCROLL_PRESS ->
                if (now - pressedAt >= RIGHT_CLICK_MILLIS) PenAction.RIGHT_CLICK else PenAction.LEFT_CLICK
            State.UP, State.SCROLLING -> PenAction.NONE
        }
    }

    fun reset() {
        state = State.UP
    }

    companion object {
        private const val RIGHT_CLICK_MILLIS = 500L
        private const val MOTION_THRESHOLD = 0.028f
    }
}
