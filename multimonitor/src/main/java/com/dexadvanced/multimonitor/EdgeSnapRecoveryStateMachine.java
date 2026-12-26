package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DEV9 Native-First Drag Continuity Coordinator & State Machine.
 *
 * <p>Based on real SM-S928B One UI 9 evidence (sessions s#18, s#21, s#24), Samsung's native
 * {@code MultiDisplayTaskMover} already survives DEV2 pointer-lock release and performs genuine
 * bidirectional cross-display task transfer on drop. Therefore DEV9 does NOT invoke
 * {@code moveTaskToDesk} during an active physical drag.
 *
 * <p>Provides 3 safe modes (default {@link Mode#OBSERVE_ONLY}), tracks 5 independent capability
 * states without collapsing them, separates {@code PointerChoreographer} drag-lock release from
 * native drag termination, and uses semantic topology validation so benign {@code displays_changed}
 * callbacks never cancel an active native drag.
 */
final class EdgeSnapRecoveryStateMachine {
    static final long PENDING_CANDIDATE_MAX_AGE_MS = 1_500L;
    static final long EARLY_TERMINATION_WINDOW_MS = 500L;
    static final long STALE_ACTIVE_DRAG_MS = 180_000L;

    enum Mode {
        OFF(0, "off"),
        OBSERVE_ONLY(1, "observe_only"),
        FIRST_EDGE_STABILIZATION_EXPERIMENTAL(2, "first_edge_stabilization_experimental");

        final int code;
        final String label;

        Mode(int code, String label) { this.code = code; this.label = label; }

        static Mode fromCode(int code) {
            for (Mode m : values()) if (m.code == code) return m;
            return OBSERVE_ONLY;
        }
    }

    /** Capability model distinguishing verified, observed, unresolved, denied, and unsupported states. */
    enum CapabilityState {
        UNKNOWN,
        NOT_TESTED,
        DISCOVERED,
        PROBING,
        OBSERVED,
        UNRESOLVED,
        SUPPORTED_VERIFIED,
        DEVICE_FOUND_EVENTS_DENIED,
        UNSUPPORTED_CONFIRMED,
        PERMISSION_DENIED,
        UNAVAILABLE,
        SEMANTICS_INCOMPATIBLE
    }

    /** Native-first lifecycle states separating pointer-lock release from native WMShell drag end. */
    enum State {
        IDLE,
        NATIVE_DRAG_STARTED,
        FIRST_EDGE_APPROACH,
        DEV2_RESET_COMPLETED,
        POINTER_LOCK_RELEASED,
        NATIVE_DRAG_CONTINUING,
        NATIVE_DROP_PENDING_VERIFICATION,
        NATIVE_TRANSFER_COMMITTED,
        NATIVE_SOURCE_DROP,
        NATIVE_CANCELLED,
        EARLY_NATIVE_TERMINATION,
        UNVERIFIABLE
    }

    /** Exact transfer result states used by the separate explicit manual moveTaskToDesk tool. */
    enum TransferVerdict {
        NOT_EXECUTED,
        MOVED_TO_TARGET,
        MOVED_TO_WRONG_DISPLAY,
        TASK_NOT_MOVED,
        TASK_VANISHED,
        TARGET_DESK_NOT_FOUND,
        TARGET_DESK_AMBIGUOUS,
        TOPOLOGY_CHANGED,
        WINDOWING_MODE_CHANGED_UNEXPECTEDLY,
        COMMAND_FAILED,
        PERMISSION_DENIED,
        TRANSFER_UNVERIFIED
    }

    enum TriState { TRUE, FALSE, UNKNOWN }

    record PendingDragCandidate(
            int taskId,
            int displayId,
            int ctrlType,
            String bounds,
            String windowingMode,
            String source,
            long normMs,
            long receiptMs
    ) {
        boolean isMoveGesture() { return ctrlType == 0; }
    }

    record Snapshot(
            State state,
            Mode mode,
            CapabilityState nativeTransferCapability,
            CapabilityState nativeContinuityCapability,
            CapabilityState slowFirstEdgeCapability,
            CapabilityState physicalButtonCapability,
            CapabilityState explicitShellTransferCapability,
            CapabilityState antiSnapCapability,
            long dragSessionId,
            long executionToken,
            long topologyGeneration,
            int identifiedTaskId,
            String taskIdentificationSource,
            int ctrlType,
            int sourceDisplayId,
            int sourceDeskId,
            int intendedTargetDisplayId,
            int resolvedTargetDeskId,
            int actualTaskDisplayId,
            int actualTaskDeskId,
            String firstCrossingDirection,
            int totalPointerCrossings,
            int lastPointerDisplay,
            TriState pointerReturnedToSource,
            TriState nativeDragSurvivedFirstReset,
            String originalTaskBounds,
            String destinationTaskBounds,
            TriState pointerLockReleased,
            TriState pointerCrossed,
            String sourceSnapOutcome,
            String nativeTransferMethod,
            boolean dev9InterventionExecuted,
            boolean explicitTransferCommandExecuted,
            String recoveryVerdict,
            String abortReason,
            String topologyInvalidationReason
    ) {}

    private final Map<String, String> verifiedExplicitRoutes = new LinkedHashMap<>();

    // Default safe mode: OBSERVE_ONLY (zero behavioral intervention).
    private Mode mode = Mode.OBSERVE_ONLY;

    // 5 independent capability states seeded strictly from verified SM-S928B One UI 9 evidence.
    private CapabilityState nativeTransferCapability = CapabilityState.SUPPORTED_VERIFIED;
    private CapabilityState nativeContinuityCapability = CapabilityState.SUPPORTED_VERIFIED;
    private CapabilityState slowFirstEdgeCapability = CapabilityState.UNRESOLVED;
    private CapabilityState physicalButtonCapability = CapabilityState.UNKNOWN;
    private CapabilityState explicitShellTransferCapability = CapabilityState.SUPPORTED_VERIFIED;
    private CapabilityState antiSnapCapability = CapabilityState.UNSUPPORTED_CONFIRMED;

    private State state = State.IDLE;
    private long dragSessionId;
    private long executionToken;
    private long topologyGeneration;
    private int identifiedTaskId = -1;
    private String taskIdentificationSource = "UNKNOWN";
    private int ctrlType = -1;
    private int sourceDisplayId = -1;
    private int sourceDeskId = -1;
    private int intendedTargetDisplayId = -1;
    private int resolvedTargetDeskId = -1;
    private int actualTaskDisplayId = -1;
    private int actualTaskDeskId = -1;
    private String firstCrossingDirection = "UNKNOWN";
    private int totalPointerCrossings;
    private int lastPointerDisplay = -1;
    private TriState pointerReturnedToSource = TriState.UNKNOWN;
    private TriState nativeDragSurvivedFirstReset = TriState.UNKNOWN;
    private String originalTaskBounds = "UNKNOWN";
    private String destinationTaskBounds = "UNKNOWN";
    private TriState pointerLockReleased = TriState.UNKNOWN;
    private TriState pointerCrossed = TriState.UNKNOWN;
    private String sourceSnapOutcome = "UNKNOWN";
    private String nativeTransferMethod = "NATIVE_WMSHELL";
    private boolean dev9InterventionExecuted;
    private boolean explicitTransferCommandExecuted;
    private String recoveryVerdict = "UNVERIFIABLE";
    private String abortReason = "";
    private String topologyInvalidationReason = "NONE";
    private long resetObservedMs = -1L;
    private PendingDragCandidate pendingCandidate;

    static String routeKey(int sourceDisplayId, int targetDisplayId) {
        return sourceDisplayId + "->" + targetDisplayId;
    }

    synchronized void setMode(Mode next) {
        mode = next == null ? Mode.OBSERVE_ONLY : next;
        if (mode == Mode.OFF && !isTerminalLocked()) {
            abortReason = "mode_off";
        }
    }

    synchronized Mode mode() { return mode; }

    synchronized void setNativeTransferCapability(CapabilityState c) { if (c != null) nativeTransferCapability = c; }
    synchronized void setNativeContinuityCapability(CapabilityState c) { if (c != null) nativeContinuityCapability = c; }
    synchronized void setSlowFirstEdgeCapability(CapabilityState c) { if (c != null) slowFirstEdgeCapability = c; }
    synchronized void setPhysicalButtonCapability(CapabilityState c) { if (c != null) physicalButtonCapability = c; }
    synchronized void setExplicitShellTransferCapability(CapabilityState c) { if (c != null) explicitShellTransferCapability = c; }
    synchronized void setAntiSnapCapability(CapabilityState c) { if (c != null) antiSnapCapability = c; }

    synchronized CapabilityState nativeTransferCapability() { return nativeTransferCapability; }
    synchronized CapabilityState nativeContinuityCapability() { return nativeContinuityCapability; }
    synchronized CapabilityState slowFirstEdgeCapability() { return slowFirstEdgeCapability; }
    synchronized CapabilityState physicalButtonCapability() { return physicalButtonCapability; }
    synchronized CapabilityState explicitShellTransferCapability() { return explicitShellTransferCapability; }
    synchronized CapabilityState antiSnapCapability() { return antiSnapCapability; }

    /** Tracks verified directions for the separate explicit manual moveTaskToDesk tool. */
    synchronized void markExplicitRouteVerified(int srcDisplayId, int dstDisplayId, String methodKey) {
        if (srcDisplayId < Display.DEFAULT_DISPLAY || dstDisplayId < Display.DEFAULT_DISPLAY
                || srcDisplayId == dstDisplayId || methodKey == null || methodKey.isBlank()) return;
        verifiedExplicitRoutes.put(routeKey(srcDisplayId, dstDisplayId), methodKey);
        explicitShellTransferCapability = CapabilityState.SUPPORTED_VERIFIED;
    }

    synchronized void invalidateExplicitRoute(int srcDisplayId, int dstDisplayId) {
        verifiedExplicitRoutes.remove(routeKey(srcDisplayId, dstDisplayId));
    }

    synchronized String verifiedExplicitMethod(int srcDisplayId, int dstDisplayId) {
        return verifiedExplicitRoutes.get(routeKey(srcDisplayId, dstDisplayId));
    }

    synchronized Map<String, String> snapshotVerifiedExplicitRoutes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(verifiedExplicitRoutes));
    }

    synchronized void clearVerifiedRoutes() { verifiedExplicitRoutes.clear(); }

    synchronized State state() { return state; }
    synchronized long executionToken() { return executionToken; }
    synchronized int sourceDisplayId() { return sourceDisplayId; }
    synchronized int intendedTargetDisplayId() { return intendedTargetDisplayId; }
    synchronized PendingDragCandidate pendingCandidate() { return pendingCandidate; }

    synchronized boolean hasActiveNativeDrag() {
        return state != State.IDLE && !isTerminalLocked();
    }

    synchronized void onDragCandidate(PendingDragCandidate candidate) {
        if (candidate == null || candidate.taskId() <= 0 || candidate.displayId() < Display.DEFAULT_DISPLAY) return;
        if (!candidate.isMoveGesture()) return;
        pendingCandidate = candidate;
    }

    synchronized void onDragSessionStart(long sessionId, long nowMs, long topoGen) {
        executionToken++;
        resetSessionFieldsLocked(sessionId, topoGen);
        state = State.NATIVE_DRAG_STARTED;
        PendingDragCandidate cand = pendingCandidate;
        if (cand != null && cand.isMoveGesture()) {
            long ageMs = nowMs - cand.receiptMs();
            if (ageMs >= -250L && ageMs <= PENDING_CANDIDATE_MAX_AGE_MS) {
                identifiedTaskId = cand.taskId();
                taskIdentificationSource = cand.source();
                ctrlType = cand.ctrlType();
                sourceDisplayId = cand.displayId();
                if (cand.bounds() != null && !cand.bounds().isEmpty() && !"UNKNOWN".equals(cand.bounds())) {
                    originalTaskBounds = cand.bounds();
                }
                pendingCandidate = null;
            } else if (ageMs > PENDING_CANDIDATE_MAX_AGE_MS) {
                pendingCandidate = null;
            }
        }
    }

    synchronized boolean onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int newCtrlType,
                                              String bounds, String source) {
        if (sessionId != dragSessionId || taskId <= 0 || isTerminalLocked()) return false;
        if (newCtrlType > 0) {
            abortReason = "resize_gesture_ctrlType=" + newCtrlType;
            state = State.NATIVE_CANCELLED;
            recoveryVerdict = "UNVERIFIABLE";
            return false;
        }
        if (identifiedTaskId > 0 && identifiedTaskId != taskId) return false;
        identifiedTaskId = taskId;
        taskIdentificationSource = source == null ? "UNKNOWN" : source;
        ctrlType = newCtrlType;
        if (sourceDisplayId < 0 && displayId >= Display.DEFAULT_DISPLAY) sourceDisplayId = displayId;
        if ("UNKNOWN".equals(originalTaskBounds) && bounds != null && !bounds.isEmpty()) originalTaskBounds = bounds;
        return true;
    }

    synchronized void onSharedEdgeApproach(long sessionId, int fromDisplayId, int toDisplayId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        if (state == State.NATIVE_DRAG_STARTED) {
            state = State.FIRST_EDGE_APPROACH;
        }
    }

    synchronized void onDev2ResetObserved(long sessionId, int fromDisplayId, int toDisplayId, long nowMs) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        resetObservedMs = nowMs;
        if (state == State.NATIVE_DRAG_STARTED || state == State.FIRST_EDGE_APPROACH) {
            state = State.DEV2_RESET_COMPLETED;
        }
    }

    /**
     * PointerChoreographer drag-lock release does NOT end the native WMShell drag!
     * Sessions stay open to observe continuing movement and repeated crossings.
     */
    synchronized void onPointerLockReleased(long sessionId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        pointerLockReleased = TriState.TRUE;
        if (state == State.DEV2_RESET_COMPLETED || state == State.FIRST_EDGE_APPROACH
                || state == State.NATIVE_DRAG_STARTED) {
            state = State.POINTER_LOCK_RELEASED;
        }
    }

    synchronized void onPointerDisplayChanged(long sessionId, int fromDisplayId, int toDisplayId, long nowMs) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (fromDisplayId >= 0 && toDisplayId >= 0 && fromDisplayId != toDisplayId) {
            totalPointerCrossings++;
            lastPointerDisplay = toDisplayId;
            if ("UNKNOWN".equals(firstCrossingDirection)) {
                firstCrossingDirection = "d" + fromDisplayId + "->d" + toDisplayId;
                if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
                pointerCrossed = TriState.TRUE;
                pointerReturnedToSource = TriState.FALSE;
            } else if (toDisplayId == sourceDisplayId) {
                pointerReturnedToSource = TriState.TRUE;
            }
            // Repeated crossings after reset prove native continuity is still alive (do NOT cancel!).
            if (pointerLockReleased == TriState.TRUE && !isTerminalLocked()) {
                state = State.NATIVE_DRAG_CONTINUING;
                nativeDragSurvivedFirstReset = TriState.TRUE;
            }
        }
    }

    synchronized void onSnapOutcome(long sessionId, int taskId, String outcome, String bounds) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (identifiedTaskId > 0 && taskId > 0 && taskId != identifiedTaskId) return;
        if (outcome != null && !outcome.isEmpty()) sourceSnapOutcome = outcome;
    }

    synchronized void onActionCancel(long sessionId, long nowMs) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (resetObservedMs > 0L && (nowMs - resetObservedMs) <= EARLY_TERMINATION_WINDOW_MS) {
            nativeDragSurvivedFirstReset = TriState.FALSE;
            state = State.NATIVE_CANCELLED;
            recoveryVerdict = "EARLY_NATIVE_CANCEL_CONFIRMED";
            abortReason = "action_cancel_after_reset_" + (nowMs - resetObservedMs) + "ms";
        } else {
            state = State.NATIVE_CANCELLED;
            recoveryVerdict = "EARLY_NATIVE_CANCEL_CONFIRMED";
            abortReason = "action_cancel_observed";
        }
    }

    synchronized void onWmDragEnd(long sessionId, int taskId, int endDisplayId, long nowMs, boolean snapCommitted) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (identifiedTaskId > 0 && taskId > 0 && taskId != identifiedTaskId) return;
        actualTaskDisplayId = endDisplayId;
        if (snapCommitted) {
            nativeDragSurvivedFirstReset = TriState.FALSE;
            state = State.EARLY_NATIVE_TERMINATION;
            recoveryVerdict = "SOURCE_EDGE_SNAP_COMMITTED";
            abortReason = "source_edge_snap_on_d" + endDisplayId;
            return;
        }
        if (resetObservedMs > 0L && (nowMs - resetObservedMs) <= EARLY_TERMINATION_WINDOW_MS
                && endDisplayId == sourceDisplayId) {
            nativeDragSurvivedFirstReset = TriState.FALSE;
            state = State.EARLY_NATIVE_TERMINATION;
            recoveryVerdict = "EARLY_NATIVE_DRAG_TERMINATION";
            abortReason = "wm_drag_end_" + (nowMs - resetObservedMs) + "ms_after_reset";
            return;
        }
        if (pointerLockReleased == TriState.TRUE) {
            nativeDragSurvivedFirstReset = TriState.TRUE;
        }
        state = State.NATIVE_DROP_PENDING_VERIFICATION;
        if (intendedTargetDisplayId >= 0 && endDisplayId == intendedTargetDisplayId) {
            recoveryVerdict = "NATIVE_CONTINUITY_OBSERVED";
        } else if (endDisplayId == sourceDisplayId) {
            state = State.NATIVE_SOURCE_DROP;
            recoveryVerdict = "NATIVE_SOURCE_DROP_CONFIRMED";
        } else if (endDisplayId >= 0) {
            recoveryVerdict = "WRONG_DISPLAY_TRANSFER";
        }
    }

    synchronized void onNativeTransferCommitted(long sessionId, int taskId, int srcDisp, int dstDisp, int deskId) {
        if (sessionId != dragSessionId) return;
        if (identifiedTaskId > 0 && taskId > 0 && taskId != identifiedTaskId) return;
        actualTaskDisplayId = dstDisp;
        actualTaskDeskId = deskId;
        nativeDragSurvivedFirstReset = TriState.TRUE;
        if (intendedTargetDisplayId >= 0 && dstDisp != intendedTargetDisplayId) {
            state = State.NATIVE_TRANSFER_COMMITTED;
            recoveryVerdict = "WRONG_DISPLAY_TRANSFER";
        } else {
            state = State.NATIVE_TRANSFER_COMMITTED;
            recoveryVerdict = "NATIVE_TRANSFER_CONFIRMED";
        }
    }

    /**
     * Evaluates whether FIRST_EDGE_STABILIZATION_EXPERIMENTAL has a verified non-root action.
     * Currently strictly fail-closed: ZERO synthetic input, overlays, or moveTaskToDesk during drag.
     */
    synchronized boolean canExecuteExperimentalStabilization() {
        return mode == Mode.FIRST_EDGE_STABILIZATION_EXPERIMENTAL
                && antiSnapCapability == CapabilityState.SUPPORTED_VERIFIED;
    }

    /**
     * Semantic topology handling: benign or unrelated display callbacks NEVER cancel an active
     * native drag session! Only removal/identity-change/geometry-change of source or target cancels.
     */
    synchronized boolean onSemanticTopologyChanged(DisplayTopologyRegistry.TopologyChange change) {
        if (change == null) return false;
        topologyGeneration = change.nextGeneration();
        if (!change.signatureChanged()) return false;
        if (!change.invalidatesActiveDrag()) {
            // Preserve active native drag session intact!
            return false;
        }
        pendingCandidate = null;
        topologyInvalidationReason = change.reason();
        if (!isTerminalLocked()) {
            abortReason = "topology_invalidated:" + change.reason();
            recoveryVerdict = "TOPOLOGY_INVALIDATED";
            state = State.UNVERIFIABLE;
        }
        return true;
    }

    synchronized void onShizukuDisconnected() {
        clearVerifiedRoutes();
        pendingCandidate = null;
        if (!isTerminalLocked()) {
            abortReason = "shizuku_disconnected";
            recoveryVerdict = "UNVERIFIABLE";
            state = State.UNVERIFIABLE;
        }
    }

    synchronized void markCompleted(long sessionId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (state == State.NATIVE_DRAG_CONTINUING || state == State.NATIVE_DROP_PENDING_VERIFICATION) {
            recoveryVerdict = "NATIVE_CONTINUITY_OBSERVED";
        }
        state = State.NATIVE_SOURCE_DROP;
    }

    private boolean isTerminalLocked() {
        return state == State.NATIVE_TRANSFER_COMMITTED
                || state == State.NATIVE_SOURCE_DROP
                || state == State.NATIVE_CANCELLED
                || state == State.EARLY_NATIVE_TERMINATION
                || state == State.UNVERIFIABLE;
    }

    private void resetSessionFieldsLocked(long sessionId, long topoGen) {
        dragSessionId = sessionId;
        topologyGeneration = topoGen;
        identifiedTaskId = -1;
        taskIdentificationSource = "UNKNOWN";
        ctrlType = -1;
        sourceDisplayId = -1;
        sourceDeskId = -1;
        intendedTargetDisplayId = -1;
        resolvedTargetDeskId = -1;
        actualTaskDisplayId = -1;
        actualTaskDeskId = -1;
        firstCrossingDirection = "UNKNOWN";
        totalPointerCrossings = 0;
        lastPointerDisplay = -1;
        pointerReturnedToSource = TriState.UNKNOWN;
        nativeDragSurvivedFirstReset = TriState.UNKNOWN;
        originalTaskBounds = "UNKNOWN";
        destinationTaskBounds = "UNKNOWN";
        pointerLockReleased = TriState.UNKNOWN;
        pointerCrossed = TriState.UNKNOWN;
        sourceSnapOutcome = "UNKNOWN";
        nativeTransferMethod = "NATIVE_WMSHELL";
        dev9InterventionExecuted = false;
        explicitTransferCommandExecuted = false;
        recoveryVerdict = "UNVERIFIABLE";
        abortReason = "";
        topologyInvalidationReason = "NONE";
        resetObservedMs = -1L;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                state, mode,
                nativeTransferCapability, nativeContinuityCapability, slowFirstEdgeCapability,
                physicalButtonCapability, explicitShellTransferCapability, antiSnapCapability,
                dragSessionId, executionToken, topologyGeneration,
                identifiedTaskId, taskIdentificationSource, ctrlType,
                sourceDisplayId, sourceDeskId, intendedTargetDisplayId, resolvedTargetDeskId,
                actualTaskDisplayId, actualTaskDeskId,
                firstCrossingDirection, totalPointerCrossings, lastPointerDisplay,
                pointerReturnedToSource, nativeDragSurvivedFirstReset,
                originalTaskBounds, destinationTaskBounds,
                pointerLockReleased, pointerCrossed, sourceSnapOutcome,
                nativeTransferMethod, dev9InterventionExecuted, explicitTransferCommandExecuted,
                recoveryVerdict, abortReason, topologyInvalidationReason);
    }
}
