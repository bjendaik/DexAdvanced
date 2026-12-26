package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV8 diagnostic observer & event parser (strictly read-only, non-blocking).
 *
 * <p>Upgrades over DEV7:
 * <ul>
 *   <li>Uses {@link ClockDomainSynchronizer} to handle post-suspend ~7.8s monotonic-to-boottime
 *       discontinuities without rejecting valid drag candidates.</li>
 *   <li>Correlates {@code ResizeTaskPositioner}, {@code MultiDisplayTaskMover},
 *       {@code DesktopModeTouchEventListener}, and {@code PointerChoreographer} using receipt
 *       time + taskId + displayId (never drops candidates solely due to monotonic clock jump).</li>
 *   <li>Distinguishes source/destination edge tiling ({@code onAppTiled}), maximization
 *       ({@code willMaximize=true} / {@code toggle_desktop_task_size}), {@code ACTION_CANCEL},
 *       {@code MultiDisplayTaskMover.onMoveEnd} ({@code sameDisplay=true/false}), and
 *       {@code deferring move due to ongoing bounds restore transition}.</li>
 *   <li>Preserves independent {@code FirstCrossingDirection}, {@code LastPointerDisplay}, and
 *       {@code PointerReturnedToSource} fields.</li>
 * </ul>
 */
final class EdgeSnapDiagnostics {
    static final long POST_RESET_OBSERVE_MS = 2_000L;
    static final long PENDING_CANDIDATE_MAX_AGE_MS = EdgeSnapRecoveryStateMachine.PENDING_CANDIDATE_MAX_AGE_MS;
    static final int MAX_TIMELINE_EVENTS = 320;
    static final int MAX_LOG_LINES = 600;
    static final int MAX_SESSION_HISTORY = 8;
    static final int MAX_REPORT_CHARS = 220_000;
    static final int MAX_WMSHELL_LINES = 80;

    private static final Pattern MONOTONIC_STAMP = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s+");
    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|tid|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern CTRL_TYPE_PATTERN = Pattern.compile(
            "ctrlType\\s*[=:]\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_ID_PATTERN = Pattern.compile(
            "displayId\\s*[=:]\\s*(\\d{1,4})", Pattern.CASE_INSENSITIVE);
    private static final Pattern TRANSITION_ID_PATTERN = Pattern.compile(
            "(?:Transition|transitionId)\\s*[#:=]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_MOVE_PAIR_PATTERN = Pattern.compile(
            "display_move\\s*\\([^)]*?(?:tid\\s*=\\s*(\\d{1,7}))?[^)]*?(\\d{1,4})\\s*->\\s*(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_CHANGE_TARGET_PATTERN = Pattern.compile(
            "(?:displayId\\s*(?:->|changed to|=)\\s*|destinationDisplayId\\s*[=:]\\s*|toDisplay(?:Id)?\\s*[=:]\\s*|move(?:Root)?TaskToDisplay\\s*\\(\\s*\\d+\\s*,\\s*)(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECT_PATTERN = Pattern.compile(
            "Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern WINDOWING_MODE_PATTERN = Pattern.compile(
            "(?:windowingMode|mode)\\s*[=:]\\s*([a-zA-Z0-9_]+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern STACK_TRACE_REJECT_PATTERN = Pattern.compile(
            "^\\s*at\\s+|Caused by:|\\.java:\\d+\\)|\\.kt:\\d+\\)|"
                    + "(?:SecurityException|IllegalArgumentException|NullPointerException|NoSuchMethodException|RemoteException):",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern WM_DRAG_START_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningStart"
                    + "|ShellWindowDecoration[^\\n]*onDragPositioningStart"
                    + "|DesktopModeWindowDecorViewModel[^\\n]*(?:onDragPositioningStart|startDrag)"
                    + "|DesktopModeTouchEventListener[^\\n]*onDragStart)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WM_DRAG_END_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningEnd"
                    + "|ShellWindowDecoration[^\\n]*onDragPositioningEnd)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MULTI_DISPLAY_MOVER_PATTERN = Pattern.compile(
            "MultiDisplayTaskMover[^\\n]*(?:onMoveUpdate|onMoveEnd|sameDisplay)", Pattern.CASE_INSENSITIVE);
    private static final Pattern BOUNDS_RESTORE_DEFERRED_PATTERN = Pattern.compile(
            "deferring move due to ongoing bounds restore transition", Pattern.CASE_INSENSITIVE);
    private static final Pattern APP_TILED_PATTERN = Pattern.compile(
            "\\bonAppTiled\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MAXIMIZE_PATTERN = Pattern.compile(
            "willMaximize\\s*=\\s*true|toggle_desktop_task_size\\s*\\([^)]*maximize\\s*=\\s*true",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION_CANCEL_PATTERN = Pattern.compile(
            "\\bACTION_CANCEL\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ACTION_UP_PATTERN = Pattern.compile(
            "\\bACTION_UP\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_HANDLER_PATTERN = Pattern.compile(
            "handleSnapResizingTaskOnDrag|handleSnapResizingTask", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_INDICATOR_CREATED_PATTERN = Pattern.compile(
            "createVisualIndicator|new\\s+DesktopModeVisualIndicator|DexSnappingGuide[^\\n]*create",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_RELEASED_PATTERN = Pattern.compile(
            "releaseVisualIndicator|hideVisualIndicator|clearVisualIndicator|dismissVisualIndicator"
                    + "|NO_INDICATOR|\\bsnapType\\s*[=:]\\s*0\\b|\\bmLastSnapType\\s*[=:]\\s*0\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_COMMITTED_PATTERN = Pattern.compile(
            "commitSnap|snapCommitted|onWindowSnappingCommitted|moveTaskToSplit"
                    + "|TO_SPLIT_(?:LEFT|RIGHT)(?!_INDICATOR)\\b|entering\\s+split",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_ACTIVATED_PATTERN = Pattern.compile(
            "TO_SPLIT_(?:LEFT|RIGHT)_INDICATOR|setVisualIndicator(?!.*NO_INDICATOR)"
                    + "|showVisualIndicator|DexSnappingGuide[^\\n]*show|DexSnappingGuideWindow"
                    + "|onWindowSnappingChanged|\\bmLastSnapType\\s*[=:]\\s*[1-9]|\\bsnapType\\s*[=:]\\s*[1-9]"
                    + "|snapping\\s*(?:show|guide|bound)|tiling\\s*(?:indicator|preview|show|snap|activate)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_REJECT_PATTERN = Pattern.compile(
            "moveHomeTaskToTop|moveTaskToFront|moveTaskToBack|moveToTop",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_PATTERN = Pattern.compile(
            "(?:display_move\\s*\\(|addMoveToDisplayChanges|onTaskMovedToDisplay"
                    + "|moveTaskToDisplay|moveRootTaskToDisplay|reparent[^\\n]*display"
                    + "|task[^\\n]*displayId\\s*(?:->|changed to)"
                    + "|DesktopTasksController[^\\n]*move(?:ToDisplay|ToNextDisplay))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOREOGRAPHER_DRAG_END_PATTERN = Pattern.compile(
            "PointerChoreographer[^\\n]*(?:Window drag finished|drag finished)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "PointerChoreographer|ResizeTaskPositioner|ShellWindowDecoration"
                    + "|MultiDisplayTaskMover|DesktopModeTouchEventListener|CaptionController"
                    + "|DesktopTasksController|DesktopModeVisualIndicator|DesktopModeWindowDecor"
                    + "|ChangeTransitionController|display_move|addMoveToDisplayChanges"
                    + "|handleSnapResizingTask|shouldRestoreBoundsOnMove|onAppTiled"
                    + "|willMaximize|toggle_desktop_task_size|deferring move due to ongoing"
                    + "|ShellTaskOrganizer|DexSnapping|DexDocking|DeXWindowDrag|MultiTasking"
                    + "|setVisualIndicator|releaseVisualIndicator|hideVisualIndicator|clearVisualIndicator"
                    + "|createVisualIndicator|onDragPositioningStart|onDragPositioningEnd"
                    + "|TO_SPLIT_(?:LEFT|RIGHT)|Window drag finished|ACTION_CANCEL|\\b(?:mLast)?snapType\\s*[=:]",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WMSHELL_FILTER = Pattern.compile(
            "Desktop|Snap|Dock|Tiling|Drag|TaskPositioner|MultiDisplayTaskMover|RootTaskDesks|Freeform|Indicator|Edge|Display|Split",
            Pattern.CASE_INSENSITIVE);

    enum EventType {
        DRAG_SESSION_START,
        DRAGGED_TASK_IDENTIFIED,
        WM_DRAG_START,
        WM_DRAG_END,
        MULTI_DISPLAY_MOVER_EVENT,
        BOUNDS_RESTORE_DEFERRED,
        SHARED_EDGE_APPROACH,
        SNAP_INDICATOR_CREATED,
        SNAP_INDICATOR_ACTIVATED,
        SNAP_INDICATOR_RELEASED,
        SNAP_HANDLER_EXECUTED,
        EDGE_TILING_COMMITTED,
        MAXIMIZE_COMMITTED,
        SNAP_COMMITTED,
        SNAP_RECOVERED,
        ACTION_CANCEL_OBSERVED,
        ACTION_UP_OBSERVED,
        VIRTUAL_MOUSE_RESET,
        POINTER_CHOREOGRAPHER_DRAG_END,
        POINTER_DISPLAY_CHANGED,
        NATIVE_TRANSFER_ATTEMPT,
        NATIVE_TRANSFER_RESULT,
        TASK_DISPLAY_CHANGED,
        CONTINUOUS_DRAG_VERIFIED,
        TRANSFER_SUCCESS,
        TRANSFER_FAILED
    }

    enum TriState { TRUE, FALSE, UNKNOWN }

    interface RecoverySignalListener {
        void onDragCandidate(EdgeSnapRecoveryStateMachine.PendingDragCandidate candidate);
        void onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int ctrlType, String bounds, String source);
        void onSnapOutcome(long sessionId, int taskId, String outcome, String bounds);
        void onWmDragEnd(long sessionId, int taskId, int displayId);
    }

    record TimelineEvent(
            long dragSessionId,
            long normMs,
            long rawLogMs,
            long receiptMs,
            long estDeliveryLagMs,
            boolean orderingAmbiguous,
            boolean monotonicConverted,
            EventType type,
            int sourceDisplayId,
            int targetDisplayId,
            float rawX,
            float rawY,
            float dpX,
            float dpY,
            int taskId,
            int transitionId,
            String detail
    ) {
        String format() {
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#manual";
            String disp = sourceDisplayId >= 0 ? "d" + sourceDisplayId : "d?";
            if (targetDisplayId >= 0) disp += "->d" + targetDisplayId;
            String pos = (Float.isFinite(rawX) && Float.isFinite(rawY))
                    ? String.format(Locale.US, "raw=(%.1f,%.1f)", rawX, rawY) : "raw=unknown";
            String task = taskId > 0 ? "task=" + taskId : "task=UNKNOWN";
            String tr = transitionId > 0 ? " tr=" + transitionId : "";
            String ts;
            if (monotonicConverted && rawLogMs >= 0) {
                ts = "norm=" + normMs + "ms (mono=" + rawLogMs + "ms recv=" + receiptMs + "ms lag=" + estDeliveryLagMs + "ms"
                        + (orderingAmbiguous ? " AMBIG" : "") + ")";
            } else {
                ts = "t=" + normMs + "ms" + (receiptMs >= 0 && receiptMs != normMs ? " (recv=" + receiptMs + "ms)" : "");
            }
            return "[" + sid + "] " + ts + " " + type.name() + " " + disp + " " + pos + " " + task + tr
                    + (detail.isEmpty() ? "" : " | " + detail);
        }
    }

    record BufferedLogLine(long dragSessionId, long normMs, long rawLogMs, long receiptMs, long estLagMs, String text) {
        String format() {
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#manual";
            return "[" + sid + " norm=" + normMs + " mono=" + rawLogMs + " recv=" + receiptMs + " lag=" + estLagMs + "] " + text;
        }
    }

    record LogEvidence(
            EventType type,
            int taskId,
            int ctrlType,
            int sourceDisplayId,
            int targetDisplayId,
            int transitionId,
            String bounds,
            String windowingMode,
            String line
    ) {}

    record OutcomeSummary(
            long dragSessionId,
            int identifiedTaskId,
            String taskIdentificationSource,
            int sourceDisplayId,
            int intendedTargetDisplayId,
            int actualTaskDisplayId,
            String firstCrossingDirection,
            int lastPointerDisplay,
            TriState pointerReturnedToSource,
            String originalTaskBounds,
            String restoredTaskBounds,
            String destinationTaskBounds,
            TriState resetCommandSent,
            TriState dragLockReleased,
            long resetToDragEndMs,
            TriState pointerDisplayChanged,
            String snapOutcome,
            boolean actionCancelObserved,
            boolean actionUpObserved,
            boolean boundsRestoreDeferredObserved,
            String lastMoverState,
            String transitionIds,
            String nativeTransferMethod,
            long commandLatencyMs,
            long verifyLatencyMs,
            TriState taskDisplayChanged,
            String taskMatchStatus,
            TriState continuousDragVerified,
            String recoveryVerdict,
            String abortReason
    ) {}

    private static final class SessionState {
        final long id;
        int identifiedTaskId = -1;
        String taskIdentificationSource = "UNKNOWN";
        int ctrlType = -1;
        int sourceDisplayId = -1;
        int intendedTargetDisplayId = -1;
        int actualTaskDisplayId = -1;
        String firstCrossingDirection = "UNKNOWN";
        int lastPointerDisplay = -1;
        TriState pointerReturnedToSource = TriState.UNKNOWN;
        String originalBounds = "UNKNOWN";
        String restoredBounds = "UNKNOWN";
        String destinationBounds = "UNKNOWN";
        long resetSentNormMs = -1L;
        long dragEndNormMs = -1L;
        boolean resetSent;
        boolean resetFailed;
        boolean dragEndSeen;
        boolean wmDragEnded;
        boolean pointerMoved;
        boolean actionCancelObserved;
        boolean actionUpObserved;
        boolean boundsRestoreDeferred;
        String lastMoverState = "UNKNOWN";
        String snapOutcome = "UNKNOWN";
        final List<Integer> transitions = new ArrayList<>();
        String nativeTransferMethod = "NONE";
        long commandLatencyMs = -1L;
        long verifyLatencyMs = -1L;
        boolean taskMovedVerified;
        String taskMatchStatus = "UNKNOWN";
        boolean continuousDragVerified;
        String recoveryVerdict = "UNKNOWN";
        String abortReason = "";
        boolean archived;

        SessionState(long id, int sourceDisplayId, int targetDisplayId) {
            this.id = id;
            this.sourceDisplayId = sourceDisplayId;
            this.intendedTargetDisplayId = targetDisplayId;
        }

        void addTransition(int trId) {
            if (trId > 0 && !transitions.contains(trId) && transitions.size() < 8) {
                transitions.add(trId);
            }
        }

        OutcomeSummary toSummary() {
            long resetToEnd = (resetSentNormMs >= 0L && dragEndNormMs >= resetSentNormMs)
                    ? (dragEndNormMs - resetSentNormMs) : -1L;
            String trStr = transitions.isEmpty() ? "UNKNOWN"
                    : transitions.stream().map(String::valueOf).reduce((a, b) -> a + "," + b).orElse("UNKNOWN");
            return new OutcomeSummary(
                    id, identifiedTaskId, taskIdentificationSource,
                    sourceDisplayId, intendedTargetDisplayId, actualTaskDisplayId,
                    firstCrossingDirection, lastPointerDisplay, pointerReturnedToSource,
                    originalBounds, restoredBounds, destinationBounds,
                    resetSent ? TriState.TRUE : (resetFailed ? TriState.FALSE : TriState.UNKNOWN),
                    dragEndSeen ? TriState.TRUE : TriState.UNKNOWN, resetToEnd,
                    pointerMoved ? TriState.TRUE : TriState.UNKNOWN,
                    snapOutcome, actionCancelObserved, actionUpObserved,
                    boundsRestoreDeferred, lastMoverState, trStr,
                    nativeTransferMethod, commandLatencyMs, verifyLatencyMs,
                    taskMovedVerified ? TriState.TRUE : TriState.UNKNOWN, taskMatchStatus,
                    continuousDragVerified ? TriState.TRUE : TriState.UNKNOWN,
                    recoveryVerdict, abortReason);
        }
    }

    private final Deque<TimelineEvent> events = new ArrayDeque<>();
    private final Deque<BufferedLogLine> logBuffer = new ArrayDeque<>();
    private final Deque<OutcomeSummary> sessionHistory = new ArrayDeque<>();
    private final ClockDomainSynchronizer clockSync = new ClockDomainSynchronizer();
    private final AtomicBoolean logRunning = new AtomicBoolean(false);
    private volatile java.lang.Process logProcess;
    private volatile Thread logThread;
    private volatile String logCollectorStatus = "IDLE";
    private volatile long totalLinesRead;
    private volatile long matchedLines;
    private volatile RecoverySignalListener listener;
    private volatile String latestManualTransferSummary = "NONE";
    private volatile String lastDedupeKey = "";

    private long nextSessionId = 1L;
    private SessionState currentSession;
    private EdgeSnapRecoveryStateMachine.PendingDragCandidate pendingCandidate;

    void setRecoverySignalListener(RecoverySignalListener listener) { this.listener = listener; }
    ClockDomainSynchronizer clockSync() { return clockSync; }

    void recalibrateClockDirect() {
        long direct = ClockDomainSynchronizer.sampleDirectOffsetMs();
        clockSync.recalibrateDirect(direct);
    }

    synchronized void recordManualTransferSummary(String summary) {
        latestManualTransferSummary = summary == null ? "NONE" : summary;
    }

    synchronized String latestManualTransferSummary() { return latestManualTransferSummary; }
    synchronized long currentSessionId() { return currentSession != null ? currentSession.id : 0L; }

    synchronized long beginDragSession(long nowElapsedMs, String detail) {
        return beginDragSession(nowElapsedMs, nowElapsedMs, -1, -1, detail);
    }

    synchronized long beginDragSession(long sourceMs, long readMs, int sourceDisplayId, int targetDisplayId, String detail) {
        archiveCurrentSessionLocked();
        SessionState s = new SessionState(nextSessionId++, sourceDisplayId, targetDisplayId);
        currentSession = s;
        recordLocked(s.id, EventType.DRAG_SESSION_START, sourceMs, -1L, readMs, 0L, false, false,
                sourceDisplayId, targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, -1, detail);

        // Correlate using receiptMs (robust against ~7.8s post-suspend monotonic offset jumps!).
        EdgeSnapRecoveryStateMachine.PendingDragCandidate cand = pendingCandidate;
        if (cand != null && cand.isMoveGesture()) {
            long leadByReceipt = readMs - cand.receiptMs();
            if (leadByReceipt >= -250L && leadByReceipt <= PENDING_CANDIDATE_MAX_AGE_MS) {
                s.identifiedTaskId = cand.taskId();
                s.taskIdentificationSource = cand.source();
                s.ctrlType = cand.ctrlType();
                if (s.sourceDisplayId < 0 && cand.displayId() >= Display.DEFAULT_DISPLAY) {
                    s.sourceDisplayId = cand.displayId();
                }
                if (!cand.bounds().isEmpty() && !"UNKNOWN".equals(cand.bounds())) {
                    s.originalBounds = cand.bounds();
                }
                recordLocked(s.id, EventType.DRAGGED_TASK_IDENTIFIED, cand.normMs(), -1L, cand.receiptMs(),
                        leadByReceipt, false, false,
                        s.sourceDisplayId, s.intendedTargetDisplayId,
                        Float.NaN, Float.NaN, Float.NaN, Float.NaN, cand.taskId(), -1,
                        "src=" + cand.source() + " ctrlType=" + cand.ctrlType()
                                + " bounds=" + cand.bounds() + " receiptLeadMs=" + leadByReceipt);
                pendingCandidate = null;
            } else if (leadByReceipt > PENDING_CANDIDATE_MAX_AGE_MS) {
                pendingCandidate = null;
            }
        }
        return s.id;
    }

    synchronized void identifyDraggedTask(long nowElapsedMs, int taskId, int sourceDisplayId, String detail) {
        if (taskId <= 0 || currentSession == null) return;
        currentSession.identifiedTaskId = taskId;
        currentSession.taskIdentificationSource = "EXPLICIT";
        if (currentSession.sourceDisplayId < 0 && sourceDisplayId >= Display.DEFAULT_DISPLAY) {
            currentSession.sourceDisplayId = sourceDisplayId;
        }
        recordLocked(currentSession.id, EventType.DRAGGED_TASK_IDENTIFIED, nowElapsedMs, -1L, nowElapsedMs,
                0L, false, false, currentSession.sourceDisplayId, currentSession.intendedTargetDisplayId,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId, -1, detail);
    }

    synchronized void recordManualOrTransferEvent(
            boolean isManualTest, EventType type, long nowElapsedMs,
            int sourceDisplayId, int targetDisplayId, int taskId, String detail
    ) {
        long sid = isManualTest ? 0L : (currentSession != null ? currentSession.id : 0L);
        recordLocked(sid, type, nowElapsedMs, -1L, nowElapsedMs, 0L, false, false,
                sourceDisplayId, targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId, -1, detail);
    }

    synchronized void record(EventType type, long sourceMs, long readMs, int sourceDisplayId, int targetDisplayId,
                             float rawX, float rawY, float dpX, float dpY, int taskId, String detail) {
        long sid = (type == EventType.NATIVE_TRANSFER_ATTEMPT || type == EventType.NATIVE_TRANSFER_RESULT)
                ? 0L : (currentSession != null ? currentSession.id : 0L);
        recordLocked(sid, type, sourceMs, -1L, readMs, 0L, false, false,
                sourceDisplayId, targetDisplayId, rawX, rawY, dpX, dpY, taskId, -1, detail);
    }

    private void recordLocked(
            long sessionId, EventType type, long normMs, long rawLogMs, long receiptMs,
            long estLagMs, boolean ambiguous, boolean monotonicConverted,
            int sourceDisplayId, int targetDisplayId, float rawX, float rawY, float dpX, float dpY,
            int taskId, int transitionId, String detail
    ) {
        String safeDetail = detail == null ? "" : detail;
        SessionState s = currentSession;
        boolean matchesCurrent = s != null && sessionId == s.id && sessionId > 0L;
        int effSrc = sourceDisplayId;
        int effDst = targetDisplayId;
        if (matchesCurrent) {
            if (effSrc < 0 && s.sourceDisplayId >= 0) effSrc = s.sourceDisplayId;
            if (effDst < 0 && s.intendedTargetDisplayId >= 0) effDst = s.intendedTargetDisplayId;
            s.addTransition(transitionId);
            switch (type) {
                case SHARED_EDGE_APPROACH -> {
                    if (sourceDisplayId >= 0) s.sourceDisplayId = sourceDisplayId;
                    if (targetDisplayId >= 0) s.intendedTargetDisplayId = targetDisplayId;
                }
                case VIRTUAL_MOUSE_RESET -> {
                    if (safeDetail.contains("result=ok")) {
                        s.resetSent = true;
                        s.resetSentNormMs = normMs >= 0L ? normMs : receiptMs;
                    } else if (safeDetail.contains("result=fail")) {
                        s.resetFailed = true;
                    }
                }
                case POINTER_CHOREOGRAPHER_DRAG_END -> {
                    s.dragEndSeen = true;
                    s.dragEndNormMs = normMs >= 0L ? normMs : receiptMs;
                }
                case WM_DRAG_END -> s.wmDragEnded = true;
                case MULTI_DISPLAY_MOVER_EVENT -> s.lastMoverState = compact(safeDetail, 120);
                case BOUNDS_RESTORE_DEFERRED -> s.boundsRestoreDeferred = true;
                case ACTION_CANCEL_OBSERVED -> s.actionCancelObserved = true;
                case ACTION_UP_OBSERVED -> s.actionUpObserved = true;
                case EDGE_TILING_COMMITTED -> s.snapOutcome = "SOURCE_OR_EDGE_TILING";
                case MAXIMIZE_COMMITTED -> s.snapOutcome = "MAXIMIZED";
                case SNAP_COMMITTED -> {
                    if ("UNKNOWN".equals(s.snapOutcome)) s.snapOutcome = "SNAP_COMMITTED";
                }
                case POINTER_DISPLAY_CHANGED -> {
                    s.pointerMoved = true;
                    s.lastPointerDisplay = targetDisplayId;
                    if ("UNKNOWN".equals(s.firstCrossingDirection) && sourceDisplayId >= 0 && targetDisplayId >= 0 && sourceDisplayId != targetDisplayId) {
                        s.firstCrossingDirection = "d" + sourceDisplayId + "->d" + targetDisplayId;
                        s.pointerReturnedToSource = TriState.FALSE;
                    } else if (!"UNKNOWN".equals(s.firstCrossingDirection) && targetDisplayId == s.sourceDisplayId) {
                        s.pointerReturnedToSource = TriState.TRUE;
                    }
                }
                case TASK_DISPLAY_CHANGED -> {
                    boolean verifiedDumpsys = safeDetail.contains("verified_by_dumpsys");
                    if (verifiedDumpsys && taskId > 0) {
                        s.taskMovedVerified = true;
                        s.actualTaskDisplayId = targetDisplayId;
                        s.taskMatchStatus = "VERIFIED_DUMPSYS";
                    } else if (s.identifiedTaskId > 0 && taskId == s.identifiedTaskId) {
                        s.taskMovedVerified = true;
                        if (targetDisplayId >= 0) s.actualTaskDisplayId = targetDisplayId;
                        s.taskMatchStatus = "EXACT_MATCH";
                    } else if (s.identifiedTaskId > 0 && taskId > 0 && !s.taskMovedVerified) {
                        s.taskMatchStatus = "MISMATCH(expected=" + s.identifiedTaskId + ",saw=" + taskId + ")";
                    } else if (!s.taskMovedVerified) {
                        s.taskMatchStatus = "UNVERIFIED(no_identified_task)";
                    }
                }
                case CONTINUOUS_DRAG_VERIFIED -> s.continuousDragVerified = true;
                default -> {}
            }
        }
        if (events.size() >= MAX_TIMELINE_EVENTS) events.removeFirst();
        events.addLast(new TimelineEvent(
                sessionId, normMs, rawLogMs, receiptMs, estLagMs, ambiguous, monotonicConverted,
                type, effSrc, effDst, rawX, rawY, dpX, dpY, taskId, transitionId, safeDetail));
    }

    synchronized void observePointerDisplay(long nowMs, int displayId,
                                            float rawX, float rawY, float dpX, float dpY,
                                            boolean postReset) {
        if (displayId < Display.DEFAULT_DISPLAY || currentSession == null) return;
        SessionState s = currentSession;
        int prev = s.lastPointerDisplay;
        s.lastPointerDisplay = displayId;
        if (s.sourceDisplayId < 0) s.sourceDisplayId = displayId;
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId) {
            long resetDelta = s.resetSentNormMs >= 0L ? Math.max(0L, nowMs - s.resetSentNormMs) : -1L;
            String note = (postReset ? "post_reset" : "during_drag")
                    + (resetDelta >= 0L ? " +reset=" + resetDelta + "ms" : "");
            recordLocked(s.id, EventType.POINTER_DISPLAY_CHANGED, nowMs, -1L, nowMs, 0L, false, false,
                    prev, displayId, rawX, rawY, dpX, dpY, s.identifiedTaskId, -1, note);
        }
    }

    synchronized void finishPostResetObservation(long nowMs, long windowMs) {
        SessionState s = currentSession;
        if (s == null) return;
        OutcomeSummary o = s.toSummary();
        String detail = "window=" + windowMs + "ms"
                + " firstCrossing=" + o.firstCrossingDirection()
                + " lastPtr=d" + o.lastPointerDisplay()
                + " returned=" + o.pointerReturnedToSource()
                + " snap=" + o.snapOutcome()
                + " taskMoved=" + o.taskDisplayChanged();
        if (o.pointerDisplayChanged() == TriState.TRUE && o.taskDisplayChanged() == TriState.TRUE) {
            recordLocked(s.id, EventType.TRANSFER_SUCCESS, nowMs, -1L, nowMs, 0L, false, false,
                    s.sourceDisplayId, s.intendedTargetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, -1, detail);
        } else if ("SOURCE_OR_EDGE_TILING".equals(o.snapOutcome()) || "MAXIMIZED".equals(o.snapOutcome())) {
            recordLocked(s.id, EventType.TRANSFER_FAILED, nowMs, -1L, nowMs, 0L, false, false,
                    s.sourceDisplayId, s.intendedTargetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, -1, detail);
        }
        archiveCurrentSessionLocked();
    }

    synchronized void syncFromRecoverySnapshot(EdgeSnapRecoveryStateMachine.Snapshot snap) {
        if (snap == null || currentSession == null || snap.dragSessionId() != currentSession.id) return;
        SessionState s = currentSession;
        if (!"NONE".equals(snap.nativeTransferMethod())) s.nativeTransferMethod = snap.nativeTransferMethod();
        if (snap.commandLatencyMs() >= 0L) s.commandLatencyMs = snap.commandLatencyMs();
        if (snap.totalVerifyLatencyMs() >= 0L) s.verifyLatencyMs = snap.totalVerifyLatencyMs();
        if (snap.actualTaskDisplayId() >= 0) s.actualTaskDisplayId = snap.actualTaskDisplayId();
        if (!"UNKNOWN".equals(snap.restoredTaskBounds())) s.restoredBounds = snap.restoredTaskBounds();
        if (!"UNKNOWN".equals(snap.destinationTaskBounds())) s.destinationBounds = snap.destinationTaskBounds();
        if (!"UNKNOWN".equals(snap.recoveryVerdict())) s.recoveryVerdict = snap.recoveryVerdict();
        if (!snap.abortReason().isEmpty()) s.abortReason = snap.abortReason();
    }

    private void archiveCurrentSessionLocked() {
        SessionState s = currentSession;
        if (s == null || s.archived) return;
        s.archived = true;
        if (sessionHistory.size() >= MAX_SESSION_HISTORY) sessionHistory.removeFirst();
        sessionHistory.addLast(s.toSummary());
    }

    synchronized OutcomeSummary outcomeSummary() {
        if (currentSession != null) return currentSession.toSummary();
        if (!sessionHistory.isEmpty()) return sessionHistory.peekLast();
        return new OutcomeSummary(
                0L, -1, "UNKNOWN", -1, -1, -1,
                "UNKNOWN", -1, TriState.UNKNOWN,
                "UNKNOWN", "UNKNOWN", "UNKNOWN",
                TriState.UNKNOWN, TriState.UNKNOWN, -1L,
                TriState.UNKNOWN, "UNKNOWN", false, false, false, "UNKNOWN", "UNKNOWN",
                "NONE", -1L, -1L, TriState.UNKNOWN, "UNKNOWN", TriState.UNKNOWN, "UNKNOWN", "");
    }

    synchronized List<OutcomeSummary> snapshotSessionHistory() {
        List<OutcomeSummary> out = new ArrayList<>(sessionHistory);
        if (currentSession != null && !currentSession.archived) out.add(currentSession.toSummary());
        return out;
    }

    synchronized List<TimelineEvent> snapshotEvents() { return new ArrayList<>(events); }
    synchronized List<BufferedLogLine> snapshotLogs() { return new ArrayList<>(logBuffer); }

    void startLogCollector() {
        if (!logRunning.compareAndSet(false, true)) return;
        logCollectorStatus = "STARTING";
        recalibrateClockDirect();
        Thread t = new Thread(this::runLogCollector, "dex-snap-logcat");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        logThread = t;
        t.start();
    }

    void stopLogCollector() {
        logRunning.set(false);
        java.lang.Process p = logProcess;
        logProcess = null;
        if (p != null) {
            p.destroy();
            if (p.isAlive()) p.destroyForcibly();
        }
        logThread = null;
        if (!"STARTING".equals(logCollectorStatus)) logCollectorStatus = "STOPPED";
    }

    private void runLogCollector() {
        try {
            java.lang.Process p = new ProcessBuilder("/system/bin/logcat", "-T", "1", "-v", "monotonic")
                    .redirectErrorStream(true).start();
            logProcess = p;
            logCollectorStatus = "ACTIVE";
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (logRunning.get() && (line = reader.readLine()) != null) {
                    totalLinesRead++;
                    long receiptMs = SystemClock.elapsedRealtime();
                    if (!RELEVANT_LOG_LINE.matcher(line).find()) continue;
                    matchedLines++;
                    long monoMs = parseMonotonicMs(line);
                    ingestLogLine(line, monoMs, receiptMs);
                }
            }
            if (logRunning.get()) logCollectorStatus = "EXITED";
        } catch (Throwable ex) {
            if (logRunning.get()) {
                logCollectorStatus = "ERROR:" + ex.getClass().getSimpleName()
                        + (ex.getMessage() == null ? "" : ":" + compact(ex.getMessage(), 80));
            }
        } finally {
            logRunning.set(false);
            java.lang.Process p = logProcess;
            logProcess = null;
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    synchronized void ingestLogLine(String line, long rawMonotonicMs, long receiptElapsedMs) {
        if (line == null || line.isBlank()) return;
        String trimmed = compact(line, 260);
        // Deduplicate exact identical consecutive log lines.
        String dedupe = rawMonotonicMs + "|" + trimmed;
        if (dedupe.equals(lastDedupeKey)) return;
        lastDedupeKey = dedupe;

        ClockDomainSynchronizer.NormalizedSample sample = clockSync.normalize(rawMonotonicMs, receiptElapsedMs);
        LogEvidence ev = parseLogLineForEvidence(trimmed);

        long sid = (currentSession != null && !currentSession.archived) ? currentSession.id : 0L;
        RecoverySignalListener cb = listener;

        if (ev != null && ev.type() == EventType.WM_DRAG_START) {
            boolean belongsToCurrent = currentSession != null && !currentSession.archived
                    && !currentSession.dragEndSeen && !currentSession.wmDragEnded
                    && (currentSession.identifiedTaskId <= 0 || currentSession.identifiedTaskId == ev.taskId());
            if (ev.taskId() > 0 && ev.ctrlType() == 0) {
                var cand = new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                        ev.taskId(), ev.sourceDisplayId(), ev.ctrlType(),
                        ev.bounds(), ev.windowingMode(), "ResizeTaskPositioner",
                        sample.normalizedMs(), receiptElapsedMs);
                if (!belongsToCurrent) {
                    pendingCandidate = cand;
                    sid = 0L;
                    if (cb != null) cb.onDragCandidate(cand);
                } else {
                    currentSession.identifiedTaskId = ev.taskId();
                    currentSession.taskIdentificationSource = "ResizeTaskPositioner";
                    currentSession.ctrlType = ev.ctrlType();
                    if (currentSession.sourceDisplayId < 0 && ev.sourceDisplayId() >= 0) {
                        currentSession.sourceDisplayId = ev.sourceDisplayId();
                    }
                    if (!"UNKNOWN".equals(ev.bounds())) currentSession.originalBounds = ev.bounds();
                    if (cb != null) {
                        cb.onTaskIdentifiedLate(currentSession.id, ev.taskId(), ev.sourceDisplayId(),
                                ev.ctrlType(), ev.bounds(), "ResizeTaskPositioner");
                    }
                }
            }
        }

        if (logBuffer.size() >= MAX_LOG_LINES) logBuffer.removeFirst();
        logBuffer.addLast(new BufferedLogLine(sid, sample.normalizedMs(), rawMonotonicMs,
                receiptElapsedMs, sample.estimatedDeliveryLatencyMs(), trimmed));

        if (ev != null) {
            recordLocked(sid, ev.type(), sample.normalizedMs(), rawMonotonicMs, receiptElapsedMs,
                    sample.estimatedDeliveryLatencyMs(), sample.orderingAmbiguous(), rawMonotonicMs >= 0L,
                    ev.sourceDisplayId(), ev.targetDisplayId(), Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    ev.taskId(), ev.transitionId(), ev.line());
            if (cb != null && sid > 0L) {
                if (ev.type() == EventType.EDGE_TILING_COMMITTED || ev.type() == EventType.MAXIMIZE_COMMITTED
                        || ev.type() == EventType.SNAP_HANDLER_EXECUTED) {
                    cb.onSnapOutcome(sid, ev.taskId(), ev.type().name(), ev.bounds());
                } else if (ev.type() == EventType.WM_DRAG_END) {
                    cb.onWmDragEnd(sid, ev.taskId(), ev.sourceDisplayId());
                }
            }
        }
    }

    static long parseMonotonicMs(String logcatLine) {
        if (logcatLine == null) return -1L;
        Matcher m = MONOTONIC_STAMP.matcher(logcatLine);
        if (!m.find()) return -1L;
        try {
            double seconds = Double.parseDouble(m.group(1));
            if (!Double.isFinite(seconds) || seconds < 0.0) return -1L;
            return Math.round(seconds * 1000.0);
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    static LogEvidence parseLogLineForEvidence(String line) {
        if (line == null || line.isBlank()) return null;
        if (STACK_TRACE_REJECT_PATTERN.matcher(line).find()) return null;

        int taskId = extractInt(TASK_ID_PATTERN, line, -1);
        int ctrlType = extractInt(CTRL_TYPE_PATTERN, line, -1);
        int srcDisp = extractInt(DISPLAY_ID_PATTERN, line, -1);
        int dstDisp = extractInt(DISPLAY_CHANGE_TARGET_PATTERN, line, -1);
        int trId = extractInt(TRANSITION_ID_PATTERN, line, -1);
        String bounds = extractBounds(line);
        String mode = extractString(WINDOWING_MODE_PATTERN, line, "unknown");

        Matcher dm = DISPLAY_MOVE_PAIR_PATTERN.matcher(line);
        if (dm.find()) {
            if (taskId <= 0 && dm.group(1) != null) taskId = safeParseInt(dm.group(1), -1);
            srcDisp = safeParseInt(dm.group(2), srcDisp);
            dstDisp = safeParseInt(dm.group(3), dstDisp);
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (BOUNDS_RESTORE_DEFERRED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.BOUNDS_RESTORE_DEFERRED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (MULTI_DISPLAY_MOVER_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.MULTI_DISPLAY_MOVER_EVENT, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (APP_TILED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.EDGE_TILING_COMMITTED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (MAXIMIZE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.MAXIMIZE_COMMITTED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (WM_DRAG_START_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.WM_DRAG_START, taskId, ctrlType, srcDisp, -1, trId,
                    bounds, mode, compact(line, 200));
        }
        if (WM_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.WM_DRAG_END, taskId, ctrlType, srcDisp, -1, trId,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_HANDLER_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_HANDLER_EXECUTED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_INDICATOR_CREATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_CREATED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_RELEASED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_RELEASED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_COMMITTED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_COMMITTED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_ACTIVATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_ACTIVATED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (ACTION_CANCEL_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.ACTION_CANCEL_OBSERVED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (ACTION_UP_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.ACTION_UP_OBSERVED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (!TASK_DISPLAY_CHANGE_REJECT_PATTERN.matcher(line).find()
                && TASK_DISPLAY_CHANGE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType, srcDisp, dstDisp, trId,
                    bounds, mode, compact(line, 200));
        }
        if (CHOREOGRAPHER_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.POINTER_CHOREOGRAPHER_DRAG_END, taskId, ctrlType, srcDisp, -1, trId,
                    bounds, mode, compact(line, 200));
        }
        return null;
    }

    static String renderReport(
            String timestampIso,
            String manufacturer,
            String model,
            String androidRelease,
            int androidApi,
            String oneUiPlatform,
            int shizukuUid,
            String dev2SettingsSummary,
            String clockStatus,
            long topologyGeneration,
            String displayIdentitiesSummary,
            String routeCapabilitiesSummary,
            String exactTransferSupport,
            String handoffCapabilityState,
            String buttonObserverSummary,
            String manualTransferSummary,
            OutcomeSummary outcome,
            List<OutcomeSummary> sessions,
            List<TimelineEvent> timeline,
            List<BufferedLogLine> logs,
            String firmwareContext
    ) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.8 — Exact Task Transfer & Native Drag Handoff Diagnostic\n");
        sb.append("timestamp=").append(timestampIso).append('\n');
        sb.append("device=").append(manufacturer).append(' ').append(model)
                .append(" android=").append(androidRelease).append(" (API ").append(androidApi).append(")")
                .append(" oneUiPlatform=").append(oneUiPlatform)
                .append(" shizukuUid=").append(shizukuUid).append('\n');
        sb.append("DEV2RegressionStatus=UNCHANGED (uinput, REL_X=1, 2dp, 0.5dp, 20ms, 0ms default)\n");
        sb.append("clockCalibration=").append(clockStatus).append('\n');
        sb.append("topologyGeneration=").append(topologyGeneration).append('\n');
        sb.append("stableDisplays:\n").append(displayIdentitiesSummary).append('\n');
        sb.append("directionalRoutes=").append(routeCapabilitiesSummary).append('\n');
        sb.append("exactTargetTransferCapability=").append(exactTransferSupport).append('\n');
        sb.append("nativeDragHandoffCapability=").append(handoffCapabilityState).append('\n');
        sb.append("physicalButtonObserver=").append(buttonObserverSummary).append('\n');
        sb.append("latestManualTransfer=").append(manualTransferSummary).append('\n');
        sb.append("dev2Settings=").append(dev2SettingsSummary).append("\n\n");

        sb.append("=== DEV8 SESSION OUTCOME ===\n");
        sb.append("DragSessionId=").append(outcome.dragSessionId() > 0 ? "s#" + outcome.dragSessionId() : "NONE").append('\n');
        sb.append("IdentifiedTaskId=").append(outcome.identifiedTaskId() > 0 ? outcome.identifiedTaskId() : "UNKNOWN").append('\n');
        sb.append("TaskIdentificationSource=").append(outcome.taskIdentificationSource()).append('\n');
        sb.append("SourceDisplayId=").append(outcome.sourceDisplayId() >= 0 ? outcome.sourceDisplayId() : "UNKNOWN").append('\n');
        sb.append("IntendedTargetDisplayId=").append(outcome.intendedTargetDisplayId() >= 0 ? outcome.intendedTargetDisplayId() : "UNKNOWN").append('\n');
        sb.append("ActualTaskDisplayId=").append(outcome.actualTaskDisplayId() >= 0 ? outcome.actualTaskDisplayId() : "UNKNOWN").append('\n');
        sb.append("FirstCrossingDirection=").append(outcome.firstCrossingDirection()).append('\n');
        sb.append("LastPointerDisplay=").append(outcome.lastPointerDisplay() >= 0 ? "d" + outcome.lastPointerDisplay() : "UNKNOWN").append('\n');
        sb.append("PointerReturnedToSource=").append(outcome.pointerReturnedToSource()).append('\n');
        sb.append("OriginalTaskBounds=").append(outcome.originalTaskBounds()).append('\n');
        sb.append("RestoredTaskBounds=").append(outcome.restoredTaskBounds()).append('\n');
        sb.append("DestinationTaskBounds=").append(outcome.destinationTaskBounds()).append('\n');
        sb.append("PointerLockReleased=").append(outcome.dragLockReleased())
                .append(outcome.resetToDragEndMs() >= 0 ? " (+" + outcome.resetToDragEndMs() + "ms norm after reset)" : "").append('\n');
        sb.append("PointerCrossed=").append(outcome.pointerDisplayChanged()).append('\n');
        sb.append("SnapOutcome=").append(outcome.snapOutcome()).append('\n');
        sb.append("ActionCancelObserved=").append(outcome.actionCancelObserved() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("ActionUpObserved=").append(outcome.actionUpObserved() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("BoundsRestoreDeferred=").append(outcome.boundsRestoreDeferredObserved() ? "TRUE" : "UNKNOWN").append('\n');
        sb.append("MultiDisplayTaskMoverLast=").append(outcome.lastMoverState()).append('\n');
        sb.append("TransitionIds=").append(outcome.transitionIds()).append('\n');
        sb.append("NativeTransferMethod=").append(outcome.nativeTransferMethod()).append('\n');
        sb.append("CommandLatencyMs=").append(outcome.commandLatencyMs() >= 0 ? outcome.commandLatencyMs() : "UNKNOWN")
                .append(" VerifyLatencyMs=").append(outcome.verifyLatencyMs() >= 0 ? outcome.verifyLatencyMs() : "UNKNOWN").append('\n');
        sb.append("TaskTransferVerified=").append(outcome.taskDisplayChanged())
                .append(" (").append(outcome.taskMatchStatus()).append(")\n");
        sb.append("ContinuousDragVerified=").append(outcome.continuousDragVerified()).append('\n');
        sb.append("FinalVerdict=").append(outcome.recoveryVerdict()).append('\n');
        sb.append("AbortReason=").append(outcome.abortReason().isEmpty() ? "NONE" : outcome.abortReason()).append("\n\n");

        if (sessions != null && !sessions.isEmpty()) {
            sb.append("=== SESSION HISTORY (").append(sessions.size()).append(" recent) ===\n");
            for (OutcomeSummary s : sessions) {
                sb.append("- s#").append(s.dragSessionId())
                        .append(" firstCross=").append(s.firstCrossingDirection())
                        .append(" lastPtr=").append(s.lastPointerDisplay() >= 0 ? "d" + s.lastPointerDisplay() : "?")
                        .append(" ret=").append(s.pointerReturnedToSource())
                        .append(" task=").append(s.identifiedTaskId() > 0 ? s.identifiedTaskId() : "UNKNOWN")
                        .append(" snap=").append(s.snapOutcome())
                        .append(" tr=").append(s.transitionIds())
                        .append(" taskMoved=").append(s.taskDisplayChanged()).append('\n');
            }
            sb.append('\n');
        }

        sb.append("=== NORMALIZED TIMELINE (").append(timeline.size()).append(" events; s#manual=isolated) ===\n");
        if (timeline.isEmpty()) {
            sb.append("(no drag events captured yet)\n");
        } else {
            for (TimelineEvent ev : timeline) {
                if (!appendSafe(sb, "- " + ev.format() + "\n")) break;
            }
        }
        if (firmwareContext != null && !firmwareContext.isEmpty()) {
            sb.append("\n=== ONE UI 9 WMSHELL / TASKS (READ-ONLY) ===\n");
            appendSafe(sb, firmwareContext + "\n");
        }
        sb.append("\n=== FILTERED LOGCAT RING BUFFER (").append(logs.size()).append(" lines) ===\n");
        if (logs.isEmpty()) {
            sb.append("(no matching lines buffered yet)\n");
        } else {
            for (BufferedLogLine line : logs) {
                if (!appendSafe(sb, line.format() + "\n")) break;
            }
        }
        return sb.toString();
    }

    String buildReport(
            String dev2SettingsSummary,
            DisplayTopologyRegistry topology,
            String exactTransferSupport,
            String handoffCapabilityState,
            String buttonObserverSummary
    ) {
        recalibrateClockDirect();
        return renderReport(
                Instant.now().toString(),
                safeStr(() -> Build.MANUFACTURER),
                safeStr(() -> Build.MODEL),
                safeStr(() -> Build.VERSION.RELEASE),
                safeInt(() -> Build.VERSION.SDK_INT, -1),
                readOneUiPlatform(),
                safeInt(Process::myUid, -1),
                dev2SettingsSummary,
                clockSync.formatStatus(),
                topology != null ? topology.generation() : 0L,
                topology != null ? topology.formatDisplaysSummary() : "none",
                topology != null ? topology.formatRoutesSummary() : "none",
                exactTransferSupport,
                handoffCapabilityState,
                buttonObserverSummary,
                latestManualTransferSummary,
                outcomeSummary(),
                snapshotSessionHistory(),
                snapshotEvents(),
                snapshotLogs(),
                collectFirmwareSnapContext()
        );
    }

    private static String collectFirmwareSnapContext() {
        java.lang.Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/timeout", "-k", "2", "4",
                    "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell")
                    .redirectErrorStream(true).start();
            List<String> matched = new ArrayList<>();
            int read = 0;
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null && ++read <= 4000) {
                    if (WMSHELL_FILTER.matcher(line).find()) {
                        matched.add(compact(line, 200));
                        if (matched.size() >= MAX_WMSHELL_LINES) break;
                    }
                }
            }
            p.waitFor();
            return matched.isEmpty() ? "(no matching lines)" : String.join("\n", matched);
        } catch (Throwable ex) {
            return "CMD_ERROR: " + ex.getClass().getSimpleName();
        } finally {
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    private static String extractBounds(String line) {
        if (line == null) return "UNKNOWN";
        Matcher m = RECT_PATTERN.matcher(line);
        if (!m.find()) return "UNKNOWN";
        return "Rect(" + m.group(1) + "," + m.group(2) + "-" + m.group(3) + "," + m.group(4) + ")";
    }

    private static int extractInt(Pattern p, String line, int fallback) {
        if (line == null) return fallback;
        Matcher m = p.matcher(line);
        return m.find() ? safeParseInt(m.group(1), fallback) : fallback;
    }

    private static String extractString(Pattern p, String line, String fallback) {
        if (line == null) return fallback;
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1) : fallback;
    }

    private static int safeParseInt(String s, int fallback) {
        try { return Integer.parseInt(s); } catch (NumberFormatException ignored) { return fallback; }
    }

    private static boolean appendSafe(StringBuilder sb, String line) {
        if (sb.length() + line.length() > MAX_REPORT_CHARS - 300) return false;
        sb.append(line);
        return true;
    }

    private static String compact(String text, int maxLen) {
        String single = text.replace('\r', ' ').replace('\n', ' ').trim();
        return single.length() <= maxLen ? single : single.substring(0, maxLen) + "…";
    }

    private static String readOneUiPlatform() {
        try { return Integer.toString(Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null)); }
        catch (Throwable ignored) { return "unknown"; }
    }

    private static String safeStr(java.util.concurrent.Callable<String> fn) {
        try { String v = fn.call(); return v == null ? "unknown" : v; } catch (Throwable ignored) { return "unknown"; }
    }

    private static int safeInt(java.util.concurrent.Callable<Integer> fn, int fallback) {
        try { Integer v = fn.call(); return v == null ? fallback : v; } catch (Throwable ignored) { return fallback; }
    }
}
