package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Independent 17-state recovery FSM for DEV7 Native Edge Snap Recovery.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Completely separate from DEV2's Virtual Mouse Reset state machine.</li>
 *   <li>Never executes a transfer without a verified {@code taskId}, {@code ctrlType == 0}
 *       (window move, not resize), a valid shared-edge target display, and a route/method
 *       previously verified via Manual Native Task Transfer Test.</li>
 *   <li>Allows at most ONE Native Task Transfer per shared-edge crossing.</li>
 *   <li>Reports {@code nativeDragContinuationSupported = false} honestly under Shizuku UID 2000
 *       until a real-device continuous drag continuation API is verified.</li>
 * </ul>
 */
final class EdgeSnapRecoveryStateMachine {
    static final long PENDING_CANDIDATE_MAX_AGE_MS = 1_000L;
    static final long RECOVERY_TIMEOUT_MS = 3_000L;

    enum State {
        IDLE,
        DRAG_CANDIDATE,
        DRAG_ACTIVE,
        SHARED_EDGE_APPROACH,
        VIRTUAL_MOUSE_RESET,
        POINTER_LOCK_RELEASED,
        POINTER_CROSSED,
        SNAP_DETECTED,
        NATIVE_TRANSFER_PENDING,
        NATIVE_TRANSFER_EXECUTING,
        TASK_TRANSFER_VERIFIED,
        DRAG_CONTINUATION_PENDING,
        DRAG_CONTINUING,
        DRAG_COMPLETED,
        CANCELLED,
        FAILED,
        UNSUPPORTED
    }

    /** Verified manual transfer verdict values required by DEV7. */
    enum TransferVerdict {
        MOVED_TO_TARGET,
        MOVED_TO_WRONG_DISPLAY,
        NOT_MOVED,
        UNSUPPORTED,
        PERMISSION_DENIED,
        FAILED,
        UNKNOWN
    }

    enum TriState { TRUE, FALSE, UNKNOWN }

    record PendingDragCandidate(
            int taskId,
            int displayId,
            int ctrlType,
            String bounds,
            String windowingMode,
            String source,
            long normMs
    ) {
        boolean isMoveGesture() {
            return ctrlType == 0;
        }
    }

    record TransferRequest(
            long dragSessionId,
            int taskId,
            int sourceDisplayId,
            int targetDisplayId,
            String methodKey,
            String originalBounds,
            String snappedBounds
    ) {}

    record Snapshot(
            State state,
            long dragSessionId,
            int identifiedTaskId,
            String taskIdentificationSource,
            int ctrlType,
            int sourceDisplayId,
            int intendedTargetDisplayId,
            int actualTaskDisplayId,
            String originalTaskBounds,
            String snappedTaskBounds,
            String finalTaskBounds,
            TriState physicalButtonState,
            TriState pointerLockReleased,
            TriState pointerCrossed,
            TriState snapHandlerExecuted,
            TriState snapCommitted,
            String nativeTransferMethod,
            long nativeTransferLatencyMs,
            TriState taskTransferVerified,
            TriState nativeDragContinuationSupported,
            TriState continuousDragVerified,
            String recoveryVerdict,
            String abortReason,
            boolean transferAttemptedThisCrossing
    ) {}

    private final Map<String, String> verifiedRoutes = new LinkedHashMap<>();

    private State state = State.IDLE;
    private long dragSessionId;
    private int identifiedTaskId = -1;
    private String taskIdentificationSource = "UNKNOWN";
    private int ctrlType = -1;
    private int sourceDisplayId = -1;
    private int intendedTargetDisplayId = -1;
    private int actualTaskDisplayId = -1;
    private String originalTaskBounds = "UNKNOWN";
    private String snappedTaskBounds = "UNKNOWN";
    private String finalTaskBounds = "UNKNOWN";
    private TriState physicalButtonState = TriState.UNKNOWN;
    private TriState pointerLockReleased = TriState.UNKNOWN;
    private TriState pointerCrossed = TriState.UNKNOWN;
    private TriState snapHandlerExecuted = TriState.UNKNOWN;
    private TriState snapCommitted = TriState.UNKNOWN;
    private String nativeTransferMethod = "NONE";
    private long nativeTransferLatencyMs = -1L;
    private TriState taskTransferVerified = TriState.UNKNOWN;
    private TriState nativeDragContinuationSupported = TriState.FALSE;
    private TriState continuousDragVerified = TriState.UNKNOWN;
    private String recoveryVerdict = "UNKNOWN";
    private String abortReason = "";
    private boolean transferAttemptedThisCrossing;
    private long sessionStartedMs = -1L;
    private PendingDragCandidate pendingCandidate;

    static String routeKey(int sourceDisplayId, int targetDisplayId) {
        return sourceDisplayId + "->" + targetDisplayId;
    }

    synchronized void markRouteVerified(int sourceDisplayId, int targetDisplayId, String methodKey) {
        if (sourceDisplayId < Display.DEFAULT_DISPLAY || targetDisplayId < Display.DEFAULT_DISPLAY
                || sourceDisplayId == targetDisplayId || methodKey == null || methodKey.isBlank()) {
            return;
        }
        verifiedRoutes.put(routeKey(sourceDisplayId, targetDisplayId), methodKey);
    }

    synchronized String verifiedMethodForRoute(int sourceDisplayId, int targetDisplayId) {
        return verifiedRoutes.get(routeKey(sourceDisplayId, targetDisplayId));
    }

    synchronized Map<String, String> snapshotVerifiedRoutes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(verifiedRoutes));
    }

    synchronized String formatVerifiedRoutes() {
        if (verifiedRoutes.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var entry : verifiedRoutes.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append('d').append(entry.getKey().replace("->", "->d"))
                    .append(" (").append(entry.getValue()).append(')');
        }
        return sb.toString();
    }

    synchronized void clearVerifiedRoutes() {
        verifiedRoutes.clear();
    }

    synchronized State state() {
        return state;
    }

    synchronized PendingDragCandidate pendingCandidate() {
        return pendingCandidate;
    }

    synchronized void onDragCandidate(PendingDragCandidate candidate) {
        if (candidate == null || candidate.taskId() <= 0 || candidate.displayId() < Display.DEFAULT_DISPLAY) {
            return;
        }
        // Only treat ctrlType == 0 (move) as a window-drag candidate; ignore pure resize gestures.
        if (!candidate.isMoveGesture()) {
            return;
        }
        pendingCandidate = candidate;
        // Do NOT overwrite an active session belonging to a DIFFERENT task or mid-transfer state.
        if (state == State.IDLE || state == State.DRAG_COMPLETED || state == State.CANCELLED
                || state == State.FAILED || state == State.UNSUPPORTED) {
            state = State.DRAG_CANDIDATE;
        }
    }

    synchronized void onDragSessionStart(long sessionId, long nowMs) {
        resetSessionFieldsLocked(sessionId, nowMs);
        state = State.DRAG_ACTIVE;
        PendingDragCandidate cand = pendingCandidate;
        if (cand != null && nowMs - cand.normMs() <= PENDING_CANDIDATE_MAX_AGE_MS && nowMs >= cand.normMs() - 150L) {
            identifiedTaskId = cand.taskId();
            taskIdentificationSource = cand.source();
            ctrlType = cand.ctrlType();
            sourceDisplayId = cand.displayId();
            if (cand.bounds() != null && !cand.bounds().isEmpty()) {
                originalTaskBounds = cand.bounds();
            }
            pendingCandidate = null;
        } else if (cand != null && nowMs - cand.normMs() > PENDING_CANDIDATE_MAX_AGE_MS) {
            pendingCandidate = null;
        }
    }

    synchronized boolean onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int newCtrlType,
                                              String bounds, String source, long nowMs) {
        if (sessionId != dragSessionId || taskId <= 0) return false;
        if (newCtrlType > 0) {
            cancelLocked("resize_gesture_ctrlType=" + newCtrlType);
            return false;
        }
        if (identifiedTaskId > 0 && identifiedTaskId != taskId) {
            return false;
        }
        identifiedTaskId = taskId;
        taskIdentificationSource = source == null ? "UNKNOWN" : source;
        ctrlType = newCtrlType;
        if (sourceDisplayId < 0 && displayId >= Display.DEFAULT_DISPLAY) sourceDisplayId = displayId;
        if ("UNKNOWN".equals(originalTaskBounds) && bounds != null && !bounds.isEmpty()) {
            originalTaskBounds = bounds;
        }
        return true;
    }

    synchronized void onSharedEdgeApproach(long sessionId, int fromDisplayId, int toDisplayId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        // New crossing on a different edge resets per-crossing guard ONLY if we never transferred on this crossing.
        if (intendedTargetDisplayId >= 0 && intendedTargetDisplayId != toDisplayId && !transferAttemptedThisCrossing) {
            intendedTargetDisplayId = toDisplayId;
        }
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        if (state == State.DRAG_ACTIVE || state == State.DRAG_CANDIDATE) {
            state = State.SHARED_EDGE_APPROACH;
        }
    }

    synchronized void onVirtualMouseResetOk(long sessionId, int fromDisplayId, int toDisplayId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        if (state == State.SHARED_EDGE_APPROACH || state == State.DRAG_ACTIVE) {
            state = State.VIRTUAL_MOUSE_RESET;
        }
    }

    synchronized void onPointerLockReleased(long sessionId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        pointerLockReleased = TriState.TRUE;
        if (state == State.VIRTUAL_MOUSE_RESET || state == State.SHARED_EDGE_APPROACH) {
            state = State.POINTER_LOCK_RELEASED;
        }
    }

    synchronized void onPointerDisplayChanged(long sessionId, int fromDisplayId, int toDisplayId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        // User returned to the source display before recovery ran -> abort pending recovery!
        if (intendedTargetDisplayId >= 0 && fromDisplayId == intendedTargetDisplayId
                && toDisplayId == sourceDisplayId
                && state != State.NATIVE_TRANSFER_EXECUTING
                && state != State.TASK_TRANSFER_VERIFIED) {
            cancelLocked("pointer_returned_to_source");
            return;
        }
        if (toDisplayId == intendedTargetDisplayId || (intendedTargetDisplayId < 0 && fromDisplayId == sourceDisplayId)) {
            pointerCrossed = TriState.TRUE;
            if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
            if (state == State.VIRTUAL_MOUSE_RESET || state == State.POINTER_LOCK_RELEASED
                    || state == State.SHARED_EDGE_APPROACH) {
                state = State.POINTER_CROSSED;
            }
        }
    }

    synchronized void onSnapEvidence(long sessionId, int taskId, boolean handlerExecuted, boolean committed, String bounds) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (identifiedTaskId > 0 && taskId > 0 && taskId != identifiedTaskId) return;
        if (handlerExecuted) snapHandlerExecuted = TriState.TRUE;
        if (committed) snapCommitted = TriState.TRUE;
        if (bounds != null && !bounds.isEmpty() && !"UNKNOWN".equals(bounds)) {
            snappedTaskBounds = bounds;
        }
        if (state == State.POINTER_CROSSED || state == State.POINTER_LOCK_RELEASED
                || state == State.VIRTUAL_MOUSE_RESET) {
            state = State.SNAP_DETECTED;
        }
    }

    /**
     * Checks all preconditions and, if safe and allowed, transitions atomically into
     * {@link State#NATIVE_TRANSFER_PENDING} and returns a single-shot {@link TransferRequest}.
     * Returns {@code null} when recovery must NOT fire.
     */
    synchronized TransferRequest evaluateRecoveryTrigger(
            long sessionId,
            boolean recoveryEnabled,
            long nowMs
    ) {
        if (!recoveryEnabled) return null;
        if (sessionId != dragSessionId || isTerminalLocked()) return null;
        if (transferAttemptedThisCrossing) return null;
        if (sessionStartedMs > 0L && nowMs - sessionStartedMs > RECOVERY_TIMEOUT_MS) {
            cancelLocked("recovery_timeout");
            return null;
        }
        if (identifiedTaskId <= 0) {
            abortReason = "unidentified_task_id";
            return null;
        }
        if (ctrlType != 0) {
            abortReason = "not_move_gesture_ctrlType=" + ctrlType;
            return null;
        }
        if (sourceDisplayId < Display.DEFAULT_DISPLAY || intendedTargetDisplayId < Display.DEFAULT_DISPLAY
                || sourceDisplayId == intendedTargetDisplayId) {
            abortReason = "invalid_route";
            return null;
        }
        if (pointerLockReleased != TriState.TRUE) return null;
        if (pointerCrossed != TriState.TRUE) return null;
        if (state != State.SNAP_DETECTED && state != State.POINTER_CROSSED) return null;

        String method = verifiedMethodForRoute(sourceDisplayId, intendedTargetDisplayId);
        if (method == null || method.isBlank()) {
            abortReason = "route_not_verified_by_manual_test";
            recoveryVerdict = "UNSUPPORTED";
            state = State.UNSUPPORTED;
            return null;
        }
        transferAttemptedThisCrossing = true;
        nativeTransferMethod = method;
        state = State.NATIVE_TRANSFER_PENDING;
        return new TransferRequest(
                dragSessionId,
                identifiedTaskId,
                sourceDisplayId,
                intendedTargetDisplayId,
                method,
                originalTaskBounds,
                snappedTaskBounds
        );
    }

    synchronized void markTransferExecuting(long sessionId) {
        if (sessionId != dragSessionId || state != State.NATIVE_TRANSFER_PENDING) return;
        state = State.NATIVE_TRANSFER_EXECUTING;
    }

    synchronized void onTransferResult(
            long sessionId,
            TransferVerdict verdict,
            int actualDisplayId,
            long latencyMs,
            String finalBounds,
            String detail
    ) {
        if (sessionId != dragSessionId) return;
        actualTaskDisplayId = actualDisplayId;
        nativeTransferLatencyMs = latencyMs;
        if (finalBounds != null && !finalBounds.isEmpty()) {
            finalTaskBounds = finalBounds;
        }
        recoveryVerdict = verdict.name();
        switch (verdict) {
            case MOVED_TO_TARGET -> {
                taskTransferVerified = TriState.TRUE;
                state = State.TASK_TRANSFER_VERIFIED;
                // Under non-root Shizuku UID 2000, WM Shell drag ownership cannot be transferred natively.
                state = State.DRAG_CONTINUATION_PENDING;
                if (nativeDragContinuationSupported != TriState.TRUE) {
                    continuousDragVerified = TriState.UNKNOWN;
                    recoveryVerdict = "MOVED_TO_TARGET_CONTINUOUS_DRAG_UNSUPPORTED";
                    abortReason = "no_uid2000_drag_continuation_api";
                }
            }
            case UNSUPPORTED, PERMISSION_DENIED -> {
                taskTransferVerified = TriState.FALSE;
                abortReason = verdict.name() + (detail == null || detail.isEmpty() ? "" : ":" + detail);
                state = State.UNSUPPORTED;
            }
            case MOVED_TO_WRONG_DISPLAY, NOT_MOVED, FAILED, UNKNOWN -> {
                taskTransferVerified = (verdict == TransferVerdict.UNKNOWN) ? TriState.UNKNOWN : TriState.FALSE;
                abortReason = verdict.name() + (detail == null || detail.isEmpty() ? "" : ":" + detail);
                state = State.FAILED;
            }
        }
    }

    synchronized void onTaskClosed(int taskId) {
        if (identifiedTaskId > 0 && identifiedTaskId == taskId && !isTerminalLocked()) {
            cancelLocked("task_closed");
        }
    }

    synchronized void onPhysicalButtonReleased(long sessionId) {
        if (sessionId != dragSessionId) return;
        physicalButtonState = TriState.FALSE;
        if (!isTerminalLocked()) {
            state = State.DRAG_COMPLETED;
        }
    }

    synchronized void onTopologyChanged(String reason) {
        clearVerifiedRoutes();
        pendingCandidate = null;
        if (!isTerminalLocked()) {
            cancelLocked("topology_changed:" + (reason == null ? "" : reason));
        }
    }

    synchronized void onShizukuDisconnected() {
        clearVerifiedRoutes();
        pendingCandidate = null;
        if (!isTerminalLocked()) {
            cancelLocked("shizuku_disconnected");
        }
    }

    synchronized void onCancel(String reason) {
        if (!isTerminalLocked()) {
            cancelLocked(reason);
        }
    }

    private void cancelLocked(String reason) {
        abortReason = reason == null ? "cancelled" : reason;
        if ("UNKNOWN".equals(recoveryVerdict)) {
            recoveryVerdict = "CANCELLED";
        }
        state = State.CANCELLED;
    }

    private boolean isTerminalLocked() {
        return state == State.CANCELLED || state == State.FAILED
                || state == State.UNSUPPORTED || state == State.DRAG_COMPLETED;
    }

    private void resetSessionFieldsLocked(long sessionId, long nowMs) {
        dragSessionId = sessionId;
        sessionStartedMs = nowMs;
        identifiedTaskId = -1;
        taskIdentificationSource = "UNKNOWN";
        ctrlType = -1;
        sourceDisplayId = -1;
        intendedTargetDisplayId = -1;
        actualTaskDisplayId = -1;
        originalTaskBounds = "UNKNOWN";
        snappedTaskBounds = "UNKNOWN";
        finalTaskBounds = "UNKNOWN";
        physicalButtonState = TriState.UNKNOWN;
        pointerLockReleased = TriState.UNKNOWN;
        pointerCrossed = TriState.UNKNOWN;
        snapHandlerExecuted = TriState.UNKNOWN;
        snapCommitted = TriState.UNKNOWN;
        nativeTransferMethod = "NONE";
        nativeTransferLatencyMs = -1L;
        taskTransferVerified = TriState.UNKNOWN;
        nativeDragContinuationSupported = TriState.FALSE;
        continuousDragVerified = TriState.UNKNOWN;
        recoveryVerdict = "UNKNOWN";
        abortReason = "";
        transferAttemptedThisCrossing = false;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                state, dragSessionId, identifiedTaskId, taskIdentificationSource, ctrlType,
                sourceDisplayId, intendedTargetDisplayId, actualTaskDisplayId,
                originalTaskBounds, snappedTaskBounds, finalTaskBounds,
                physicalButtonState, pointerLockReleased, pointerCrossed,
                snapHandlerExecuted, snapCommitted,
                nativeTransferMethod, nativeTransferLatencyMs,
                taskTransferVerified, nativeDragContinuationSupported, continuousDragVerified,
                recoveryVerdict, abortReason, transferAttemptedThisCrossing
        );
    }
}
