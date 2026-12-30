package com.dexadvanced.gamemapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class MultiTouchEngineTest {

    private class FakeScheduler {
        var nowMs: Long = 1_000L
        private data class Entry(val dueMs: Long, val task: Runnable, var cancelled: Boolean = false)
        private val queue = mutableListOf<Entry>()

        val scheduler = object : MultiTouchEngine.EngineScheduler {
            override fun scheduleDelayed(delayMs: Long, action: Runnable): MultiTouchEngine.CancellableTask {
                val entry = Entry(nowMs + delayMs, action)
                queue.add(entry)
                return object : MultiTouchEngine.CancellableTask {
                    override fun cancel() {
                        entry.cancelled = true
                    }
                }
            }
        }

        fun advanceBy(deltaMs: Long) {
            val target = nowMs + deltaMs
            while (true) {
                val next = queue.filter { !it.cancelled && it.dueMs <= target }.minByOrNull { it.dueMs } ?: break
                queue.remove(next)
                nowMs = next.dueMs
                next.task.run()
            }
            nowMs = target
        }
    }

    private fun testBounds(w: Int = 2560, h: Int = 1440) = GameBounds(
        displayId = 2,
        displayWidthPx = w,
        displayHeightPx = h,
        windowBounds = PixelRect(0, 0, w, h),
        contentBounds = PixelRect(0, 0, w, h),
        focused = true,
        source = "test",
    )

    private fun sampleProfile(controls: List<MappingControl>) = GameProfile(
        id = "p1",
        name = "Test Game",
        packageName = "com.example.game",
        activityClassName = "com.example.game.Main",
        appLabel = "Test Game",
        controls = controls,
        mouseSensitivity = 1.0f,
        toggleShortcut = InputBindings.F8,
        releaseCursorShortcut = InputBindings.F9,
    )

    @Test
    fun wasd_diagonalMovementAndCleanRelease_neverSticks() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val wasd = MappingControl.Wasd(id = "wasd", centerX = 0.2f, centerY = 0.7f, radiusNorm = 0.1f)
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        val bounds = testBounds(2000, 1000)
        engine.configureSession(sampleProfile(listOf(wasd)), bounds, focusValid = true)

        // Press W -> anchors at center (400, 700), then moves up by radius 100 -> (400, 600)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 1)
        assertEquals(2, frames.size)
        assertEquals(MultiTouchEngine.ACTION_DOWN, frames[0].action)
        assertEquals(400f, frames[0].pointers[0].x, 0.5f)
        assertEquals(700f, frames[0].pointers[0].y, 0.5f)
        assertEquals(MultiTouchEngine.ACTION_MOVE, frames[1].action)
        assertEquals(400f, frames[1].pointers[0].x, 0.5f)
        assertEquals(600f, frames[1].pointers[0].y, 0.5f)

        // Hold W + press D -> diagonal length stays equal to radius (100px)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_D, 1)
        val diag = frames.last().pointers[0]
        assertEquals(MultiTouchEngine.ACTION_MOVE, frames.last().action)
        val dist = hypot((diag.x - 400f).toDouble(), (diag.y - 700f).toDouble()).toFloat()
        assertEquals(100f, dist, 1.0f)
        assertTrue(diag.x > 450f && diag.y < 650f)

        // Release W while D held -> smoothly moves pure right without lifting finger
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 0)
        assertEquals(MultiTouchEngine.ACTION_MOVE, frames.last().action)
        assertEquals(500f, frames.last().pointers[0].x, 0.5f)
        assertEquals(700f, frames.last().pointers[0].y, 0.5f)

        // Release D -> lifts cleanly, 0 active touches
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_D, 0)
        assertEquals(MultiTouchEngine.ACTION_UP, frames.last().action)
        assertEquals(0, engine.activeTouchCount())
    }

    @Test
    fun tapHold_ignoresKeyRepeat_noAutoFire() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val fire = MappingControl.TapHold(id = "fire", centerX = 0.85f, centerY = 0.75f, binding = InputBindings.LMB)
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(sampleProfile(listOf(fire)), testBounds(), focusValid = true)

        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        // Simulated OS key repeats (value=2) and duplicate down (value=1) must be ignored
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 2)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 2)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        assertEquals(1, frames.size)
        assertEquals(MultiTouchEngine.ACTION_DOWN, frames[0].action)

        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 0)
        assertEquals(2, frames.size)
        assertEquals(MultiTouchEngine.ACTION_UP, frames[1].action)
        assertEquals(0, engine.activeTouchCount())
    }

    @Test
    fun simultaneousMultiTouch_wasdLookLmbAndSpace_independentPointerIds() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val controls = listOf(
            MappingControl.Wasd(id = "wasd", centerX = 0.2f, centerY = 0.7f),
            MappingControl.Look(id = "look", centerX = 0.7f, centerY = 0.5f, widthNorm = 0.4f, heightNorm = 0.5f),
            MappingControl.TapHold(id = "fire", centerX = 0.85f, centerY = 0.8f, binding = InputBindings.LMB),
            MappingControl.TapHold(id = "jump", centerX = 0.9f, centerY = 0.6f, binding = InputBindings.SPACE),
        )
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(sampleProfile(controls), testBounds(), focusValid = true)

        // 1. Hold W (pointer 0)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 1)
        assertEquals(1, engine.activeTouchCount())

        // 2. Move mouse for Look (pointer 1) -> ACTION_POINTER_DOWN with 2 pointers
        engine.onRelativeMouseMove(12, -4)
        assertEquals(2, engine.activeTouchCount())
        val lookDown = frames.first { (it.action and 0xFF) == MultiTouchEngine.ACTION_POINTER_DOWN }
        assertEquals(2, lookDown.pointers.size)
        assertEquals(setOf(MultiTouchEngine.POINTER_ID_WASD, MultiTouchEngine.POINTER_ID_LOOK), lookDown.pointers.map { it.id }.toSet())

        // 3. Hold LMB (pointer 2) + press Space (pointer 3) -> 4 simultaneous pointers!
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_SPACE, 1)
        assertEquals(4, engine.activeTouchCount())

        // 4. Release Space ONLY -> ACTION_POINTER_UP for Space, other 3 pointers remain active!
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_SPACE, 0)
        assertEquals(MultiTouchEngine.ACTION_POINTER_UP, frames.last().action and 0xFF)
        assertEquals(3, engine.activeTouchCount())

        // 5. Change WASD direction while Look and LMB stay held -> ACTION_MOVE with all 3 pointers
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_A, 1)
        assertEquals(MultiTouchEngine.ACTION_MOVE, frames.last().action)
        assertEquals(3, frames.last().pointers.size)

        // 6. Stop session -> emits ACTION_CANCEL and releases all remaining pointers
        engine.stopSession()
        assertEquals(MultiTouchEngine.ACTION_CANCEL, frames.last().action)
        assertEquals(0, engine.activeTouchCount())
    }

    @Test
    fun lookControl_boundaryResetAndIdleRelease() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val look = MappingControl.Look(id = "look", centerX = 0.7f, centerY = 0.5f, widthNorm = 0.2f, heightNorm = 0.2f)
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(sampleProfile(listOf(look)), testBounds(1000, 1000), focusValid = true)

        // Large horizontal move crosses right boundary of 200px wide region -> triggers clean lift & re-anchor
        engine.onRelativeMouseMove(90, 0)
        assertTrue(frames.any { it.action == MultiTouchEngine.ACTION_UP })
        assertEquals(1, engine.activeTouchCount())

        // After idle timeout, Look pointer lifts automatically
        sched.advanceBy(MultiTouchEngine.LOOK_IDLE_RELEASE_MS + 10L)
        assertEquals(0, engine.activeTouchCount())
        assertEquals(MultiTouchEngine.ACTION_UP, frames.last().action)
    }

    @Test
    fun swipe_executesExactlyOnceAndReleasesCleanly() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val swipe = MappingControl.Swipe(
            id = "sw",
            startX = 0.5f,
            startY = 0.7f,
            endX = 0.5f,
            endY = 0.3f,
            durationMs = 160,
            binding = InputBindings.E,
        )
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(sampleProfile(listOf(swipe)), testBounds(1000, 1000), focusValid = true)

        engine.onEvdevKeyOrButton(InputBindings.EVDEV_E, 1)
        assertEquals(MultiTouchEngine.ACTION_DOWN, frames.first().action)
        assertEquals(700f, frames.first().pointers[0].y, 1f)

        sched.advanceBy(300L)
        assertEquals(MultiTouchEngine.ACTION_UP, frames.last().action)
        assertEquals(300f, frames.last().pointers[0].y, 1f)
        assertEquals(0, engine.activeTouchCount())

        // Advancing further never loops!
        val countAfterDone = frames.size
        sched.advanceBy(1_000L)
        assertEquals(countAfterDone, frames.size)
    }

    @Test
    fun hotkeys_f8TogglesAndCancels_f9ReleasesMouseWithoutAutoReactivate() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        var lastEnabled = true
        var lastReleased = false
        val controls = listOf(
            MappingControl.Wasd(id = "wasd"),
            MappingControl.Look(id = "look"),
            MappingControl.TapHold(id = "fire", binding = InputBindings.LMB),
        )
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
            callbacks = object : MultiTouchEngine.EngineCallbacks {
                override fun onMappingEnabledChanged(enabled: Boolean) { lastEnabled = enabled }
                override fun onCursorReleasedChanged(released: Boolean) { lastReleased = released }
            },
        )
        engine.configureSession(sampleProfile(controls), testBounds(), focusValid = true)

        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 1)
        engine.onRelativeMouseMove(10, 0)
        assertEquals(2, engine.activeTouchCount())

        // F9 releases cursor & pauses mouse mapping ONLY (never auto-reactivates on mouse movement!)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 0)
        assertTrue(lastReleased)
        assertEquals(1, engine.activeTouchCount()) // WASD still active, Look lifted!

        val beforeMouse = frames.size
        engine.onRelativeMouseMove(25, 10)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 0)
        assertEquals(beforeMouse, frames.size) // Mouse stays paused!

        // F8 disables mapping and releases remaining pointers cleanly
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F8, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F8, 0)
        assertFalse(lastEnabled)
        assertEquals(0, engine.activeTouchCount())
    }

    @Test
    fun lookBoundaryWrap_appliesOnlyRemainderDeltaWithoutDoubleStepJump() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        val look = MappingControl.Look(
            id = "look",
            centerX = 0.5f,
            centerY = 0.5f,
            widthNorm = 0.2f, // 200px wide on 1000x1000 => [400..600], center = 500
            heightNorm = 0.2f,
            sensitivityMultiplier = 1.0f,
        )
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(
            sampleProfile(listOf(look)),
            testBounds(1000, 1000),
            focusValid = true,
        )

        // Gain = 1.0 * 1.0 * 1.6 = 1.6. dx = 70 => stepX = 112px from center 500 => nextX = 612 (past right edge 600).
        // Edge = 600, remainder = +12px. After re-anchoring at 500, final x must be 512 (NOT 500 + 112 = 612!).
        engine.onRelativeMouseMove(70, 0)

        val moveFrames = frames.filter { it.action == MultiTouchEngine.ACTION_MOVE }
        assertTrue(moveFrames.size >= 2)
        assertEquals(600f, moveFrames.first().pointers[0].x, 0.5f)
        assertEquals(512f, moveFrames.last().pointers[0].x, 0.5f)
    }

    @Test
    fun synDroppedAndRepeatedMoveFailure_recoverPointersWithoutStuckTouches() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        var allowEmit = true
        val controls = listOf(
            MappingControl.Wasd(id = "wasd"),
            MappingControl.TapHold(id = "jump", binding = InputBindings.SPACE),
            MappingControl.Look(id = "look"),
        )
        val engine = MultiTouchEngine(
            emitter = { frame ->
                frames.add(frame)
                if (frame.action == MultiTouchEngine.ACTION_CANCEL) true else allowEmit
            },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
        )
        engine.configureSession(sampleProfile(controls), testBounds(), focusValid = true)

        // Hold W + Space + Look, then simulate SYN_DROPPED
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_SPACE, 1)
        engine.onRelativeMouseMove(8, 0)
        assertEquals(3, engine.activeTouchCount())

        engine.onInputSyncDropped()
        assertEquals(0, engine.activeTouchCount())
        assertEquals(MultiTouchEngine.ACTION_CANCEL, frames.last().action)

        // Pressing W again immediately works because pressedEvdevCodes was also cleared
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_W, 1)
        assertEquals(1, engine.activeTouchCount())

        // Simulate repeated injection failure on MOVE -> must auto-cancel & recover after 3 failures
        allowEmit = false
        engine.onRelativeMouseMove(5, 0) // DOWN fails (not added)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_D, 1) // MOVE #1 fails
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_D, 0) // MOVE #2 fails
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_A, 1) // MOVE #3 fails -> triggers releaseAllLocked()
        assertEquals(0, engine.activeTouchCount())
        assertEquals(MultiTouchEngine.ACTION_CANCEL, frames.last().action)
    }

    @Test
    fun emergencyF9UnlockWorksWithoutFocus_andEditorPauseResumeRestoresMapping() {
        val frames = mutableListOf<MultiTouchEngine.TouchEventFrame>()
        val sched = FakeScheduler()
        var releasedFlag = false
        val controls = listOf(
            MappingControl.TapHold(id = "fire", binding = InputBindings.LMB),
            MappingControl.TapHold(id = "aim", binding = InputBindings.RMB),
            MappingControl.TapHold(id = "mid", binding = InputBindings.MMB),
        )
        val engine = MultiTouchEngine(
            emitter = { frames.add(it); true },
            scheduler = sched.scheduler,
            clock = { sched.nowMs },
            callbacks = object : MultiTouchEngine.EngineCallbacks {
                override fun onCursorReleasedChanged(released: Boolean) { releasedFlag = released }
            },
        )
        engine.configureSession(sampleProfile(controls), testBounds(), focusValid = true)

        // Multi-button mouse mapping (LMB + RMB + MMB)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_RIGHT, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_MIDDLE, 1)
        assertEquals(3, engine.activeTouchCount())
        assertTrue(engine.matchedMappingEventCount() >= 3L)

        // Opening editor pauses & releases all active touches
        engine.setEditingPaused(true)
        assertEquals(0, engine.activeTouchCount())
        assertTrue(engine.isEditingPaused())

        // Closing editor resumes mapping cleanly
        engine.setEditingPaused(false)
        assertFalse(engine.isEditingPaused())
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 0)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_BTN_LEFT, 1)
        assertEquals(1, engine.activeTouchCount())

        // Focus lost -> F9 emergency unlock MUST still release cursor, but second F9 won't re-lock without focus!
        engine.updateBoundsAndFocus(testBounds(), focused = false)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 0)
        assertTrue(releasedFlag)
        assertTrue(engine.isCursorReleasedByUser())

        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 1)
        engine.onEvdevKeyOrButton(InputBindings.EVDEV_F9, 0)
        assertTrue(engine.isCursorReleasedByUser()) // Still released while unfocused
    }
}
