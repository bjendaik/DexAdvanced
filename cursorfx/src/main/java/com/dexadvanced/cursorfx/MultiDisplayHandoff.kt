package com.dexadvanced.cursorfx

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * DEV.11 Pure JVM-testable **Multi-Display Cursor Handoff & Window Drag State Machine**.
 *
 * Solves the verified conflict between CursorFX and Multi Monitor on Samsung DeX (Android 17 / One UI 9):
 * 1. Global `IMultiControlManager.forceHideCursor(true)` suppresses Samsung `PointerChoreographer`
 *    cross-display pointer transitions (`Moving cursor display X->Y`), blocking both normal mouse
 *    crossing and cross-display window drag even after Multi Monitor's 1000ms edge RESET.
 * 2. CursorFX DEV.10 was bound to a single static `attachedDisplayId` and treated missing coordinates
 *    on that display as `coordinate_stream_lost` instead of following the real pointer display.
 *
 * Guarantees:
 * - Zero hardcoded display IDs, resolutions, offsets, or taskbar dimensions.
 * - Uses live `DisplayTopology` shared edges across LEFT, RIGHT, TOP, and BOTTOM.
 * - Never uses focused display ID in place of the real pointer display ID.
 * - Never treats `Window drag finished` / `END -> IDLE` as mouse button release; respects physical
 *   `BTN_LEFT` button state (with safe fallback when evdev is unavailable).
 * - Never mutates user ON/OFF state; strictly blocks `forceHideCursor(true)` during active handoff
 *   until destination overlay passes `OVERLAY_READY` + DEV.9 Frame Readiness Handshake.
 * - Zero hot-path overhead when only 1 display is active (CursorFX ON + Multi Monitor OFF).
 */
object MultiDisplayHandoff {
    const val LOG_TAG = "CursorFxHandoff"

    const val EDGE_TOUCH_TOLERANCE_DP = 4f
    const val IMMEDIATE_EDGE_ENTER_DP = 8f
    const val VELOCITY_EDGE_ENTER_DP = 24f
    const val DRAG_EDGE_ENTER_DP = 18f
    const val MIN_APPROACH_DELTA_DP = 1.5f
    const val EDGE_REARM_EXIT_DP = 32f
    const val RETURN_TO_SOURCE_STILL_MS = 350L
    const val TARGET_SETTLE_NORMAL_MS = 35L
    const val DRAG_DWELL_SIGNATURE_MS = 450L
    const val POST_DRAG_UNKNOWN_BUTTON_SETTLE_MS = 450L
    const val REBIND_TIMEOUT_MS = 2_500L

    enum class EdgeSide { LEFT, RIGHT, TOP, BOTTOM }

    enum class HandoffPhase(val key: String) {
        IDLE("idle"),
        HANDOFF_SUSPENDED("handoff_suspended"),
        REBINDING_OVERLAY("rebinding_overlay"),
        NON_OVERLAY_DISPLAY("non_overlay_display"),
    }

    enum class HandoffReason(val token: String) {
        POINTER_EDGE("POINTER_EDGE"),
        WINDOW_DRAG("WINDOW_DRAG"),
        POINTER_MOVED_DISPLAY("POINTER_MOVED_DISPLAY"),
        DISPLAY_DISCONNECTED("DISPLAY_DISCONNECTED"),
    }

    enum class PhysicalButtonState {
        UNKNOWN,
        UP,
        DOWN,
    }

    data class TopologyTile(
        val displayId: Int,
        val xDp: Float,
        val yDp: Float,
        val widthDp: Float,
        val heightDp: Float,
    ) {
        val rightDp: Float get() = xDp + widthDp
        val bottomDp: Float get() = yDp + heightDp

        fun toDpX(logicalX: Float, logicalWidth: Int): Float {
            val denom = if (logicalWidth > 0) logicalWidth.toFloat() else widthDp.coerceAtLeast(1f)
            return xDp + (logicalX / denom) * widthDp
        }

        fun toDpY(logicalY: Float, logicalHeight: Int): Float {
            val denom = if (logicalHeight > 0) logicalHeight.toFloat() else heightDp.coerceAtLeast(1f)
            return yDp + (logicalY / denom) * heightDp
        }
    }

    data class SharedEdge(
        val fromDisplayId: Int,
        val toDisplayId: Int,
        val side: EdgeSide,
        val edgePosDp: Float,
        val overlapStartDp: Float,
        val overlapEndDp: Float,
    ) {
        fun distanceTo(dpX: Float, dpY: Float): Float {
            if (!dpX.isFinite() || !dpY.isFinite()) return Float.POSITIVE_INFINITY
            return when (side) {
                EdgeSide.RIGHT -> {
                    if (dpY < overlapStartDp || dpY > overlapEndDp) Float.POSITIVE_INFINITY
                    else abs(edgePosDp - dpX)
                }
                EdgeSide.LEFT -> {
                    if (dpY < overlapStartDp || dpY > overlapEndDp) Float.POSITIVE_INFINITY
                    else abs(dpX - edgePosDp)
                }
                EdgeSide.BOTTOM -> {
                    if (dpX < overlapStartDp || dpX > overlapEndDp) Float.POSITIVE_INFINITY
                    else abs(edgePosDp - dpY)
                }
                EdgeSide.TOP -> {
                    if (dpX < overlapStartDp || dpX > overlapEndDp) Float.POSITIVE_INFINITY
                    else abs(dpY - edgePosDp)
                }
            }
        }

        fun approachDelta(prevDpX: Float, prevDpY: Float, curDpX: Float, curDpY: Float): Float {
            if (!prevDpX.isFinite() || !prevDpY.isFinite()) return 0f
            return when (side) {
                EdgeSide.RIGHT -> curDpX - prevDpX
                EdgeSide.LEFT -> prevDpX - curDpX
                EdgeSide.BOTTOM -> curDpY - prevDpY
                EdgeSide.TOP -> prevDpY - curDpY
            }
        }
    }

    data class TopologySnapshot(
        val tiles: List<TopologyTile> = emptyList(),
        val sharedEdges: List<SharedEdge> = emptyList(),
        val signature: String = "",
        val updatedAtMs: Long = 0L,
    ) {
        val isMultiDisplay: Boolean get() = tiles.size >= 2

        fun tileFor(displayId: Int): TopologyTile? = tiles.firstOrNull { it.displayId == displayId }

        fun edgesFrom(displayId: Int): List<SharedEdge> =
            if (sharedEdges.isEmpty()) emptyList() else sharedEdges.filter { it.fromDisplayId == displayId }

        fun containsDisplay(displayId: Int): Boolean = tiles.any { it.displayId == displayId }

        companion object {
            val EMPTY = TopologySnapshot()

            fun fromTiles(tiles: List<TopologyTile>, updatedAtMs: Long = 0L): TopologySnapshot {
                val valid = tiles.filter {
                    it.displayId >= 0 && it.widthDp > 0f && it.heightDp > 0f &&
                        it.xDp.isFinite() && it.yDp.isFinite() && it.widthDp.isFinite() && it.heightDp.isFinite()
                }.sortedBy { it.displayId }
                val edges = computeSharedEdges(valid)
                val sig = valid.joinToString(";") { t ->
                    String.format(Locale.US, "%d:%.1f,%.1f,%.1f,%.1f", t.displayId, t.xDp, t.yDp, t.widthDp, t.heightDp)
                }
                return TopologySnapshot(tiles = valid, sharedEdges = edges, signature = sig, updatedAtMs = updatedAtMs)
            }

            fun computeSharedEdges(
                tiles: List<TopologyTile>,
                toleranceDp: Float = EDGE_TOUCH_TOLERANCE_DP,
            ): List<SharedEdge> {
                if (tiles.size < 2) return emptyList()
                val out = ArrayList<SharedEdge>(tiles.size * 2)
                for (a in tiles) {
                    for (b in tiles) {
                        if (a.displayId == b.displayId) continue
                        val overlapYStart = max(a.yDp, b.yDp)
                        val overlapYEnd = min(a.bottomDp, b.bottomDp)
                        if (overlapYEnd > overlapYStart) {
                            if (abs(a.rightDp - b.xDp) <= toleranceDp) {
                                out.add(SharedEdge(a.displayId, b.displayId, EdgeSide.RIGHT, a.rightDp, overlapYStart, overlapYEnd))
                            }
                            if (abs(a.xDp - b.rightDp) <= toleranceDp) {
                                out.add(SharedEdge(a.displayId, b.displayId, EdgeSide.LEFT, a.xDp, overlapYStart, overlapYEnd))
                            }
                        }
                        val overlapXStart = max(a.xDp, b.xDp)
                        val overlapXEnd = min(a.rightDp, b.rightDp)
                        if (overlapXEnd > overlapXStart) {
                            if (abs(a.bottomDp - b.yDp) <= toleranceDp) {
                                out.add(SharedEdge(a.displayId, b.displayId, EdgeSide.BOTTOM, a.bottomDp, overlapXStart, overlapXEnd))
                            }
                            if (abs(a.yDp - b.bottomDp) <= toleranceDp) {
                                out.add(SharedEdge(a.displayId, b.displayId, EdgeSide.TOP, a.yDp, overlapXStart, overlapXEnd))
                            }
                        }
                    }
                }
                return out
            }

            fun encode(tiles: List<TopologyTile>): String {
                if (tiles.isEmpty()) return ""
                return tiles.joinToString(";") { t ->
                    String.format(Locale.US, "%d,%.2f,%.2f,%.2f,%.2f", t.displayId, t.xDp, t.yDp, t.widthDp, t.heightDp)
                }
            }

            fun decode(raw: String?, nowMs: Long = 0L): TopologySnapshot {
                if (raw.isNullOrBlank()) return EMPTY
                val parsed = ArrayList<TopologyTile>(4)
                for (token in raw.split(';')) {
                    if (token.isBlank()) continue
                    val parts = token.split(',')
                    if (parts.size < 5) continue
                    val id = parts[0].trim().toIntOrNull() ?: continue
                    val x = parts[1].trim().toFloatOrNull() ?: continue
                    val y = parts[2].trim().toFloatOrNull() ?: continue
                    val w = parts[3].trim().toFloatOrNull() ?: continue
                    val h = parts[4].trim().toFloatOrNull() ?: continue
                    if (w > 0f && h > 0f) {
                        parsed.add(TopologyTile(id, x, y, w, h))
                    }
                }
                return fromTiles(parsed, nowMs)
            }
        }
    }

    sealed class Action {
        data object None : Action()
        data class BeginHandoffRevealNative(
            val fromDisplayId: Int,
            val targetDisplayId: Int,
            val reason: HandoffReason,
        ) : Action()
        data class RebindOverlayToDisplay(
            val fromDisplayId: Int,
            val targetDisplayId: Int,
            val reason: HandoffReason,
        ) : Action()
        data class EnterNonOverlayDisplay(
            val fromDisplayId: Int,
            val nonOverlayDisplayId: Int,
        ) : Action()
        data class AbortHandoffReturnToSource(
            val displayId: Int,
            val reason: String,
        ) : Action()
    }

    /**
     * Pure JVM-testable state machine governing Multi-Display Cursor Handoff and Window Drag coexistence.
     *
     * Strictly separates:
     * - Multi-monitor handoff phase ([phase]) from user ON/OFF state and Hybrid protected-window state.
     * - Normal pointer edge crossing ([HandoffReason.POINTER_EDGE]) from window dragging ([HandoffReason.WINDOW_DRAG]).
     * - Physical mouse button state ([PhysicalButtonState]) from Samsung's `Window drag finished` / `END -> IDLE`.
     */
    class StateMachine(
        private val immediateEdgeEnterDp: Float = IMMEDIATE_EDGE_ENTER_DP,
        private val velocityEdgeEnterDp: Float = VELOCITY_EDGE_ENTER_DP,
        private val dragEdgeEnterDp: Float = DRAG_EDGE_ENTER_DP,
        private val edgeRearmExitDp: Float = EDGE_REARM_EXIT_DP,
        private val returnToSourceStillMs: Long = RETURN_TO_SOURCE_STILL_MS,
        private val targetSettleNormalMs: Long = TARGET_SETTLE_NORMAL_MS,
        private val postDragUnknownButtonSettleMs: Long = POST_DRAG_UNKNOWN_BUTTON_SETTLE_MS,
        private val rebindTimeoutMs: Long = REBIND_TIMEOUT_MS,
    ) {
        private var phase: HandoffPhase = HandoffPhase.IDLE
        private var reason: HandoffReason = HandoffReason.POINTER_EDGE
        private var sourceDisplayId: Int = -1
        private var expectedTargetDisplayId: Int = -1
        private var lastObservedPointerDisplayId: Int = -1
        private var handoffStartedAtMs: Long = 0L
        private var enteredTargetDisplayAtMs: Long = 0L
        private var rebindStartedAtMs: Long = 0L
        private var leftEdgeZoneAtMs: Long = 0L
        private var sawLongEdgeDwell: Boolean = false
        private var sawButtonDownDuringHandoff: Boolean = false
        private var prevSampleDisplayId: Int = -1
        private var prevDpX: Float = Float.NaN
        private var prevDpY: Float = Float.NaN

        fun phase(): HandoffPhase = phase

        fun currentReason(): HandoffReason = reason

        fun expectedTargetDisplayId(): Int = expectedTargetDisplayId

        fun isForceHideBlocked(): Boolean = phase != HandoffPhase.IDLE

        fun shouldProbeAllDisplays(): Boolean = phase != HandoffPhase.IDLE

        fun reset() {
            phase = HandoffPhase.IDLE
            reason = HandoffReason.POINTER_EDGE
            sourceDisplayId = -1
            expectedTargetDisplayId = -1
            lastObservedPointerDisplayId = -1
            handoffStartedAtMs = 0L
            enteredTargetDisplayAtMs = 0L
            rebindStartedAtMs = 0L
            leftEdgeZoneAtMs = 0L
            sawLongEdgeDwell = false
            sawButtonDownDuringHandoff = false
            prevSampleDisplayId = -1
            prevDpX = Float.NaN
            prevDpY = Float.NaN
        }

        /** Called by overlay controller once target display overlay passed `OVERLAY_READY` + Frame Readiness Handshake. */
        fun onRebindComplete(displayId: Int) {
            phase = HandoffPhase.IDLE
            sourceDisplayId = displayId
            expectedTargetDisplayId = -1
            lastObservedPointerDisplayId = displayId
            enteredTargetDisplayAtMs = 0L
            rebindStartedAtMs = 0L
            leftEdgeZoneAtMs = 0L
            sawLongEdgeDwell = false
            sawButtonDownDuringHandoff = false
        }

        /** Called if rebind fails or aborts; keeps native cursor safely visible (`HANDOFF_SUSPENDED`). */
        fun onRebindFailed(nowMs: Long) {
            phase = HandoffPhase.HANDOFF_SUSPENDED
            rebindStartedAtMs = 0L
            enteredTargetDisplayAtMs = nowMs
        }

        /** Called when a display disconnects while active. */
        fun onAttachedDisplayDisconnected(
            disconnectedDisplayId: Int,
            fallbackEligibleDisplayId: Int,
            nowMs: Long,
        ): Action {
            if (fallbackEligibleDisplayId > 0 && fallbackEligibleDisplayId != disconnectedDisplayId) {
                phase = HandoffPhase.REBINDING_OVERLAY
                reason = HandoffReason.DISPLAY_DISCONNECTED
                sourceDisplayId = disconnectedDisplayId
                expectedTargetDisplayId = fallbackEligibleDisplayId
                rebindStartedAtMs = nowMs
                return Action.RebindOverlayToDisplay(
                    fromDisplayId = disconnectedDisplayId,
                    targetDisplayId = fallbackEligibleDisplayId,
                    reason = HandoffReason.DISPLAY_DISCONNECTED,
                )
            }
            reset()
            return Action.None
        }

        /**
         * Evaluates one coordinate + pointer-display + button-state tick.
         *
         * @param attachedDisplayId Display currently hosting the CursorFX overlay window.
         * @param actualPointerDisplayId Real display ID reported by `IInputManager.getCursorPositionInLogicalDisplay`
         *        (`-1` if no display returned valid coordinates on this sample).
         * @param logicalX Raw logical X coordinate on [actualPointerDisplayId].
         * @param logicalY Raw logical Y coordinate on [actualPointerDisplayId].
         * @param logicalWidth Logical pixel width of [actualPointerDisplayId] (if known, else `0`).
         * @param logicalHeight Logical pixel height of [actualPointerDisplayId] (if known, else `0`).
         * @param topology Live Samsung `DisplayTopology` snapshot (tiles + shared edges).
         * @param isEligibleOverlayDisplay Predicate returning `true` for DeX external displays eligible to host overlay.
         * @param buttonState Physical left mouse button state (`DOWN`/`UP`/`UNKNOWN`), independent of `Window drag finished`.
         * @param nowMs Monotonic `elapsedRealtime()` timestamp.
         */
        fun evaluate(
            attachedDisplayId: Int,
            actualPointerDisplayId: Int,
            logicalX: Float,
            logicalY: Float,
            logicalWidth: Int,
            logicalHeight: Int,
            topology: TopologySnapshot,
            isEligibleOverlayDisplay: (Int) -> Boolean,
            buttonState: PhysicalButtonState,
            nowMs: Long,
        ): Action {
            val hasValidPos = actualPointerDisplayId >= 0 && logicalX.isFinite() && logicalY.isFinite()
            val curTile = if (hasValidPos) topology.tileFor(actualPointerDisplayId) else null
            val dpX = if (hasValidPos && curTile != null) curTile.toDpX(logicalX, logicalWidth) else Float.NaN
            val dpY = if (hasValidPos && curTile != null) curTile.toDpY(logicalY, logicalHeight) else Float.NaN

            val samePrevDisplay = prevSampleDisplayId == actualPointerDisplayId && prevDpX.isFinite() && prevDpY.isFinite()
            val pDpX = if (samePrevDisplay) prevDpX else Float.NaN
            val pDpY = if (samePrevDisplay) prevDpY else Float.NaN
            if (hasValidPos && dpX.isFinite() && dpY.isFinite()) {
                prevSampleDisplayId = actualPointerDisplayId
                prevDpX = dpX
                prevDpY = dpY
            }

            if (buttonState == PhysicalButtonState.DOWN && phase != HandoffPhase.IDLE) {
                sawButtonDownDuringHandoff = true
                if (reason == HandoffReason.POINTER_EDGE) {
                    reason = HandoffReason.WINDOW_DRAG
                }
            }

            when (phase) {
                HandoffPhase.IDLE -> {
                    if (!hasValidPos) return Action.None

                    // Case 1: Pointer already moved onto a different display (e.g. via Taskbar fallback or jump).
                    if (actualPointerDisplayId != attachedDisplayId) {
                        lastObservedPointerDisplayId = actualPointerDisplayId
                        if (!isEligibleOverlayDisplay(actualPointerDisplayId)) {
                            phase = HandoffPhase.NON_OVERLAY_DISPLAY
                            sourceDisplayId = attachedDisplayId
                            expectedTargetDisplayId = actualPointerDisplayId
                            handoffStartedAtMs = nowMs
                            return Action.EnterNonOverlayDisplay(attachedDisplayId, actualPointerDisplayId)
                        }
                        if (buttonState == PhysicalButtonState.DOWN) {
                            // User is still actively dragging a window -> keep native visible until release!
                            phase = HandoffPhase.HANDOFF_SUSPENDED
                            reason = HandoffReason.WINDOW_DRAG
                            sourceDisplayId = attachedDisplayId
                            expectedTargetDisplayId = actualPointerDisplayId
                            handoffStartedAtMs = nowMs
                            enteredTargetDisplayAtMs = nowMs
                            sawButtonDownDuringHandoff = true
                            return Action.BeginHandoffRevealNative(attachedDisplayId, actualPointerDisplayId, reason)
                        }
                        phase = HandoffPhase.REBINDING_OVERLAY
                        reason = HandoffReason.POINTER_MOVED_DISPLAY
                        sourceDisplayId = attachedDisplayId
                        expectedTargetDisplayId = actualPointerDisplayId
                        handoffStartedAtMs = nowMs
                        rebindStartedAtMs = nowMs
                        return Action.RebindOverlayToDisplay(attachedDisplayId, actualPointerDisplayId, reason)
                    }

                    // Case 2: Fast zero-overhead check when single display (CursorFX ON + Multi Monitor OFF).
                    if (!topology.isMultiDisplay || curTile == null) {
                        return Action.None
                    }

                    // Case 3: Multi-display active -> check proximity/approach toward any real shared edge.
                    val edges = topology.edgesFrom(attachedDisplayId)
                    if (edges.isEmpty()) return Action.None

                    var bestEdge: SharedEdge? = null
                    var bestDist = Float.POSITIVE_INFINITY
                    for (edge in edges) {
                        val dist = edge.distanceTo(dpX, dpY)
                        if (dist >= bestDist) continue
                        val approach = edge.approachDelta(pDpX, pDpY, dpX, dpY)
                        val triggered = when {
                            dist <= immediateEdgeEnterDp -> true
                            buttonState == PhysicalButtonState.DOWN && dist <= dragEdgeEnterDp -> true
                            dist <= velocityEdgeEnterDp && approach >= MIN_APPROACH_DELTA_DP -> true
                            else -> false
                        }
                        if (triggered) {
                            bestDist = dist
                            bestEdge = edge
                        }
                    }

                    if (bestEdge != null) {
                        val nextReason = if (buttonState == PhysicalButtonState.DOWN) {
                            HandoffReason.WINDOW_DRAG
                        } else {
                            HandoffReason.POINTER_EDGE
                        }
                        phase = HandoffPhase.HANDOFF_SUSPENDED
                        reason = nextReason
                        sourceDisplayId = attachedDisplayId
                        expectedTargetDisplayId = bestEdge.toDisplayId
                        lastObservedPointerDisplayId = attachedDisplayId
                        handoffStartedAtMs = nowMs
                        enteredTargetDisplayAtMs = 0L
                        leftEdgeZoneAtMs = 0L
                        sawLongEdgeDwell = false
                        sawButtonDownDuringHandoff = buttonState == PhysicalButtonState.DOWN
                        return Action.BeginHandoffRevealNative(
                            fromDisplayId = attachedDisplayId,
                            targetDisplayId = bestEdge.toDisplayId,
                            reason = nextReason,
                        )
                    }
                    return Action.None
                }

                HandoffPhase.HANDOFF_SUSPENDED -> {
                    if (!hasValidPos) {
                        // Brief blind tick while PointerChoreographer switches displays; never abort prematurely!
                        return Action.None
                    }

                    // Track display change dynamically (supports multi-hop d7->d9->d10 and return d9->d7).
                    val displayChangedNow = actualPointerDisplayId != lastObservedPointerDisplayId
                    lastObservedPointerDisplayId = actualPointerDisplayId

                    // Track drag-length edge dwell when evdev button state is UNKNOWN (fallback heuristic for 1000ms drag).
                    if (actualPointerDisplayId == sourceDisplayId && (nowMs - handoffStartedAtMs) >= DRAG_DWELL_SIGNATURE_MS) {
                        sawLongEdgeDwell = true
                    }

                    // Case A: Pointer crossed to a NON-overlay display (e.g., Phone screen d0) -> wait there safely.
                    if (!isEligibleOverlayDisplay(actualPointerDisplayId)) {
                        phase = HandoffPhase.NON_OVERLAY_DISPLAY
                        expectedTargetDisplayId = actualPointerDisplayId
                        return Action.EnterNonOverlayDisplay(sourceDisplayId, actualPointerDisplayId)
                    }

                    // Case B: Pointer is still held down during drag (even if Window drag finished already logged!) ->
                    // NEVER resume forceHideCursor(true) until physical button release!
                    if (buttonState == PhysicalButtonState.DOWN) {
                        if (actualPointerDisplayId != attachedDisplayId) {
                            expectedTargetDisplayId = actualPointerDisplayId
                            if (displayChangedNow) enteredTargetDisplayAtMs = nowMs
                        }
                        leftEdgeZoneAtMs = 0L
                        return Action.None
                    }

                    // Case C: Pointer is now on a NEW eligible DeX display (`actualPointerDisplayId != attachedDisplayId`)!
                    if (actualPointerDisplayId != attachedDisplayId) {
                        if (displayChangedNow || enteredTargetDisplayAtMs == 0L || expectedTargetDisplayId != actualPointerDisplayId) {
                            expectedTargetDisplayId = actualPointerDisplayId
                            enteredTargetDisplayAtMs = nowMs
                        }
                        val elapsedOnTarget = nowMs - enteredTargetDisplayAtMs
                        val requiredSettleMs = when {
                            buttonState == PhysicalButtonState.UP -> targetSettleNormalMs
                            sawLongEdgeDwell || reason == HandoffReason.WINDOW_DRAG -> postDragUnknownButtonSettleMs
                            else -> targetSettleNormalMs
                        }
                        if (elapsedOnTarget >= requiredSettleMs) {
                            phase = HandoffPhase.REBINDING_OVERLAY
                            rebindStartedAtMs = nowMs
                            return Action.RebindOverlayToDisplay(
                                fromDisplayId = attachedDisplayId,
                                targetDisplayId = actualPointerDisplayId,
                                reason = reason,
                            )
                        }
                        return Action.None
                    }

                    // Case D: Pointer stayed on (or returned back to) `attachedDisplayId` (cancelled crossing / drag).
                    val minEdgeDist = minDistanceToAnySharedEdge(attachedDisplayId, dpX, dpY, topology)
                    if (minEdgeDist > edgeRearmExitDp) {
                        // Clearly moved back into interior of source display -> abort handoff & resume Full Overlay!
                        val abortReason = if (sawButtonDownDuringHandoff || reason == HandoffReason.WINDOW_DRAG) {
                            "drag_cancelled_returned_to_source"
                        } else {
                            "returned_to_source_display"
                        }
                        reset()
                        return Action.AbortHandoffReturnToSource(attachedDisplayId, abortReason)
                    }
                    if (minEdgeDist > immediateEdgeEnterDp) {
                        if (leftEdgeZoneAtMs == 0L) {
                            leftEdgeZoneAtMs = nowMs
                        } else if ((nowMs - leftEdgeZoneAtMs) >= returnToSourceStillMs) {
                            reset()
                            return Action.AbortHandoffReturnToSource(attachedDisplayId, "edge_dwell_settled_on_source")
                        }
                    } else {
                        leftEdgeZoneAtMs = 0L
                    }
                    return Action.None
                }

                HandoffPhase.REBINDING_OVERLAY -> {
                    // If pointer flicked to yet another display (or phone screen) mid-rebind, redirect cleanly!
                    if (hasValidPos && actualPointerDisplayId != expectedTargetDisplayId) {
                        lastObservedPointerDisplayId = actualPointerDisplayId
                        if (!isEligibleOverlayDisplay(actualPointerDisplayId)) {
                            phase = HandoffPhase.NON_OVERLAY_DISPLAY
                            expectedTargetDisplayId = actualPointerDisplayId
                            return Action.EnterNonOverlayDisplay(attachedDisplayId, actualPointerDisplayId)
                        }
                        if (buttonState == PhysicalButtonState.DOWN) {
                            phase = HandoffPhase.HANDOFF_SUSPENDED
                            reason = HandoffReason.WINDOW_DRAG
                            expectedTargetDisplayId = actualPointerDisplayId
                            enteredTargetDisplayAtMs = nowMs
                            return Action.BeginHandoffRevealNative(attachedDisplayId, actualPointerDisplayId, reason)
                        }
                        expectedTargetDisplayId = actualPointerDisplayId
                        rebindStartedAtMs = nowMs
                        return Action.RebindOverlayToDisplay(attachedDisplayId, actualPointerDisplayId, HandoffReason.POINTER_MOVED_DISPLAY)
                    }
                    // Safety timeout: never stay stuck in REBINDING_OVERLAY forever.
                    if (rebindStartedAtMs > 0L && (nowMs - rebindStartedAtMs) >= rebindTimeoutMs) {
                        phase = HandoffPhase.HANDOFF_SUSPENDED
                        rebindStartedAtMs = 0L
                        enteredTargetDisplayAtMs = nowMs
                    }
                    return Action.None
                }

                HandoffPhase.NON_OVERLAY_DISPLAY -> {
                    if (!hasValidPos) return Action.None
                    lastObservedPointerDisplayId = actualPointerDisplayId
                    if (!isEligibleOverlayDisplay(actualPointerDisplayId)) {
                        return Action.None
                    }
                    // Pointer returned to an eligible DeX display!
                    if (buttonState == PhysicalButtonState.DOWN) {
                        phase = HandoffPhase.HANDOFF_SUSPENDED
                        reason = HandoffReason.WINDOW_DRAG
                        sourceDisplayId = attachedDisplayId
                        expectedTargetDisplayId = actualPointerDisplayId
                        enteredTargetDisplayAtMs = nowMs
                        return Action.None
                    }
                    if (actualPointerDisplayId == attachedDisplayId) {
                        reset()
                        return Action.AbortHandoffReturnToSource(attachedDisplayId, "returned_from_non_overlay_display")
                    }
                    phase = HandoffPhase.REBINDING_OVERLAY
                    reason = HandoffReason.POINTER_MOVED_DISPLAY
                    sourceDisplayId = attachedDisplayId
                    expectedTargetDisplayId = actualPointerDisplayId
                    rebindStartedAtMs = nowMs
                    return Action.RebindOverlayToDisplay(attachedDisplayId, actualPointerDisplayId, reason)
                }
            }
        }

        private fun minDistanceToAnySharedEdge(
            displayId: Int,
            dpX: Float,
            dpY: Float,
            topology: TopologySnapshot,
        ): Float {
            if (!dpX.isFinite() || !dpY.isFinite()) return Float.POSITIVE_INFINITY
            var minDist = Float.POSITIVE_INFINITY
            for (edge in topology.edgesFrom(displayId)) {
                val d = edge.distanceTo(dpX, dpY)
                if (d < minDist) minDist = d
            }
            return minDist
        }
    }
}
