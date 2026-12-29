package vn.spenairmouse.dex

import kotlin.math.abs

internal enum class PenMotion { WAIT, MOVE, START_DRAG }

internal sealed interface PenGestureEvent {
    data object None : PenGestureEvent
    data object DragEnd : PenGestureEvent
    data class Triggered(val action: PenButtonAction) : PenGestureEvent
}

internal data class PenPressResult(
    val accepted: Boolean,
    val flushed: PenGestureEvent = PenGestureEvent.None,
)

internal data class PenReleaseResult(
    val event: PenGestureEvent = PenGestureEvent.None,
    val timeoutDelayMillis: Long? = null,
)

/**
 * State machine translating S Pen button down/up events and motion into:
 * - Single, double, and triple clicks (disambiguated cleanly without dual firing)
 * - Stationary long press (never confused with multi-click)
 * - Press-and-move drag & drop in pointer mode
 * - Press-and-move vertical scroll / horizontal navigation in scroll mode
 */
internal class PenButtonGesture {
    private enum class State { UP, POINTER_PRESS, SCROLL_PRESS, DRAGGING, SCROLLING }

    private var state = State.UP
    private var pressedAt = 0L
    private var displacementX = 0f
    private var displacementY = 0f
    private var activePriorTaps = 0
    private var pendingTaps = 0
    private var pendingDeadline = 0L

    val isPressed: Boolean get() = state != State.UP
    val allowsScrollGesture: Boolean get() = state == State.SCROLLING
    val hasPendingMultiClick: Boolean get() = pendingTaps > 0

    fun press(
        now: Long,
        scroll: Boolean,
        bindings: PenButtonBindings = PenButtonBindings.DEFAULT,
    ): PenPressResult {
        if (isPressed) return PenPressResult(accepted = false)
        var flushed: PenGestureEvent = PenGestureEvent.None
        if (pendingTaps > 0) {
            if (now >= pendingDeadline) {
                flushed = resolvePending(bindings)
                activePriorTaps = 0
            } else {
                activePriorTaps = pendingTaps
                pendingTaps = 0
                pendingDeadline = 0L
            }
        } else {
            activePriorTaps = 0
        }
        state = if (scroll) State.SCROLL_PRESS else State.POINTER_PRESS
        pressedAt = now
        displacementX = 0f
        displacementY = 0f
        return PenPressResult(accepted = true, flushed = flushed)
    }

    fun motion(x: Float, y: Float, tuning: MotionTuning): PenMotion {
        if (state != State.POINTER_PRESS && state != State.SCROLL_PRESS) return PenMotion.MOVE
        displacementX += removeDeadZone(x - tuning.biasX, tuning.deadZone)
        displacementY += removeDeadZone(y - tuning.biasY, tuning.deadZone)
        if (maxOf(abs(displacementX), abs(displacementY)) < MOTION_THRESHOLD) return PenMotion.WAIT
        activePriorTaps = 0
        pendingTaps = 0
        pendingDeadline = 0L
        if (state == State.SCROLL_PRESS) {
            state = State.SCROLLING
            return PenMotion.MOVE
        }
        state = State.DRAGGING
        return PenMotion.START_DRAG
    }

    fun release(
        now: Long,
        bindings: PenButtonBindings = PenButtonBindings.DEFAULT,
    ): PenReleaseResult {
        val released = state
        val priorTaps = activePriorTaps
        state = State.UP
        activePriorTaps = 0
        return when (released) {
            State.DRAGGING -> PenReleaseResult(PenGestureEvent.DragEnd)
            State.UP, State.SCROLLING -> PenReleaseResult(PenGestureEvent.None)
            State.POINTER_PRESS, State.SCROLL_PRESS -> {
                if (now - pressedAt >= LONG_PRESS_MILLIS) {
                    pendingTaps = 0
                    pendingDeadline = 0L
                    PenReleaseResult(triggeredOrNone(bindings.longPress))
                } else {
                    when (priorTaps + 1) {
                        1 -> {
                            val needsMultiWindow =
                                bindings.doubleClick != PenButtonAction.NONE ||
                                    bindings.tripleClick != PenButtonAction.NONE
                            if (!needsMultiWindow) {
                                PenReleaseResult(triggeredOrNone(bindings.singleClick))
                            } else {
                                pendingTaps = 1
                                pendingDeadline = now + MULTI_CLICK_TIMEOUT_MILLIS
                                PenReleaseResult(PenGestureEvent.None, MULTI_CLICK_TIMEOUT_MILLIS)
                            }
                        }
                        2 -> {
                            val needsTripleWindow = bindings.tripleClick != PenButtonAction.NONE
                            if (!needsTripleWindow) {
                                PenReleaseResult(triggeredOrNone(bindings.doubleClick))
                            } else {
                                pendingTaps = 2
                                pendingDeadline = now + MULTI_CLICK_TIMEOUT_MILLIS
                                PenReleaseResult(PenGestureEvent.None, MULTI_CLICK_TIMEOUT_MILLIS)
                            }
                        }
                        else -> {
                            pendingTaps = 0
                            pendingDeadline = 0L
                            PenReleaseResult(triggeredOrNone(bindings.tripleClick))
                        }
                    }
                }
            }
        }
    }

    fun onTimeout(
        now: Long,
        bindings: PenButtonBindings = PenButtonBindings.DEFAULT,
    ): PenGestureEvent {
        if (isPressed || pendingTaps == 0 || now < pendingDeadline) return PenGestureEvent.None
        return resolvePending(bindings)
    }

    fun reset() {
        state = State.UP
        pressedAt = 0L
        displacementX = 0f
        displacementY = 0f
        activePriorTaps = 0
        pendingTaps = 0
        pendingDeadline = 0L
    }

    private fun resolvePending(bindings: PenButtonBindings): PenGestureEvent {
        val count = pendingTaps
        pendingTaps = 0
        pendingDeadline = 0L
        val action = when (count) {
            1 -> bindings.singleClick
            2 -> bindings.doubleClick
            else -> PenButtonAction.NONE
        }
        return triggeredOrNone(action)
    }

    private fun triggeredOrNone(action: PenButtonAction): PenGestureEvent =
        if (action == PenButtonAction.NONE) PenGestureEvent.None else PenGestureEvent.Triggered(action)

    companion object {
        const val LONG_PRESS_MILLIS = 500L
        const val MULTI_CLICK_TIMEOUT_MILLIS = 300L
        private const val MOTION_THRESHOLD = 0.028f
    }
}
