package com.dexadvanced.gamemapper

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Pure, deterministic multi-touch pointer dispatcher and input mapping engine.
 *
 * Architectural guarantees:
 * - Independent pointer IDs per function (`0` = WASD, `1` = Look, `2..7` = Tap/Hold, `8..9` = Swipe).
 * - Strict Android MotionEvent ordering (`ACTION_DOWN`, `ACTION_POINTER_DOWN`, `ACTION_MOVE`,
 *   `ACTION_POINTER_UP`, `ACTION_UP`, `ACTION_CANCEL`) preserving consistent `downTimeMs`.
 * - Releasing one key/button lifts ONLY that pointer without interrupting other active touches.
 * - Zero auto-fire, zero macro loops, zero key-repeat echo.
 * - Complete cleanup (`ACTION_CANCEL` + cancel scheduled tasks) on stop, pause, focus loss, or display disconnect.
 */
class MultiTouchEngine(
    private val emitter: TouchEmitter,
    private val scheduler: EngineScheduler,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val callbacks: EngineCallbacks = EngineCallbacks.NOOP,
) {
    companion object {
        // Standard Android MotionEvent constants (copied as ints so JVM unit tests run without Android runtime).
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6
        const val ACTION_POINTER_INDEX_SHIFT = 8

        const val POINTER_ID_WASD = 0
        const val POINTER_ID_LOOK = 1
        val TAP_HOLD_POINTER_IDS = 2..7
        val SWIPE_POINTER_IDS = 8..9

        const val LOOK_BASE_GAIN = 1.6f
        const val LOOK_IDLE_RELEASE_MS = 160L
        const val SWIPE_STEP_MS = 16L
        const val MAX_CONSECUTIVE_MOVE_FAILURES = 3
    }

    data class TouchPointer(
        val id: Int,
        val x: Float,
        val y: Float,
        val pressure: Float = 1f,
    )

    data class TouchEventFrame(
        val downTimeMs: Long,
        val eventTimeMs: Long,
        val action: Int,
        val pointers: List<TouchPointer>,
    )

    fun interface TouchEmitter {
        fun emit(frame: TouchEventFrame): Boolean
    }

    interface CancellableTask {
        fun cancel()
    }

    interface EngineScheduler {
        fun scheduleDelayed(delayMs: Long, action: Runnable): CancellableTask
    }

    interface EngineCallbacks {
        fun onMappingEnabledChanged(enabled: Boolean) {}
        fun onCursorReleasedChanged(released: Boolean) {}
        fun onPointerCountChanged(activeCount: Int) {}

        companion object {
            val NOOP = object : EngineCallbacks {}
        }
    }

    private data class ActivePointer(
        val id: Int,
        var x: Float,
        var y: Float,
    )

    private class ActiveSwipe(
        val controlId: String,
        val pointerId: Int,
        var pendingTask: CancellableTask? = null,
    )

    private val lock = Any()

    // Configuration & runtime bounds
    private var profile: GameProfile? = null
    private var bounds: GameBounds? = null
    private var sessionActive: Boolean = false
    private var editingPaused: Boolean = false
    private var focusValid: Boolean = false
    private var mappingEnabledByUser: Boolean = true
    private var cursorReleasedByUser: Boolean = false

    // Active pointer table (ordered by insertion, consistent pointer IDs)
    private val activePointers = ArrayList<ActivePointer>(10)
    private var currentDownTimeMs: Long = 0L
    private var consecutiveMoveFailures: Int = 0
    private var matchedMappingEventCount: Long = 0L

    // Pressed physical key/button tracking (prevents repeat/echo bugs)
    private val pressedEvdevCodes = HashSet<Int>()

    // Per-function state
    private var wasdUp = false
    private var wasdDown = false
    private var wasdLeft = false
    private var wasdRight = false

    private val tapHoldPointers = LinkedHashMap<String, Int>() // controlId -> pointerId
    private val activeSwipes = LinkedHashMap<String, ActiveSwipe>() // controlId -> ActiveSwipe

    private var lookActive = false
    private var lookX = 0f
    private var lookY = 0f
    private var lookIdleTask: CancellableTask? = null

    fun configureSession(
        profile: GameProfile,
        bounds: GameBounds?,
        focusValid: Boolean,
        preserveUserFlags: Boolean = false,
    ) {
        synchronized(lock) {
            val previousProfileId = this.profile?.id
            this.profile = profile
            this.bounds = bounds
            this.focusValid = focusValid
            this.sessionActive = true
            if (!preserveUserFlags || previousProfileId != profile.id) {
                this.mappingEnabledByUser = true
                this.cursorReleasedByUser = false
                this.editingPaused = false
                this.matchedMappingEventCount = 0L
                this.consecutiveMoveFailures = 0
            }
            if (!isTranslationPermittedLocked()) {
                releaseAllLocked()
            }
        }
    }

    fun updateProfile(profile: GameProfile) {
        synchronized(lock) {
            val oldControls = this.profile?.controls
            this.profile = profile
            // If control layout changed while touches were active, cleanly release to avoid stale pointers.
            if (oldControls != profile.controls) {
                releaseAllLocked()
            }
        }
    }

    fun updateBoundsAndFocus(newBounds: GameBounds?, focused: Boolean) {
        synchronized(lock) {
            val prevBounds = this.bounds
            this.bounds = newBounds
            this.focusValid = focused
            if (!isTranslationPermittedLocked()) {
                releaseAllLocked()
            } else if (prevBounds != null && newBounds != null && prevBounds.contentBounds != newBounds.contentBounds) {
                // Window moved or resized: re-anchor active touches safely.
                releaseAllLocked()
            }
        }
    }

    fun setEditingPaused(paused: Boolean) {
        synchronized(lock) {
            if (editingPaused == paused) return
            editingPaused = paused
            if (paused) {
                releaseAllLocked()
            }
        }
    }

    fun setCursorReleasedManually(released: Boolean) {
        var changed = false
        synchronized(lock) {
            if (cursorReleasedByUser != released) {
                cursorReleasedByUser = released
                changed = true
                if (released) {
                    releaseMouseMappedPointersLocked()
                }
            }
        }
        if (changed) callbacks.onCursorReleasedChanged(released)
    }

    /**
     * Recovers safely from Linux evdev `SYN_DROPPED` (input queue overflow) or device disconnect
     * so no held key, joystick direction, or touch pointer can ever remain stuck.
     */
    fun onInputSyncDropped() {
        synchronized(lock) {
            pressedEvdevCodes.clear()
            releaseAllLocked()
        }
    }

    fun stopSession() {
        synchronized(lock) {
            sessionActive = false
            focusValid = false
            editingPaused = false
            pressedEvdevCodes.clear()
            releaseAllLocked()
        }
    }

    fun activeTouchCount(): Int = synchronized(lock) { activePointers.size }
    fun isMappingEnabledByUser(): Boolean = synchronized(lock) { mappingEnabledByUser }
    fun isCursorReleasedByUser(): Boolean = synchronized(lock) { cursorReleasedByUser }
    fun isEditingPaused(): Boolean = synchronized(lock) { editingPaused }
    fun matchedMappingEventCount(): Long = synchronized(lock) { matchedMappingEventCount }

    /**
     * Handles a physical keyboard key or mouse button event (from evdev `EV_KEY`).
     * [value]: `1` = press, `0` = release, `2` = key repeat (ignored intentionally).
     */
    fun onEvdevKeyOrButton(evdevCode: Int, value: Int) {
        // Ignore auto-repeat (value == 2) so no auto-fire or duplicate down events ever happen.
        if (value != 0 && value != 1) return
        val isDown = value == 1
        var notifyMappingEnabled: Boolean? = null
        var notifyCursorReleased: Boolean? = null

        synchronized(lock) {
            if (!sessionActive) return
            val currentProfile = profile ?: return

            if (isDown) {
                if (!pressedEvdevCodes.add(evdevCode)) {
                    // Already physically pressed; ignore duplicate down.
                    return
                }
            } else {
                pressedEvdevCodes.remove(evdevCode)
            }

            // 1. Emergency cursor release (F9) always works while session is running and not editing;
            //    re-locking cursor or toggling mapping (F8) requires game focus.
            if (!editingPaused) {
                if (evdevCode == currentProfile.releaseCursorShortcut.evdevCode) {
                    if (isDown && (!cursorReleasedByUser || focusValid)) {
                        matchedMappingEventCount++
                        cursorReleasedByUser = !cursorReleasedByUser
                        if (cursorReleasedByUser) {
                            releaseMouseMappedPointersLocked()
                        }
                        notifyCursorReleased = cursorReleasedByUser
                    }
                    return@synchronized
                }
                if (focusValid && evdevCode == currentProfile.toggleShortcut.evdevCode) {
                    if (isDown) {
                        matchedMappingEventCount++
                        mappingEnabledByUser = !mappingEnabledByUser
                        if (!mappingEnabledByUser) {
                            releaseAllLocked()
                        }
                        notifyMappingEnabled = mappingEnabledByUser
                    }
                    return@synchronized
                }
            }

            // Always allow key UP to release an active control even if mapping was just paused/resized.
            if (!isDown) {
                handleReleaseForCodeLocked(currentProfile, evdevCode)
                return
            }

            if (!isTranslationPermittedLocked()) return

            val isMouseButton = evdevCode >= InputBindings.EVDEV_BTN_LEFT && evdevCode <= InputBindings.EVDEV_BTN_EXTRA
            if (isMouseButton && cursorReleasedByUser) {
                // Cursor was released by user: pause mouse mapping safely without auto-reactivating.
                return
            }

            handlePressForCodeLocked(currentProfile, evdevCode)
        }

        notifyMappingEnabled?.let { callbacks.onMappingEnabledChanged(it) }
        notifyCursorReleased?.let { callbacks.onCursorReleasedChanged(it) }
    }

    /** Handles accumulated relative mouse delta `(dx, dy)` from one `EV_SYN` packet. */
    fun onRelativeMouseMove(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        synchronized(lock) {
            if (!isTranslationPermittedLocked()) return
            if (cursorReleasedByUser) return
            val currentProfile = profile ?: return
            val currentBounds = bounds ?: return
            val lookControl = currentProfile.controls.firstOrNull { it is MappingControl.Look } as? MappingControl.Look
                ?: return
            val region = GameCoordinateMapper.lookRegionToPixels(currentBounds, lookControl) ?: return

            matchedMappingEventCount++

            val gain = GameMapperConstants.clampSensitivity(currentProfile.mouseSensitivity) *
                lookControl.sensitivityMultiplier.coerceIn(
                    GameMapperConstants.MIN_LOOK_MULTIPLIER,
                    GameMapperConstants.MAX_LOOK_MULTIPLIER,
                ) * LOOK_BASE_GAIN

            val stepX = dx * gain
            val stepY = dy * gain

            if (!lookActive) {
                lookX = region.centerX
                lookY = region.centerY
                if (pointerDownLocked(POINTER_ID_LOOK, lookX, lookY)) {
                    lookActive = true
                } else {
                    return
                }
            }

            val nextX = lookX + stepX
            val nextY = lookY + stepY
            val outOfBounds = nextX < region.left || nextX > region.right ||
                nextY < region.top || nextY > region.bottom

            if (outOfBounds) {
                // Clamp final point at boundary, cleanly lift ONLY the Look pointer, re-center,
                // and apply ONLY the bounded remainder delta so there is zero double-step camera jump.
                val edgeX = nextX.coerceIn(region.left, region.right)
                val edgeY = nextY.coerceIn(region.top, region.bottom)
                val remX = nextX - edgeX
                val remY = nextY - edgeY
                if (abs(edgeX - lookX) >= 0.5f || abs(edgeY - lookY) >= 0.5f) {
                    pointerMoveLocked(POINTER_ID_LOOK, edgeX, edgeY)
                }
                pointerUpLocked(POINTER_ID_LOOK)
                lookActive = false

                lookX = region.centerX
                lookY = region.centerY
                if (pointerDownLocked(POINTER_ID_LOOK, lookX, lookY)) {
                    lookActive = true
                    if (abs(remX) >= 0.5f || abs(remY) >= 0.5f) {
                        val maxStepX = region.width * 0.4f
                        val maxStepY = region.height * 0.4f
                        lookX = (lookX + remX.coerceIn(-maxStepX, maxStepX)).coerceIn(region.left, region.right)
                        lookY = (lookY + remY.coerceIn(-maxStepY, maxStepY)).coerceIn(region.top, region.bottom)
                        pointerMoveLocked(POINTER_ID_LOOK, lookX, lookY)
                    }
                }
            } else {
                lookX = nextX
                lookY = nextY
                pointerMoveLocked(POINTER_ID_LOOK, lookX, lookY)
            }

            // Reschedule one-shot idle release so no finger remains stuck when the mouse stops moving.
            lookIdleTask?.cancel()
            lookIdleTask = scheduler.scheduleDelayed(LOOK_IDLE_RELEASE_MS) {
                synchronized(lock) {
                    if (lookActive) {
                        pointerUpLocked(POINTER_ID_LOOK)
                        lookActive = false
                    }
                    lookIdleTask = null
                }
            }
        }
    }

    private fun isTranslationPermittedLocked(): Boolean {
        val currentBounds = bounds ?: return false
        return sessionActive && focusValid && mappingEnabledByUser && !editingPaused && currentBounds.isReliable
    }

    private fun handlePressForCodeLocked(currentProfile: GameProfile, evdevCode: Int) {
        val currentBounds = bounds ?: return
        var matchedAny = false
        for (control in currentProfile.controls) {
            when (control) {
                is MappingControl.Wasd -> {
                    var changed = false
                    if (control.keyUp.evdevCode == evdevCode) { wasdUp = true; changed = true }
                    if (control.keyDown.evdevCode == evdevCode) { wasdDown = true; changed = true }
                    if (control.keyLeft.evdevCode == evdevCode) { wasdLeft = true; changed = true }
                    if (control.keyRight.evdevCode == evdevCode) { wasdRight = true; changed = true }
                    if (changed) {
                        matchedAny = true
                        updateWasdLocked(control, currentBounds)
                    }
                }
                is MappingControl.TapHold -> {
                    if (control.binding.evdevCode == evdevCode && !tapHoldPointers.containsKey(control.id)) {
                        matchedAny = true
                        val pt = GameCoordinateMapper.toDisplayPixels(currentBounds, control.centerX, control.centerY)
                            ?: continue
                        val pid = allocatePointerIdLocked(TAP_HOLD_POINTER_IDS) ?: continue
                        if (pointerDownLocked(pid, pt.x, pt.y)) {
                            tapHoldPointers[control.id] = pid
                        }
                    }
                }
                is MappingControl.Swipe -> {
                    if (control.binding.evdevCode == evdevCode && !activeSwipes.containsKey(control.id)) {
                        matchedAny = true
                        startSingleSwipeLocked(control, currentBounds)
                    }
                }
                is MappingControl.Look -> Unit
            }
        }
        if (matchedAny) matchedMappingEventCount++
    }

    private fun handleReleaseForCodeLocked(currentProfile: GameProfile, evdevCode: Int) {
        val currentBounds = bounds
        var matchedAny = false
        for (control in currentProfile.controls) {
            when (control) {
                is MappingControl.Wasd -> {
                    var changed = false
                    if (control.keyUp.evdevCode == evdevCode && wasdUp) { wasdUp = false; changed = true }
                    if (control.keyDown.evdevCode == evdevCode && wasdDown) { wasdDown = false; changed = true }
                    if (control.keyLeft.evdevCode == evdevCode && wasdLeft) { wasdLeft = false; changed = true }
                    if (control.keyRight.evdevCode == evdevCode && wasdRight) { wasdRight = false; changed = true }
                    if (changed) {
                        matchedAny = true
                        if (currentBounds != null && isTranslationPermittedLocked()) {
                            updateWasdLocked(control, currentBounds)
                        } else if (!wasdUp && !wasdDown && !wasdLeft && !wasdRight) {
                            pointerUpLocked(POINTER_ID_WASD)
                        }
                    }
                }
                is MappingControl.TapHold -> {
                    if (control.binding.evdevCode == evdevCode) {
                        val pid = tapHoldPointers.remove(control.id)
                        if (pid != null) {
                            matchedAny = true
                            pointerUpLocked(pid)
                        }
                    }
                }
                is MappingControl.Swipe, is MappingControl.Look -> Unit
            }
        }
        if (matchedAny) matchedMappingEventCount++
    }

    private fun updateWasdLocked(control: MappingControl.Wasd, currentBounds: GameBounds) {
        val vx = (if (wasdRight) 1f else 0f) - (if (wasdLeft) 1f else 0f)
        val vy = (if (wasdDown) 1f else 0f) - (if (wasdUp) 1f else 0f)

        if (vx == 0f && vy == 0f) {
            pointerUpLocked(POINTER_ID_WASD)
            return
        }

        val center = GameCoordinateMapper.toDisplayPixels(currentBounds, control.centerX, control.centerY) ?: return
        val radiusPx = GameCoordinateMapper.radiusToPixels(currentBounds, control.radiusNorm)
        val len = hypot(vx.toDouble(), vy.toDouble()).toFloat().coerceAtLeast(1f)
        val nx = vx / len
        val ny = vy / len
        val targetX = (center.x + nx * radiusPx).coerceIn(
            (currentBounds.contentBounds.left + 1).toFloat(),
            (currentBounds.contentBounds.right - 1).toFloat().coerceAtLeast((currentBounds.contentBounds.left + 1).toFloat()),
        )
        val targetY = (center.y + ny * radiusPx).coerceIn(
            (currentBounds.contentBounds.top + 1).toFloat(),
            (currentBounds.contentBounds.bottom - 1).toFloat().coerceAtLeast((currentBounds.contentBounds.top + 1).toFloat()),
        )

        val existing = activePointers.firstOrNull { it.id == POINTER_ID_WASD }
        if (existing == null) {
            // Anchor at joystick center first so games with floating/dynamic joysticks detect direction cleanly.
            if (pointerDownLocked(POINTER_ID_WASD, center.x, center.y)) {
                pointerMoveLocked(POINTER_ID_WASD, targetX, targetY)
            }
        } else {
            pointerMoveLocked(POINTER_ID_WASD, targetX, targetY)
        }
    }

    private fun startSingleSwipeLocked(control: MappingControl.Swipe, currentBounds: GameBounds) {
        val startPt = GameCoordinateMapper.toDisplayPixels(currentBounds, control.startX, control.startY) ?: return
        val endPt = GameCoordinateMapper.toDisplayPixels(currentBounds, control.endX, control.endY) ?: return
        val pid = allocatePointerIdLocked(SWIPE_POINTER_IDS) ?: return
        if (!pointerDownLocked(pid, startPt.x, startPt.y)) return

        val duration = control.durationMs.coerceIn(
            GameMapperConstants.MIN_SWIPE_DURATION_MS,
            GameMapperConstants.MAX_SWIPE_DURATION_MS,
        )
        val totalSteps = max(3, (duration / SWIPE_STEP_MS).toInt().coerceAtMost(60))
        val stepDelayMs = max(8L, duration.toLong() / totalSteps)

        val swipe = ActiveSwipe(controlId = control.id, pointerId = pid)
        activeSwipes[control.id] = swipe

        fun scheduleStep(stepIndex: Int) {
            swipe.pendingTask = scheduler.scheduleDelayed(stepDelayMs) {
                synchronized(lock) {
                    val live = activeSwipes[control.id]
                    if (live !== swipe || !isTranslationPermittedLocked()) {
                        return@synchronized
                    }
                    val fraction = stepIndex.toFloat() / totalSteps.toFloat()
                    val cx = startPt.x + (endPt.x - startPt.x) * fraction
                    val cy = startPt.y + (endPt.y - startPt.y) * fraction
                    pointerMoveLocked(pid, cx, cy)
                    if (stepIndex >= totalSteps) {
                        activeSwipes.remove(control.id)
                        pointerUpLocked(pid)
                    } else {
                        scheduleStep(stepIndex + 1)
                    }
                }
            }
        }
        scheduleStep(1)
    }

    private fun releaseMouseMappedPointersLocked() {
        lookIdleTask?.cancel()
        lookIdleTask = null
        if (lookActive) {
            pointerUpLocked(POINTER_ID_LOOK)
            lookActive = false
        }
        val currentProfile = profile ?: return
        for (control in currentProfile.controls) {
            if (control is MappingControl.TapHold && control.binding.kind == BindingKind.MOUSE_BUTTON) {
                val pid = tapHoldPointers.remove(control.id)
                if (pid != null) pointerUpLocked(pid)
            } else if (control is MappingControl.Swipe && control.binding.kind == BindingKind.MOUSE_BUTTON) {
                val swipe = activeSwipes.remove(control.id)
                if (swipe != null) {
                    swipe.pendingTask?.cancel()
                    pointerUpLocked(swipe.pointerId)
                }
            }
        }
    }

    private fun releaseAllLocked() {
        lookIdleTask?.cancel()
        lookIdleTask = null
        lookActive = false
        consecutiveMoveFailures = 0
        wasdUp = false
        wasdDown = false
        wasdLeft = false
        wasdRight = false
        tapHoldPointers.clear()
        for (swipe in activeSwipes.values) {
            swipe.pendingTask?.cancel()
        }
        activeSwipes.clear()

        if (activePointers.isNotEmpty()) {
            val now = clock()
            val downTime = if (currentDownTimeMs > 0L) currentDownTimeMs else now
            val snapshot = activePointers.map { TouchPointer(it.id, it.x, it.y, pressure = 0f) }
            emitter.emit(
                TouchEventFrame(
                    downTimeMs = downTime,
                    eventTimeMs = now,
                    action = ACTION_CANCEL,
                    pointers = snapshot,
                ),
            )
            activePointers.clear()
            currentDownTimeMs = 0L
            callbacks.onPointerCountChanged(0)
        }
    }

    private fun allocatePointerIdLocked(range: IntRange): Int? {
        for (candidate in range) {
            if (activePointers.none { it.id == candidate }) {
                return candidate
            }
        }
        return null
    }

    private fun pointerDownLocked(pointerId: Int, x: Float, y: Float): Boolean {
        if (activePointers.any { it.id == pointerId }) return false
        val now = clock()
        val isFirst = activePointers.isEmpty()
        if (isFirst) {
            currentDownTimeMs = now
        }
        activePointers.add(ActivePointer(pointerId, x, y))
        val actionIndex = activePointers.size - 1
        val action = if (isFirst) {
            ACTION_DOWN
        } else {
            ACTION_POINTER_DOWN or (actionIndex shl ACTION_POINTER_INDEX_SHIFT)
        }
        val frame = TouchEventFrame(
            downTimeMs = currentDownTimeMs,
            eventTimeMs = now,
            action = action,
            pointers = activePointers.map { TouchPointer(it.id, it.x, it.y, pressure = 1f) },
        )
        val ok = emitter.emit(frame)
        if (!ok) {
            activePointers.removeAt(actionIndex)
            if (activePointers.isEmpty()) currentDownTimeMs = 0L
            return false
        }
        consecutiveMoveFailures = 0
        callbacks.onPointerCountChanged(activePointers.size)
        return true
    }

    private fun pointerMoveLocked(pointerId: Int, x: Float, y: Float): Boolean {
        val target = activePointers.firstOrNull { it.id == pointerId } ?: return false
        target.x = x
        target.y = y
        val now = clock()
        val frame = TouchEventFrame(
            downTimeMs = if (currentDownTimeMs > 0L) currentDownTimeMs else now,
            eventTimeMs = now,
            action = ACTION_MOVE,
            pointers = activePointers.map { TouchPointer(it.id, it.x, it.y, pressure = 1f) },
        )
        val ok = emitter.emit(frame)
        if (ok) {
            consecutiveMoveFailures = 0
        } else {
            consecutiveMoveFailures++
            if (consecutiveMoveFailures >= MAX_CONSECUTIVE_MOVE_FAILURES) {
                // Injection transport is failing repeatedly: safely cancel & clear all pointers to prevent stuck touches.
                releaseAllLocked()
            }
        }
        return ok
    }

    private fun pointerUpLocked(pointerId: Int): Boolean {
        val actionIndex = activePointers.indexOfFirst { it.id == pointerId }
        if (actionIndex < 0) return false
        val now = clock()
        val isLast = activePointers.size == 1
        val action = if (isLast) {
            ACTION_UP
        } else {
            ACTION_POINTER_UP or (actionIndex shl ACTION_POINTER_INDEX_SHIFT)
        }
        val frame = TouchEventFrame(
            downTimeMs = if (currentDownTimeMs > 0L) currentDownTimeMs else now,
            eventTimeMs = now,
            action = action,
            pointers = activePointers.mapIndexed { idx, p ->
                TouchPointer(p.id, p.x, p.y, pressure = if (idx == actionIndex) 0f else 1f)
            },
        )
        val ok = emitter.emit(frame)
        activePointers.removeAt(actionIndex)
        if (activePointers.isEmpty()) {
            currentDownTimeMs = 0L
            consecutiveMoveFailures = 0
        }
        callbacks.onPointerCountChanged(activePointers.size)
        return ok
    }
}
