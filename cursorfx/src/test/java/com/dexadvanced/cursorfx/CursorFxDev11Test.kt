package com.dexadvanced.cursorfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * DEV.11 Unit Tests — Multi-Display Cursor Handoff & Multi Monitor Window Drag Compatibility:
 * - Shared edge geometry across LEFT, RIGHT, TOP, BOTTOM & topology encode/decode round-trip.
 * - Single-display fast path (CursorFX ON + Multi Monitor OFF -> stays IDLE with zero handoffs).
 * - Normal pointer edge crossing (close edge & velocity-predictive approach) + seamless target rebind.
 * - Cross-display window drag with 1000ms edge dwell: early native reveal, stays suspended while
 *   physical BTN_LEFT is held (even after crossing & Window drag finished), multi-hop drag, drag cancel.
 * - Fallback drag settle when evdev physical button state is UNKNOWN.
 * - Non-overlay display (e.g., Phone screen d0) suspension and return to DeX.
 * - Hot-unplug fallback when attached external display disconnects while another DeX display remains.
 * - Evdev press/release parsing and filtering of Multi Monitor's virtual `DexAdvanced Drag Reset` device.
 */
class CursorFxDev11Test {

    private fun twoSideBySideTopology(leftId: Int = 7, rightId: Int = 9): MultiDisplayHandoff.TopologySnapshot {
        val tiles = listOf(
            MultiDisplayHandoff.TopologyTile(leftId, 0f, 0f, 1600f, 900f),
            MultiDisplayHandoff.TopologyTile(rightId, 1600f, 0f, 1600f, 900f),
        )
        return MultiDisplayHandoff.TopologySnapshot.fromTiles(tiles, updatedAtMs = 100L)
    }

    private fun topBottomTopology(topId: Int = 11, bottomId: Int = 12): MultiDisplayHandoff.TopologySnapshot {
        val tiles = listOf(
            MultiDisplayHandoff.TopologyTile(topId, 0f, 0f, 1920f, 1080f),
            MultiDisplayHandoff.TopologyTile(bottomId, 200f, 1080f, 1280f, 720f),
        )
        return MultiDisplayHandoff.TopologySnapshot.fromTiles(tiles, updatedAtMs = 100L)
    }

    @Test
    fun topologySnapshot_computesAllFourSidesAndRoundTripsEncoding() {
        val lr = twoSideBySideTopology(7, 9)
        assertTrue(lr.isMultiDisplay)
        assertEquals(2, lr.sharedEdges.size)
        val rightEdge = lr.edgesFrom(7).single()
        assertEquals(MultiDisplayHandoff.EdgeSide.RIGHT, rightEdge.side)
        assertEquals(9, rightEdge.toDisplayId)
        assertEquals(1600f, rightEdge.edgePosDp, 0.01f)

        val leftEdge = lr.edgesFrom(9).single()
        assertEquals(MultiDisplayHandoff.EdgeSide.LEFT, leftEdge.side)
        assertEquals(7, leftEdge.toDisplayId)

        val tb = topBottomTopology(11, 12)
        val bottomEdge = tb.edgesFrom(11).single()
        assertEquals(MultiDisplayHandoff.EdgeSide.BOTTOM, bottomEdge.side)
        assertEquals(12, bottomEdge.toDisplayId)
        assertEquals(200f, bottomEdge.overlapStartDp, 0.01f)
        assertEquals(1480f, bottomEdge.overlapEndDp, 0.01f)

        val topEdge = tb.edgesFrom(12).single()
        assertEquals(MultiDisplayHandoff.EdgeSide.TOP, topEdge.side)
        assertEquals(11, topEdge.toDisplayId)

        // Encode / decode round-trip preserves tiles and edges
        val encoded = MultiDisplayHandoff.TopologySnapshot.encode(lr.tiles)
        val decoded = MultiDisplayHandoff.TopologySnapshot.decode(encoded, nowMs = 500L)
        assertEquals(lr.tiles.size, decoded.tiles.size)
        assertEquals(lr.sharedEdges.size, decoded.sharedEdges.size)
    }

    @Test
    fun singleDisplayMode_staysIdleWithZeroHandoffs() {
        val singleTopo = MultiDisplayHandoff.TopologySnapshot.fromTiles(
            listOf(MultiDisplayHandoff.TopologyTile(7, 0f, 0f, 1600f, 900f)),
        )
        assertFalse(singleTopo.isMultiDisplay)
        val sm = MultiDisplayHandoff.StateMachine()
        // Even right at x = 2560 (screen edge), single display NEVER triggers handoff!
        val action = sm.evaluate(
            attachedDisplayId = 7,
            actualPointerDisplayId = 7,
            logicalX = 2559f,
            logicalY = 450f,
            logicalWidth = 2560,
            logicalHeight = 1440,
            topology = singleTopo,
            isEligibleOverlayDisplay = { it > 0 },
            buttonState = MultiDisplayHandoff.PhysicalButtonState.UP,
            nowMs = 1_000L,
        )
        assertEquals(MultiDisplayHandoff.Action.None, action)
        assertEquals(MultiDisplayHandoff.HandoffPhase.IDLE, sm.phase())
        assertFalse(sm.isForceHideBlocked())
    }

    @Test
    fun normalPointerCrossing_triggersEarlyReveal_rebindsOnTarget_andResumesAfterHandshake() {
        val topo = twoSideBySideTopology(7, 9)
        val sm = MultiDisplayHandoff.StateMachine()

        // Interior movement on d7 -> IDLE
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 7, 1280f, 720f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 1_000L),
        )

        // Fast flick approaching right shared edge of d7 (2535/2560 * 1600 = 1584.4dp, dist=15.6dp <= 24dp, moving right!)
        val prev = sm.evaluate(7, 7, 2500f, 720f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 1_010L)
        assertEquals(MultiDisplayHandoff.Action.None, prev)
        val begin = sm.evaluate(7, 7, 2535f, 720f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 1_018L)
        assertEquals(
            MultiDisplayHandoff.Action.BeginHandoffRevealNative(7, 9, MultiDisplayHandoff.HandoffReason.POINTER_EDGE),
            begin,
        )
        assertEquals(MultiDisplayHandoff.HandoffPhase.HANDOFF_SUSPENDED, sm.phase())
        assertTrue(sm.isForceHideBlocked())

        // Pointer crosses onto d9 -> brief settle -> RebindOverlayToDisplay(7 -> 9)
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 9, 40f, 720f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 1_026L),
        )
        val rebind = sm.evaluate(7, 9, 80f, 720f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 1_070L)
        assertEquals(
            MultiDisplayHandoff.Action.RebindOverlayToDisplay(7, 9, MultiDisplayHandoff.HandoffReason.POINTER_EDGE),
            rebind,
        )
        assertEquals(MultiDisplayHandoff.HandoffPhase.REBINDING_OVERLAY, sm.phase())
        assertTrue(sm.isForceHideBlocked())

        // After OVERLAY_READY + Frame Readiness Handshake completes -> back to IDLE on d9
        sm.onRebindComplete(9)
        assertEquals(MultiDisplayHandoff.HandoffPhase.IDLE, sm.phase())
        assertFalse(sm.isForceHideBlocked())
    }

    @Test
    fun windowDragCrossing_staysSuspendedWhileButtonHeldAcross1000msResetAndMultiHop_resumesOnlyOnRelease() {
        val topo = MultiDisplayHandoff.TopologySnapshot.fromTiles(
            listOf(
                MultiDisplayHandoff.TopologyTile(7, 0f, 0f, 1600f, 900f),
                MultiDisplayHandoff.TopologyTile(9, 1600f, 0f, 1600f, 900f),
                MultiDisplayHandoff.TopologyTile(10, 3200f, 0f, 1600f, 900f),
            ),
        )
        val sm = MultiDisplayHandoff.StateMachine()

        // Dragging inside middle of d7 with BTN_LEFT DOWN -> stays IDLE (custom cursor still works normally inside d7)
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 7, 1000f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 2_000L),
        )

        // Approaches shared edge (15dp from edge <= DRAG_EDGE_ENTER_DP=18dp, well ahead of Multi Monitor's 2dp / 1000ms RESET!)
        val begin = sm.evaluate(7, 7, 2536f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 2_020L)
        assertEquals(
            MultiDisplayHandoff.Action.BeginHandoffRevealNative(7, 9, MultiDisplayHandoff.HandoffReason.WINDOW_DRAG),
            begin,
        )
        assertTrue(sm.isForceHideBlocked())

        // Dwells at edge for 1000ms while Multi Monitor runs its RESET timer -> MUST stay suspended (native visible!)
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 7, 2558f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 3_020L),
        )
        assertTrue(sm.isForceHideBlocked())

        // Crosses to d9 after RESET, then keeps dragging across to d10 with BTN_LEFT STILL DOWN -> NEVER re-hides yet!
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 9, 200f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 3_200L),
        )
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 10, 300f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 3_800L),
        )
        assertEquals(MultiDisplayHandoff.HandoffPhase.HANDOFF_SUSPENDED, sm.phase())
        assertTrue(sm.isForceHideBlocked())

        // User finally releases left mouse button on d10 -> settles and rebinds directly to d10!
        val rebind = sm.evaluate(7, 10, 300f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 3_850L)
        assertEquals(
            MultiDisplayHandoff.Action.RebindOverlayToDisplay(7, 10, MultiDisplayHandoff.HandoffReason.WINDOW_DRAG),
            rebind,
        )
    }

    @Test
    fun windowDragCancelledBackToSource_abortsCleanlyAndResumesOnSourceDisplay() {
        val topo = twoSideBySideTopology(7, 9)
        val sm = MultiDisplayHandoff.StateMachine()

        // Enter drag handoff near right edge of d7
        val begin = sm.evaluate(7, 7, 2550f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 5_000L)
        assertTrue(begin is MultiDisplayHandoff.Action.BeginHandoffRevealNative)

        // User drags back into middle of d7 and releases mouse button
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 7, 1500f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.DOWN, 5_300L),
        )
        val abort = sm.evaluate(7, 7, 1500f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 5_350L)
        assertTrue(abort is MultiDisplayHandoff.Action.AbortHandoffReturnToSource)
        assertEquals(7, (abort as MultiDisplayHandoff.Action.AbortHandoffReturnToSource).displayId)
        assertEquals(MultiDisplayHandoff.HandoffPhase.IDLE, sm.phase())
        assertFalse(sm.isForceHideBlocked())
    }

    @Test
    fun unknownButtonFallback_waitsPostDragSettleAfterLongEdgeDwell() {
        val topo = twoSideBySideTopology(7, 9)
        val sm = MultiDisplayHandoff.StateMachine()

        // Approach edge with UNKNOWN evdev button state
        val begin = sm.evaluate(7, 7, 2556f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UNKNOWN, 10_000L)
        assertTrue(begin is MultiDisplayHandoff.Action.BeginHandoffRevealNative)
        // Dwell at edge for 1000ms (signature of Multi Monitor 1000ms drag)
        sm.evaluate(7, 7, 2558f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UNKNOWN, 11_000L)

        // Cross onto d9 at t=11_050ms -> does NOT rebind at +100ms (still in post-drag settle guard)
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 9, 100f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UNKNOWN, 11_050L),
        )
        assertEquals(
            MultiDisplayHandoff.Action.None,
            sm.evaluate(7, 9, 150f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UNKNOWN, 11_200L),
        )
        // After post-drag settle (>= 450ms) -> rebinds cleanly to d9!
        val rebind = sm.evaluate(7, 9, 160f, 500f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UNKNOWN, 11_520L)
        assertTrue(rebind is MultiDisplayHandoff.Action.RebindOverlayToDisplay)
        assertEquals(9, (rebind as MultiDisplayHandoff.Action.RebindOverlayToDisplay).targetDisplayId)
    }

    @Test
    fun nonOverlayPhoneDisplayAndHotUnplug_handledSafelyWithoutLosingCursor() {
        val topo = MultiDisplayHandoff.TopologySnapshot.fromTiles(
            listOf(
                MultiDisplayHandoff.TopologyTile(0, -400f, 0f, 400f, 900f),
                MultiDisplayHandoff.TopologyTile(7, 0f, 0f, 1600f, 900f),
                MultiDisplayHandoff.TopologyTile(9, 1600f, 0f, 1600f, 900f),
            ),
        )
        val sm = MultiDisplayHandoff.StateMachine()

        // Pointer jumps onto Phone Display 0 (not eligible for DeX overlay)
        val enterPhone = sm.evaluate(7, 0, 200f, 400f, 1080, 2340, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 20_000L)
        assertEquals(MultiDisplayHandoff.Action.EnterNonOverlayDisplay(7, 0), enterPhone)
        assertEquals(MultiDisplayHandoff.HandoffPhase.NON_OVERLAY_DISPLAY, sm.phase())
        assertTrue(sm.isForceHideBlocked())

        // Pointer returns from Phone Display 0 onto DeX d9 -> rebinds directly to d9!
        val toDex9 = sm.evaluate(7, 9, 300f, 400f, 2560, 1440, topo, { it > 0 }, MultiDisplayHandoff.PhysicalButtonState.UP, 21_000L)
        assertEquals(
            MultiDisplayHandoff.Action.RebindOverlayToDisplay(7, 9, MultiDisplayHandoff.HandoffReason.POINTER_MOVED_DISPLAY),
            toDex9,
        )
        sm.onRebindComplete(9)

        // Hot-unplug d9 while d7 is still alive -> triggers RebindOverlayToDisplay(9 -> 7, DISPLAY_DISCONNECTED)
        val unplug = sm.onAttachedDisplayDisconnected(disconnectedDisplayId = 9, fallbackEligibleDisplayId = 7, nowMs = 25_000L)
        assertEquals(
            MultiDisplayHandoff.Action.RebindOverlayToDisplay(9, 7, MultiDisplayHandoff.HandoffReason.DISPLAY_DISCONNECTED),
            unplug,
        )
        assertEquals(MultiDisplayHandoff.HandoffPhase.REBINDING_OVERLAY, sm.phase())
    }

    @Test
    fun evdevParser_tracksPressAndReleaseAndFiltersVirtualDragResetMouse() {
        assertTrue(CursorClickHighlight.EvdevMouseParser.isVirtualDragResetDevice("DexAdvanced Drag Reset"))
        assertTrue(CursorClickHighlight.EvdevMouseParser.isVirtualDragResetDevice("  dexadvanced-window-drag-reset \n"))
        assertFalse(CursorClickHighlight.EvdevMouseParser.isVirtualDragResetDevice("Logitech MX Master 3S"))
        assertFalse(CursorClickHighlight.EvdevMouseParser.isVirtualDragResetDevice(null))

        fun buildEv64(type: Int, code: Int, value: Int): ByteArray =
            ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(0L).putLong(0L).putShort(type.toShort()).putShort(code.toShort()).putInt(value).array()

        val down = CursorClickHighlight.EvdevMouseParser.parseKeyEvent64(
            buildEv64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 1),
        )
        assertEquals(CursorClickHighlight.EvdevMouseParser.EvdevKeyEvent(CursorClickHighlight.ClickButton.LEFT, pressed = true), down)

        val up = CursorClickHighlight.EvdevMouseParser.parseKeyEvent64(
            buildEv64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 0),
        )
        assertEquals(CursorClickHighlight.EvdevMouseParser.EvdevKeyEvent(CursorClickHighlight.ClickButton.LEFT, pressed = false), up)

        // Auto-repeat (value=2) ignored
        assertNull(
            CursorClickHighlight.EvdevMouseParser.parseKeyEvent64(
                buildEv64(CursorClickHighlight.EV_KEY, CursorClickHighlight.BTN_LEFT, 2),
            ),
        )
    }
}
