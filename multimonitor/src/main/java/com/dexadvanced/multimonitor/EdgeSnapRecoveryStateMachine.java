package com.dexadvanced.multimonitor;

import android.view.Display;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DEV8 independent event-driven recovery & handoff state machine.
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Completely separate from DEV2 Virtual Mouse Reset.</li>
 *   <li>Uses stable-identity directional routes via {@link DisplayTopologyRegistry}; wired→wireless
 *       NEVER unlocks wireless→wired.</li>
 *   <li>Uses a single execution token per drag session so stale workers cannot execute after cancel.</li>
 *   <li>Never overwrites {@code firstCrossingDirection} on a subsequent pointer return.</li>
 *   <li>Tracks native continuous drag handoff using the 6-state capability model instead of
 *       hardcoding permanent impossibility or faking support.</li>
 * </ul>
 */
final class EdgeSnapRecoveryStateMachine {
    static final long PENDING_CANDIDATE_MAX_AGE_MS = 1_500L;
    static final long CROSSING_TIMEOUT_MS = 2_000L;
    static final long HANDOFF_TIMEOUT_MS = 2_500L;
    static final long VERIFY_TIMEOUT_MS = 3_000L;

    enum Mode {
        OFF(0, "off"),
        EXACT_TASK_TRANSFER(1, "exact_task_transfer"),
        CONTINUOUS_NATIVE_HANDOFF(2, "continuous_native_handoff");

        final int code;
        final String label;

        Mode(int code, String label) {
            this.code = code;
            this.label = label;
        }

        static Mode fromCode(int code) {
            for (Mode m : values()) {
                if (m.code == code) return m;
            }
            return OFF;
        }
    }

    enum HandoffCapability {
        UNKNOWN,
        PROBING,
        SUPPORTED_VERIFIED,
        UNSUPPORTED_CONFIRMED,
        PERMISSION_DENIED,
        SEMANTICS_INCOMPATIBLE
    }

    enum State {
        IDLE,
        DRAG_CANDIDATE,
        TASK_IDENTIFIED,
        SOURCE_DRAG_ACTIVE,
        SHARED_EDGE_APPROACHED,
        DEV2_RESET_OBSERVED,
        POINTER_CROSSED,
        NATIVE_HANDOFF_IN_PROGRESS,
        TASK_TRANSFER_IN_PROGRESS,
        DESTINATION_TASK_VERIFIED,
        DESTINATION_DRAG_ACTIVE,
        CONTINUOUS_DRAG_VERIFIED,
        COMPLETED,
        CANCELLED,
        FAILED
    }

    /** Strict DEV8 verification outcomes (never treats exit code 0 alone as success). */
    enum TransferVerdict {
        MOVE_REQUESTED,
        MOVE_ACCEPTED,
        MOVE_COMMITTED,
        MOVED_TO_TARGET,
        MOVED_TO_WRONG_DISPLAY,
        TASK_NOT_MOVED,
        TASK_VANISHED,
        WINDOWING_MODE_CHANGED_UNEXPECTEDLY,
        TRANSFER_UNVERIFIED,
        EXACT_TARGET_TRANSFER_UNSUPPORTED,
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
            long normMs,
            long receiptMs
    ) {
        boolean isMoveGesture() {
            return ctrlType == 0;
        }
    }

    record TransferRequest(
            long dragSessionId,
            long executionToken,
            long topologyGeneration,
            int taskId,
            int sourceDisplayId,
            int targetDisplayId,
            String methodKey,
            String originalBounds,
            String snappedBounds
    ) {}

    record Snapshot(
            State state,
            Mode mode,
            HandoffCapability handoffCapability,
            long dragSessionId,
            long executionToken,
            long topologyGeneration,
            int identifiedTaskId,
            String taskIdentificationSource,
            int ctrlType,
            int sourceDisplayId,
            int intendedTargetDisplayId,
            int actualTaskDisplayId,
            String firstCrossingDirection,
            int lastPointerDisplay,
            TriState pointerReturnedToSource,
            String originalTaskBounds,
            String restoredTaskBounds,
            String destinationTaskBounds,
            TriState pointerLockReleased,
            TriState pointerCrossed,
            String snapOutcome,
            String nativeTransferMethod,
            long commandLatencyMs,
            long totalVerifyLatencyMs,
            TriState taskTransferVerified,
            TriState continuousDragVerified,
            String recoveryVerdict,
            String abortReason,
            boolean transferAttemptedThisCrossing
    ) {}

    private final Map<String, String> verifiedRuntimeRoutes = new LinkedHashMap<>();

    private Mode mode = Mode.OFF;
    private HandoffCapability handoffCapability = HandoffCapability.UNKNOWN;
    private State state = State.IDLE;
    private long dragSessionId;
    private long executionToken;
    private long topologyGeneration;
    private int identifiedTaskId = -1;
    private String taskIdentificationSource = "UNKNOWN";
    private int ctrlType = -1;
    private int sourceDisplayId = -1;
    private int intendedTargetDisplayId = -1;
    private int actualTaskDisplayId = -1;
    private String firstCrossingDirection = "UNKNOWN";
    private int lastPointerDisplay = -1;
    private TriState pointerReturnedToSource = TriState.UNKNOWN;
    private String originalTaskBounds = "UNKNOWN";
    private String restoredTaskBounds = "UNKNOWN";
    private String destinationTaskBounds = "UNKNOWN";
    private TriState pointerLockReleased = TriState.UNKNOWN;
    private TriState pointerCrossed = TriState.UNKNOWN;
    private String snapOutcome = "UNKNOWN";
    private String nativeTransferMethod = "NONE";
    private long commandLatencyMs = -1L;
    private long totalVerifyLatencyMs = -1L;
    private TriState taskTransferVerified = TriState.UNKNOWN;
    private TriState continuousDragVerified = TriState.UNKNOWN;
    private String recoveryVerdict = "UNKNOWN";
    private String abortReason = "";
    private boolean transferAttemptedThisCrossing;
    private long resetObservedMs = -1L;
    private long crossingMs = -1L;
    private PendingDragCandidate pendingCandidate;

    static String routeKey(int sourceDisplayId, int targetDisplayId) {
        return sourceDisplayId + "->" + targetDisplayId;
    }

    synchronized void setMode(Mode next) {
        mode = next == null ? Mode.OFF : next;
        if (mode == Mode.OFF && !isTerminalLocked()) {
            cancelLocked("mode_off");
        }
    }

    synchronized Mode mode() { return mode; }

    synchronized void setHandoffCapability(HandoffCapability capability) {
        handoffCapability = capability == null ? HandoffCapability.UNKNOWN : capability;
    }

    synchronized HandoffCapability handoffCapability() { return handoffCapability; }

    synchronized void setTopologyGeneration(long generation) {
        topologyGeneration = generation;
    }

    /** Records an EXACT verified directional route (never unlocks the reverse direction!). */
    synchronized void markExactRouteVerified(int sourceDisplayId, int targetDisplayId, String methodKey) {
        if (sourceDisplayId < Display.DEFAULT_DISPLAY || targetDisplayId < Display.DEFAULT_DISPLAY
                || sourceDisplayId == targetDisplayId || methodKey == null || methodKey.isBlank()) {
            return;
        }
        // Strict rule: moveToNextDisplay is relative, NEVER an exact-target route capability!
        if (NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT.equals(methodKey)) {
            return;
        }
        verifiedRuntimeRoutes.put(routeKey(sourceDisplayId, targetDisplayId), methodKey);
    }

    synchronized void invalidateRoute(int sourceDisplayId, int targetDisplayId) {
        verifiedRuntimeRoutes.remove(routeKey(sourceDisplayId, targetDisplayId));
    }

    synchronized String verifiedExactMethod(int sourceDisplayId, int targetDisplayId) {
        return verifiedRuntimeRoutes.get(routeKey(sourceDisplayId, targetDisplayId));
    }

    synchronized Map<String, String> snapshotVerifiedRoutes() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(verifiedRuntimeRoutes));
    }

    synchronized String formatVerifiedRoutes() {
        if (verifiedRuntimeRoutes.isEmpty()) return "none";
        StringBuilder sb = new StringBuilder();
        for (var entry : verifiedRuntimeRoutes.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append('d').append(entry.getKey().replace("->", "->d"))
                    .append(" (").append(entry.getValue()).append(')');
        }
        return sb.toString();
    }

    synchronized void clearVerifiedRoutes() {
        verifiedRuntimeRoutes.clear();
    }

    synchronized State state() { return state; }
    synchronized long executionToken() { return executionToken; }
    synchronized PendingDragCandidate pendingCandidate() { return pendingCandidate; }

    synchronized void onDragCandidate(PendingDragCandidate candidate) {
        if (candidate == null || candidate.taskId() <= 0 || candidate.displayId() < Display.DEFAULT_DISPLAY) return;
        if (!candidate.isMoveGesture()) return; // Ignore resize gestures (ctrlType != 0)
        pendingCandidate = candidate;
        if (state == State.IDLE || isTerminalLocked()) {
            state = State.DRAG_CANDIDATE;
        }
    }

    synchronized void onDragSessionStart(long sessionId, long nowMs, long topoGen) {
        executionToken++;
        resetSessionFieldsLocked(sessionId, topoGen);
        state = State.SOURCE_DRAG_ACTIVE;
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
                state = State.TASK_IDENTIFIED;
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
            cancelLocked("resize_gesture_ctrlType=" + newCtrlType);
            return false;
        }
        if (identifiedTaskId > 0 && identifiedTaskId != taskId) return false;
        identifiedTaskId = taskId;
        taskIdentificationSource = source == null ? "UNKNOWN" : source;
        ctrlType = newCtrlType;
        if (sourceDisplayId < 0 && displayId >= Display.DEFAULT_DISPLAY) sourceDisplayId = displayId;
        if ("UNKNOWN".equals(originalTaskBounds) && bounds != null && !bounds.isEmpty()) {
            originalTaskBounds = bounds;
        }
        if (state == State.SOURCE_DRAG_ACTIVE) {
            state = State.TASK_IDENTIFIED;
        }
        return true;
    }

    synchronized void onSharedEdgeApproach(long sessionId, int fromDisplayId, int toDisplayId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        state = State.SHARED_EDGE_APPROACHED;
    }

    synchronized void onDev2ResetObserved(long sessionId, int fromDisplayId, int toDisplayId, long nowMs) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        if (sourceDisplayId < 0) sourceDisplayId = fromDisplayId;
        if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
        resetObservedMs = nowMs;
        state = State.DEV2_RESET_OBSERVED;
    }

    synchronized void onPointerLockReleased(long sessionId) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        pointerLockReleased = TriState.TRUE;
    }

    synchronized void onPointerDisplayChanged(long sessionId, int fromDisplayId, int toDisplayId, long nowMs) {
        if (sessionId != dragSessionId || isTerminalLocked()) return;
        lastPointerDisplay = toDisplayId;

        // First crossing direction is immutable once recorded — NEVER overwritten by a later return!
        if ("UNKNOWN".equals(firstCrossingDirection) && fromDisplayId >= 0 && toDisplayId >= 0 && fromDisplayId != toDisplayId) {
            firstCrossingDirection = "d" + fromDisplayId + "->d" + toDisplayId;
            if (intendedTargetDisplayId < 0) intendedTargetDisplayId = toDisplayId;
            crossingMs = nowMs;
            pointerCrossed = TriState.TRUE;
            pointerReturnedToSource = TriState.FALSE;
            if (state == State.DEV2_RESET_OBSERVED || state == State.SHARED_EDGE_APPROACHED
                    || state == State.SOURCE_DRAG_ACTIVE || state == State.TASK_IDENTIFIED) {
                state = State.POINTER_CROSSED;
            }
            return;
        }

        // Subsequent return back to the source display before transfer runs -> cancel pending recovery!
        if (pointerCrossed == TriState.TRUE && toDisplayId == sourceDisplayId) {
            pointerReturnedToSource = TriState.TRUE;
            if (state != State.TASK_TRANSFER_IN_PROGRESS
                    && state != State.DESTINATION_TASK_VERIFIED
                    && state != State.DESTINATION_DRAG_ACTIVE) {
                cancelLocked("pointer_returned_to_source");
            }
        }
    }

    synchronized void onSnapOutcome(long sessionId, int taskId, String outcome, String bounds) {
        if (sessionId != dragSessionId) return;
        if (identifiedTaskId > 0 && taskId > 0 && taskId != identifiedTaskId) return;
        if (outcome != null && !outcome.isEmpty()) snapOutcome = outcome;
        if (bounds != null && !bounds.isEmpty() && !"UNKNOWN".equals(bounds)) {
            if ("UNKNOWN".equals(restoredTaskBounds)) restoredTaskBounds = bounds;
        }
    }

    /** Returns {@code true} only if {@code token} is still the active non-cancelled session token. */
    synchronized boolean isTokenCurrent(long sessionId, long token, long expectedTopoGen) {
        return sessionId == dragSessionId
                && token == executionToken
                && expectedTopoGen == topologyGeneration
                && !isTerminalLocked();
    }

    /**
     * Evaluates all DEV8 fail-closed preconditions before queuing a single-shot transfer.
     * Never returns a request when mode is OFF, taskId is unknown, ctrlType!=0, target is d0
     * ineligible, or no exact-target verified route exists.
     */
    synchronized TransferRequest evaluateExactTransferTrigger(
            long sessionId,
            DisplayTopologyRegistry topology,
            long nowMs,
            PhysicalButtonStateObserver.ButtonState buttonState
    ) {
        if (mode == Mode.OFF) return null;
        if (sessionId != dragSessionId || isTerminalLocked()) return null;
        if (transferAttemptedThisCrossing) return null;

        if (mode == Mode.CONTINUOUS_NATIVE_HANDOFF) {
            if (handoffCapability != HandoffCapability.SUPPORTED_VERIFIED) {
                abortReason = "handoff_" + handoffCapability.name();
                recoveryVerdict = "UNSUPPORTED";
                return null;
            }
            if (buttonState != PhysicalButtonStateObserver.ButtonState.PRESSED) {
                abortReason = "physical_button_state_" + buttonState.name();
                recoveryVerdict = "CANCELLED";
                return null;
            }
        }
        if (resetObservedMs > 0L && crossingMs < 0L && nowMs - resetObservedMs > CROSSING_TIMEOUT_MS) {
            cancelLocked("crossing_timeout");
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
        if (topology != null && !topology.isDesktopTransferTargetEligible(intendedTargetDisplayId)) {
            abortReason = "target_display_not_desktop_eligible:d" + intendedTargetDisplayId;
            return null;
        }
        if (pointerReturnedToSource == TriState.TRUE) {
            cancelLocked("pointer_returned_to_source");
            return null;
        }
        if (pointerLockReleased != TriState.TRUE || pointerCrossed != TriState.TRUE) return null;

        String method = verifiedExactMethod(sourceDisplayId, intendedTargetDisplayId);
        if (method == null || method.isBlank() || NativeTaskTransfer.METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT.equals(method)) {
            abortReason = "exact_target_transfer_unsupported";
            recoveryVerdict = TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED.name();
            return null;
        }

        transferAttemptedThisCrossing = true;
        nativeTransferMethod = method;
        state = (mode == Mode.CONTINUOUS_NATIVE_HANDOFF)
                ? State.NATIVE_HANDOFF_IN_PROGRESS
                : State.TASK_TRANSFER_IN_PROGRESS;
        return new TransferRequest(
                dragSessionId, executionToken, topologyGeneration,
                identifiedTaskId, sourceDisplayId, intendedTargetDisplayId,
                method, originalTaskBounds, restoredTaskBounds);
    }

    synchronized void onTransferResult(
            long sessionId,
            long token,
            TransferVerdict verdict,
            int actualDisplayId,
            long cmdLatencyMs,
            long verifyLatencyMs,
            String finalBounds,
            String detail
    ) {
        if (sessionId != dragSessionId || token != executionToken) return;
        actualTaskDisplayId = actualDisplayId;
        commandLatencyMs = cmdLatencyMs;
        totalVerifyLatencyMs = verifyLatencyMs;
        if (finalBounds != null && !finalBounds.isEmpty()) destinationTaskBounds = finalBounds;
        recoveryVerdict = verdict.name();

        switch (verdict) {
            case MOVED_TO_TARGET -> {
                taskTransferVerified = TriState.TRUE;
                state = State.DESTINATION_TASK_VERIFIED;
                if (mode == Mode.CONTINUOUS_NATIVE_HANDOFF && handoffCapability == HandoffCapability.SUPPORTED_VERIFIED) {
                    state = State.DESTINATION_DRAG_ACTIVE;
                } else {
                    continuousDragVerified = TriState.UNKNOWN;
                    abortReason = "handoff_capability=" + handoffCapability.name();
                }
            }
            case MOVED_TO_WRONG_DISPLAY -> {
                taskTransferVerified = TriState.FALSE;
                invalidateRoute(sourceDisplayId, intendedTargetDisplayId);
                abortReason = "wrong_display_d" + actualDisplayId + (detail == null ? "" : ":" + detail);
                state = State.FAILED;
            }
            case EXACT_TARGET_TRANSFER_UNSUPPORTED, PERMISSION_DENIED -> {
                taskTransferVerified = TriState.FALSE;
                abortReason = verdict.name() + (detail == null || detail.isEmpty() ? "" : ":" + detail);
                state = State.FAILED;
            }
            default -> {
                taskTransferVerified = (verdict == TransferVerdict.UNKNOWN || verdict == TransferVerdict.TRANSFER_UNVERIFIED)
                        ? TriState.UNKNOWN : TriState.FALSE;
                abortReason = verdict.name() + (detail == null || detail.isEmpty() ? "" : ":" + detail);
                state = State.FAILED;
            }
        }
    }

    synchronized void onTopologyChanged(long newGeneration, String reason) {
        topologyGeneration = newGeneration;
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
        executionToken++;
        if (!isTerminalLocked()) cancelLocked(reason);
    }

    private void cancelLocked(String reason) {
        abortReason = reason == null ? "cancelled" : reason;
        if ("UNKNOWN".equals(recoveryVerdict)) recoveryVerdict = "CANCELLED";
        state = State.CANCELLED;
    }

    private boolean isTerminalLocked() {
        return state == State.COMPLETED || state == State.CANCELLED || state == State.FAILED;
    }

    private void resetSessionFieldsLocked(long sessionId, long topoGen) {
        dragSessionId = sessionId;
        topologyGeneration = topoGen;
        identifiedTaskId = -1;
        taskIdentificationSource = "UNKNOWN";
        ctrlType = -1;
        sourceDisplayId = -1;
        intendedTargetDisplayId = -1;
        actualTaskDisplayId = -1;
        firstCrossingDirection = "UNKNOWN";
        lastPointerDisplay = -1;
        pointerReturnedToSource = TriState.UNKNOWN;
        originalTaskBounds = "UNKNOWN";
        restoredTaskBounds = "UNKNOWN";
        destinationTaskBounds = "UNKNOWN";
        pointerLockReleased = TriState.UNKNOWN;
        pointerCrossed = TriState.UNKNOWN;
        snapOutcome = "UNKNOWN";
        nativeTransferMethod = "NONE";
        commandLatencyMs = -1L;
        totalVerifyLatencyMs = -1L;
        taskTransferVerified = TriState.UNKNOWN;
        continuousDragVerified = TriState.UNKNOWN;
        recoveryVerdict = "UNKNOWN";
        abortReason = "";
        transferAttemptedThisCrossing = false;
        resetObservedMs = -1L;
        crossingMs = -1L;
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                state, mode, handoffCapability,
                dragSessionId, executionToken, topologyGeneration,
                identifiedTaskId, taskIdentificationSource, ctrlType,
                sourceDisplayId, intendedTargetDisplayId, actualTaskDisplayId,
                firstCrossingDirection, lastPointerDisplay, pointerReturnedToSource,
                originalTaskBounds, restoredTaskBounds, destinationTaskBounds,
                pointerLockReleased, pointerCrossed, snapOutcome,
                nativeTransferMethod, commandLatencyMs, totalVerifyLatencyMs,
                taskTransferVerified, continuousDragVerified,
                recoveryVerdict, abortReason, transferAttemptedThisCrossing);
    }
}
