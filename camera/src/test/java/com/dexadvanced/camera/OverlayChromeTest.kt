package com.dexadvanced.camera

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayChromeTest {
    private val context = RuntimeEnvironment.getApplication()
    private var chromeVisible = false
    private var pointerEntered = 0
    private var pointerExited = 0
    private var touchWoke = 0
    private var touchEndedInside: Boolean? = null
    private lateinit var root: OverlayRootLayout

    @Before fun setUp() {
        root = OverlayRootLayout(
            context = context,
            isChromeVisible = { chromeVisible },
            onPointerEnteredOrMoved = { pointerEntered++ },
            onPointerExited = { pointerExited++ },
            onTouchWakeChrome = {
                touchWoke++
                chromeVisible = true
            },
            onTouchEnded = { touchEndedInside = it },
        )
        root.layout(0, 0, 200, 200)
    }

    @Test fun hoverTracksPointerWithoutRevealingHiddenControls() {
        dispatch(mouseEvent(MotionEvent.ACTION_HOVER_ENTER))
        dispatch(mouseEvent(MotionEvent.ACTION_HOVER_MOVE))

        assertEquals(2, pointerEntered)
        assertEquals(0, touchWoke)
        assertFalse(chromeVisible)
    }

    @Test fun clickRevealsHiddenControlsWithoutActivatingHiddenButton() {
        val down = mouseEvent(MotionEvent.ACTION_DOWN)
        assertTrue(root.dispatchTouchEvent(down))
        down.recycle()

        assertEquals(1, touchWoke)
        assertTrue(chromeVisible)

        val up = mouseEvent(MotionEvent.ACTION_UP)
        assertTrue(root.dispatchTouchEvent(up))
        up.recycle()

        assertEquals(true, touchEndedInside)
    }

    @Test fun pointerExitIsReportedAndAutoHideTimingMatchesDesignSpec() {
        dispatch(mouseEvent(MotionEvent.ACTION_HOVER_EXIT))
        assertEquals(1, pointerExited)
        assertEquals(2_000L, CameraOverlayService.AUTO_HIDE_DELAY_MS)
        assertEquals(200L, CameraOverlayService.FADE_IN_MS)
        assertEquals(250L, CameraOverlayService.FADE_OUT_MS)
    }

    @Test fun closeStopAndExpandResumeSignalsAreDistinct() {
        val initialClose = CameraOverlayService.closeStopNonceFlow.value
        val initialExpand = CameraOverlayService.expandResumeNonceFlow.value

        CameraOverlayService.notifyExpandResume()
        assertEquals(initialExpand + 1L, CameraOverlayService.expandResumeNonceFlow.value)
        assertEquals(initialClose, CameraOverlayService.closeStopNonceFlow.value)
        assertTrue(CameraOverlayService.consumePendingExpandResume())
        assertFalse(CameraOverlayService.consumePendingExpandResume())

        CameraOverlayService.notifyExpandResume()
        CameraOverlayService.notifyCloseStop()
        assertEquals(initialClose + 1L, CameraOverlayService.closeStopNonceFlow.value)
        assertFalse(CameraOverlayService.consumePendingExpandResume())
    }

    @Test fun expandHandoffPreservesConfigUntilCompletedAndClearsOnCloseStop() {
        val handoff = CameraExpandHandoff(
            id = CameraOverlayService.nextExpandHandoffId(),
            sourceId = "usb:uvc:1",
            preferenceKey = "usb:vid:pid",
            resolution = CameraResolution(1920, 1080),
            format = CameraStreamFormat.MJPEG,
            fpsRange = CameraFpsRange(30, 30),
            userRotation = 90,
            flipH = true,
            flipV = false,
            scaleMode = CameraScaleMode.FILL,
        )
        CameraOverlayService.beginExpandHandoff(handoff)

        // Survives multiple reads (e.g. recomposition / Activity recreation) until explicitly completed.
        assertEquals(handoff, CameraOverlayService.pendingExpandHandoffFlow.value)
        assertEquals(handoff, CameraOverlayService.pendingExpandHandoffFlow.value)

        // Completing a stale ID does not drop the active handoff.
        CameraOverlayService.completeExpandHandoff(handoff.id - 1L)
        assertEquals(handoff, CameraOverlayService.pendingExpandHandoffFlow.value)

        // Completing the matching ID clears it cleanly.
        CameraOverlayService.completeExpandHandoff(handoff.id)
        assertEquals(null, CameraOverlayService.pendingExpandHandoffFlow.value)
        assertFalse(CameraOverlayService.consumePendingExpandResume())

        // Clicking X (notifyCloseStop) clears any pending expand handoff so camera never auto-starts.
        val second = handoff.copy(id = CameraOverlayService.nextExpandHandoffId())
        CameraOverlayService.beginExpandHandoff(second)
        CameraOverlayService.notifyCloseStop()
        assertEquals(null, CameraOverlayService.pendingExpandHandoffFlow.value)
        assertFalse(CameraOverlayService.consumePendingExpandResume())
    }

    private fun dispatch(event: MotionEvent) {
        root.dispatchGenericMotionEvent(event)
        event.recycle()
    }

    private fun mouseEvent(action: Int): MotionEvent {
        val properties = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        }
        val coords = MotionEvent.PointerCoords().apply {
            x = 50f
            y = 50f
        }
        return MotionEvent.obtain(
            0L,
            0L,
            action,
            1,
            arrayOf(properties),
            arrayOf(coords),
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0,
        )
    }
}
