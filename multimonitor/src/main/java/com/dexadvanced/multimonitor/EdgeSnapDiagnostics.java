package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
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
 * DEV7 Edge Snap & Drag Session diagnostics (strictly read-only observer).
 *
 * <p>Fixes all DEV6 diagnostic defects observed on Galaxy S24 Ultra (Android 17, One UI 9):
 * <ol>
 *   <li>Identifies {@code taskId}, {@code ctrlType}, {@code displayId}, and bounds from
 *       {@code ResizeTaskPositioner.onDragPositioningStart/End}, {@code ShellWindowDecoration},
 *       and {@code DesktopModeWindowDecorViewModel}, including candidates logged 200–380ms
 *       BEFORE {@code PointerChoreographer.notifyWindowDragStarted}.</li>
 *   <li>Prevents new drag logs from attaching to a closed/previous session.</li>
 *   <li>Isolates Manual Native Task Transfer logs completely under {@code s#manual}.</li>
 *   <li>Rejects stack trace / exception lines so {@code moveRootTaskToDisplay} stack traces
 *       are never misclassified as {@code TASK_DISPLAY_CHANGED}.</li>
 *   <li>Prevents {@code setVisualIndicator} from being misclassified as {@code SNAP_INDICATOR_RELEASED}
 *       and adds {@code SNAP_INDICATOR_CREATED}, {@code SNAP_HANDLER_EXECUTED}, and {@code SNAP_RECOVERED}.</li>
 *   <li>Extracts {@code taskId} and {@code src->dst} displays from
 *       {@code display_move(tid=54215, 113->114)} and {@code addMoveToDisplayChanges}.</li>
 * </ol>
 */
final class EdgeSnapDiagnostics {
    static final long POST_RESET_OBSERVE_MS = 2_000L;
    static final long PENDING_CANDIDATE_MAX_AGE_MS = EdgeSnapRecoveryStateMachine.PENDING_CANDIDATE_MAX_AGE_MS;
    static final int MAX_TIMELINE_EVENTS = 280;
    static final int MAX_LOG_LINES = 600;
    static final int MAX_SESSION_HISTORY = 8;
    static final int MAX_REPORT_CHARS = 220_000;
    static final int MAX_WMSHELL_LINES = 80;
    static final int MAX_CONFIG_LINES = 80;

    private static final Pattern MONOTONIC_STAMP = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s+");
    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|tid|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern CTRL_TYPE_PATTERN = Pattern.compile(
            "ctrlType\\s*[=:]\\s*(-?\\d+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_ID_PATTERN = Pattern.compile(
            "displayId\\s*[=:]\\s*(\\d{1,4})", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_MOVE_PAIR_PATTERN = Pattern.compile(
            "display_move\\s*\\([^)]*?(?:tid\\s*=\\s*(\\d{1,7}))?[^)]*?(\\d{1,4})\\s*->\\s*(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_CHANGE_TARGET_PATTERN = Pattern.compile(
            "(?:displayId\\s*(?:->|changed to|=)\\s*|toDisplay(?:Id)?\\s*[=:]\\s*|move(?:Root)?TaskToDisplay\\s*\\(\\s*\\d+\\s*,\\s*)(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RECT_PATTERN = Pattern.compile(
            "Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern WINDOWING_MODE_PATTERN = Pattern.compile(
            "(?:windowingMode|mode)\\s*[=:]\\s*([a-zA-Z0-9_]+)", Pattern.CASE_INSENSITIVE);

    // Reject stack traces & exception dumps before classifying ANY log line.
    private static final Pattern STACK_TRACE_REJECT_PATTERN = Pattern.compile(
            "^\\s*at\\s+|Caused by:|\\.java:\\d+\\)|\\.kt:\\d+\\)|"
                    + "(?:SecurityException|IllegalArgumentException|NullPointerException|NoSuchMethodException|RemoteException):",
            Pattern.CASE_INSENSITIVE);

    // Drag start / end from WM Shell (ResizeTaskPositioner / ShellWindowDecoration / WindowDecorViewModel).
    private static final Pattern WM_DRAG_START_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningStart"
                    + "|ShellWindowDecoration[^\\n]*onDragPositioningStart"
                    + "|DesktopModeWindowDecorViewModel[^\\n]*(?:onDragPositioningStart|startDrag))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WM_DRAG_END_PATTERN = Pattern.compile(
            "(?:ResizeTaskPositioner[^\\n]*onDragPositioningEnd"
                    + "|ShellWindowDecoration[^\\n]*onDragPositioningEnd)",
            Pattern.CASE_INSENSITIVE);

    // Snap lifecycle patterns — strictly ordered to avoid DEV6 misclassifications!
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
            "TO_SPLIT_(?:LEFT|RIGHT)_INDICATOR"
                    + "|setVisualIndicator(?!.*NO_INDICATOR)"
                    + "|showVisualIndicator|DexSnappingGuide[^\\n]*show|DexSnappingGuideWindow"
                    + "|onWindowSnappingChanged|\\bmLastSnapType\\s*[=:]\\s*[1-9]|\\bsnapType\\s*[=:]\\s*[1-9]"
                    + "|snapping\\s*(?:show|guide|bound)"
                    + "|tiling\\s*(?:indicator|preview|show|snap|activate)",
            Pattern.CASE_INSENSITIVE);

    // Task display change patterns (reject stack ops AND stack traces!).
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
            "PointerChoreographer[^\\n]*(?:Window drag finished|drag finished|ACTION_CANCEL)",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "PointerChoreographer|ResizeTaskPositioner|ShellWindowDecoration"
                    + "|DesktopTasksController|DesktopModeVisualIndicator|DesktopModeWindowDecor"
                    + "|ChangeTransitionController|display_move|addMoveToDisplayChanges"
                    + "|handleSnapResizingTask|shouldRestoreBoundsOnMove"
                    + "|ShellTaskOrganizer|DexSnapping|DexDocking|DeXWindowDrag|MultiTasking"
                    + "|setVisualIndicator|releaseVisualIndicator|hideVisualIndicator|clearVisualIndicator"
                    + "|createVisualIndicator|onDragPositioningStart|onDragPositioningEnd"
                    + "|TO_SPLIT_(?:LEFT|RIGHT)|Window drag finished|\\b(?:mLast)?snapType\\s*[=:]",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern SETTINGS_FILTER = Pattern.compile(
            "snap|dock|split|tiling|desktop|dex|drag|freeform|multiwindow|pointer|topology|edge|mouse",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WMSHELL_FILTER = Pattern.compile(
            "Desktop|Snap|Dock|Tiling|Drag|TaskPositioner|Freeform|Indicator|Visual|Edge|Display|Split",
            Pattern.CASE_INSENSITIVE);

    private static final String[] ONEUI9_CANDIDATE_CLASSES = {
            "com.android.wm.shell.desktopmode.DesktopTasksController",
            "com.android.wm.shell.windowdecor.DesktopModeWindowDecorViewModel",
            "com.android.wm.shell.windowdecor.TaskPositioner",
            "com.android.wm.shell.desktopmode.DesktopModeDragToDesktopTransitionHandler",
            "com.android.wm.shell.desktopmode.DesktopModeVisualIndicator",
            "com.android.wm.shell.windowdecor.DesktopModeWindowDecoration",
            "com.android.wm.shell.freeform.DexSnappingGuide",
            "com.android.server.wm.DexDockingController",
            "com.samsung.android.multiwindow.IMultiTaskingBinder",
    };

    enum EventType {
        DRAG_SESSION_START,
        DRAGGED_TASK_IDENTIFIED,
        WM_DRAG_START,
        WM_DRAG_END,
        SHARED_EDGE_APPROACH,
        SNAP_INDICATOR_CREATED,
        SNAP_INDICATOR_ACTIVATED,
        SNAP_INDICATOR_RELEASED,
        SNAP_HANDLER_EXECUTED,
        SNAP_COMMITTED,
        SNAP_RECOVERED,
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

    /** Lightweight non-blocking listener notified when WM Shell signals arrive. */
    interface RecoverySignalListener {
        void onDragCandidate(EdgeSnapRecoveryStateMachine.PendingDragCandidate candidate);
        void onTaskIdentifiedLate(long sessionId, int taskId, int displayId, int ctrlType, String bounds, String source, long normMs);
        void onSnapDetected(long sessionId, int taskId, boolean handlerExecuted, boolean committed, String bounds);
        void onWmDragEnd(long sessionId, int taskId, int displayId);
    }

    static final class ClockNormalizer {
        private boolean initialized;
        private long offsetMs;
        private long samples;

        synchronized long normalize(long logMonotonicMs, long readElapsedMs) {
            if (logMonotonicMs < 0L || readElapsedMs < 0L) return -1L;
            long candidate = readElapsedMs - logMonotonicMs;
            if (!initialized || candidate < offsetMs) {
                offsetMs = candidate;
                initialized = true;
            }
            samples++;
            return logMonotonicMs + offsetMs;
        }

        synchronized long offsetMs() { return initialized ? offsetMs : 0L; }
        synchronized boolean hasOffset() { return initialized; }
        synchronized long samples() { return samples; }
    }

    record TimelineEvent(
            long dragSessionId,
            long normMs,
            long rawLogMs,
            long readMs,
            long clockOffsetMs,
            boolean monotonicConverted,
            EventType type,
            int sourceDisplayId,
            int targetDisplayId,
            float rawX,
            float rawY,
            float dpX,
            float dpY,
            int taskId,
            String detail
    ) {
        String format() {
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#manual";
            String disp = sourceDisplayId >= 0 ? "d" + sourceDisplayId : "d?";
            if (targetDisplayId >= 0) disp += "->d" + targetDisplayId;
            String pos = (Float.isFinite(rawX) && Float.isFinite(rawY))
                    ? String.format(Locale.US, "raw=(%.1f,%.1f)", rawX, rawY)
                    : "raw=unknown";
            String dpPos = (Float.isFinite(dpX) && Float.isFinite(dpY))
                    ? String.format(Locale.US, "dp=(%.1f,%.1f)", dpX, dpY)
                    : "dp=unknown";
            String task = taskId > 0 ? "task=" + taskId : "task=UNKNOWN";
            String ts;
            if (monotonicConverted && rawLogMs >= 0) {
                ts = "norm=" + normMs + "ms (mono=" + rawLogMs + "ms +off=" + clockOffsetMs + "ms read=" + readMs + "ms)";
            } else if (normMs >= 0) {
                ts = "t=" + normMs + "ms" + (readMs >= 0 && readMs != normMs ? " (read=" + readMs + "ms)" : "");
            } else {
                ts = "t=UNKNOWN (read=" + readMs + "ms)";
            }
            return "[" + sid + "] " + ts + " " + type.name() + " " + disp
                    + " " + pos + " " + dpPos + " " + task
                    + (detail.isEmpty() ? "" : " | " + detail);
        }
    }

    record BufferedLogLine(long dragSessionId, long normMs, long rawLogMs, long readMs, String text) {
        String format() {
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#manual";
            String ts = normMs >= 0
                    ? "norm=" + normMs + " mono=" + rawLogMs + " read=" + readMs
                    : "mono=UNKNOWN read=" + readMs;
            return "[" + sid + " " + ts + "] " + text;
        }
    }

    record LogEvidence(
            EventType type,
            int taskId,
            int ctrlType,
            int sourceDisplayId,
            int targetDisplayId,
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
            String originalTaskBounds,
            String snappedTaskBounds,
            String finalTaskBounds,
            TriState physicalButtonState,
            TriState resetCommandSent,
            TriState dragLockReleased,
            long resetToDragEndMs,
            TriState pointerDisplayChanged,
            String pointerMoveDetail,
            TriState snapIndicatorCreated,
            TriState snapIndicatorActivated,
            TriState snapIndicatorReleased,
            TriState snapHandlerExecuted,
            TriState snapCommitted,
            String nativeTransferMethod,
            long nativeTransferLatencyMs,
            TriState taskDisplayChanged,
            String taskMatchStatus,
            TriState nativeDragContinuationSupported,
            TriState continuousDragVerified,
            String recoveryVerdict,
            String abortReason,
            String transferVerdict
    ) {}

    private static final class SessionState {
        final long id;
        final long startNormMs;
        int identifiedTaskId = -1;
        String taskIdentificationSource = "UNKNOWN";
        int ctrlType = -1;
        int sourceDisplayId = -1;
        int targetDisplayId = -1;
        int actualTaskDisplayId = -1;
        int lastPointerDisplayId = -1;
        String originalBounds = "UNKNOWN";
        String snappedBounds = "UNKNOWN";
        String finalBounds = "UNKNOWN";
        long resetSentNormMs = -1L;
        long dragEndNormMs = -1L;
        boolean resetSent;
        boolean resetFailed;
        boolean dragEndSeen;
        boolean wmDragEnded;
        boolean pointerMoved;
        String pointerMoveDetail = "";
        boolean snapCreated;
        boolean snapActivated;
        boolean snapReleased;
        boolean snapHandlerExecuted;
        boolean snapCommitted;
        boolean taskMovedVerified;
        String taskMatchStatus = "UNKNOWN";
        String nativeTransferMethod = "NONE";
        long nativeTransferLatencyMs = -1L;
        boolean continuousDragVerified;
        String recoveryVerdict = "UNKNOWN";
        String abortReason = "";
        boolean archived;

        SessionState(long id, long startNormMs, int sourceDisplayId, int targetDisplayId) {
            this.id = id;
            this.startNormMs = startNormMs;
            this.sourceDisplayId = sourceDisplayId;
            this.targetDisplayId = targetDisplayId;
        }

        OutcomeSummary toSummary() {
            long resetToEnd = (resetSentNormMs >= 0L && dragEndNormMs >= resetSentNormMs)
                    ? (dragEndNormMs - resetSentNormMs) : -1L;
            TriState resetState = resetSent ? TriState.TRUE : (resetFailed ? TriState.FALSE : TriState.UNKNOWN);
            TriState dragEndState = dragEndSeen ? TriState.TRUE : TriState.UNKNOWN;
            TriState pointerState = pointerMoved ? TriState.TRUE : TriState.UNKNOWN;
            TriState taskState = taskMovedVerified ? TriState.TRUE : TriState.UNKNOWN;
            String verdict;
            if (pointerMoved && taskMovedVerified) {
                verdict = "MOVED_TO_TARGET";
            } else if (resetFailed || (snapCommitted && !taskMovedVerified)) {
                verdict = "NOT_MOVED";
            } else {
                verdict = "UNKNOWN";
            }
            return new OutcomeSummary(
                    id, identifiedTaskId, taskIdentificationSource,
                    sourceDisplayId, targetDisplayId, actualTaskDisplayId,
                    originalBounds, snappedBounds, finalBounds,
                    TriState.UNKNOWN, // Physical mouse button state unavailable without MONITOR_INPUT
                    resetState, dragEndState, resetToEnd,
                    pointerState, pointerMoveDetail,
                    snapCreated ? TriState.TRUE : TriState.UNKNOWN,
                    snapActivated ? TriState.TRUE : TriState.UNKNOWN,
                    snapReleased ? TriState.TRUE : TriState.UNKNOWN,
                    snapHandlerExecuted ? TriState.TRUE : TriState.UNKNOWN,
                    snapCommitted ? TriState.TRUE : TriState.UNKNOWN,
                    nativeTransferMethod, nativeTransferLatencyMs,
                    taskState, taskMatchStatus,
                    TriState.FALSE, // Non-root UID 2000 has no verified drag-ownership continuation API
                    continuousDragVerified ? TriState.TRUE : TriState.UNKNOWN,
                    recoveryVerdict, abortReason, verdict);
        }
    }

    private final Deque<TimelineEvent> events = new ArrayDeque<>();
    private final Deque<BufferedLogLine> logBuffer = new ArrayDeque<>();
    private final Deque<OutcomeSummary> sessionHistory = new ArrayDeque<>();
    private final ClockNormalizer clockNormalizer = new ClockNormalizer();
    private final AtomicBoolean logRunning = new AtomicBoolean(false);
    private volatile java.lang.Process logProcess;
    private volatile Thread logThread;
    private volatile String logCollectorStatus = "IDLE";
    private volatile long totalLinesRead;
    private volatile long matchedLines;
    private volatile RecoverySignalListener listener;
    private volatile String latestManualTransferSummary = "NONE";

    private long nextSessionId = 1L;
    private SessionState currentSession;
    private EdgeSnapRecoveryStateMachine.PendingDragCandidate pendingCandidate;

    void setRecoverySignalListener(RecoverySignalListener listener) {
        this.listener = listener;
    }

    synchronized void recordManualTransferSummary(String summary) {
        latestManualTransferSummary = summary == null ? "NONE" : summary;
    }

    synchronized String latestManualTransferSummary() {
        return latestManualTransferSummary;
    }

    synchronized long currentSessionId() {
        return currentSession != null ? currentSession.id : 0L;
    }

    synchronized long beginDragSession(long nowElapsedMs, String detail) {
        return beginDragSession(nowElapsedMs, nowElapsedMs, -1, -1, detail);
    }

    synchronized long beginDragSession(long sourceMs, long readMs, int sourceDisplayId, int targetDisplayId, String detail) {
        archiveCurrentSessionLocked();
        SessionState s = new SessionState(nextSessionId++, sourceMs, sourceDisplayId, targetDisplayId);
        currentSession = s;
        recordLocked(s.id, EventType.DRAG_SESSION_START, sourceMs, -1L, readMs, 0L, false,
                sourceDisplayId, targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, detail);

        // Bind recent ResizeTaskPositioner / ShellWindowDecoration candidate (observed 200-380ms early).
        EdgeSnapRecoveryStateMachine.PendingDragCandidate cand = pendingCandidate;
        if (cand != null && sourceMs - cand.normMs() <= PENDING_CANDIDATE_MAX_AGE_MS
                && sourceMs >= cand.normMs() - 150L && cand.isMoveGesture()) {
            s.identifiedTaskId = cand.taskId();
            s.taskIdentificationSource = cand.source();
            s.ctrlType = cand.ctrlType();
            if (s.sourceDisplayId < 0 && cand.displayId() >= Display.DEFAULT_DISPLAY) {
                s.sourceDisplayId = cand.displayId();
            }
            if (!cand.bounds().isEmpty() && !"UNKNOWN".equals(cand.bounds())) {
                s.originalBounds = cand.bounds();
            }
            recordLocked(s.id, EventType.DRAGGED_TASK_IDENTIFIED, cand.normMs(), -1L, readMs, 0L, false,
                    s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    cand.taskId(),
                    "src=" + cand.source() + " ctrlType=" + cand.ctrlType() + " bounds=" + cand.bounds()
                            + " leadMs=" + (sourceMs - cand.normMs()));
            pendingCandidate = null;
        } else if (cand != null && sourceMs - cand.normMs() > PENDING_CANDIDATE_MAX_AGE_MS) {
            pendingCandidate = null;
        }
        return s.id;
    }

    synchronized void identifyDraggedTask(long nowElapsedMs, int taskId, int sourceDisplayId, String detail) {
        if (taskId <= 0) return;
        SessionState s = currentSession;
        if (s == null) return;
        s.identifiedTaskId = taskId;
        s.taskIdentificationSource = "EXPLICIT";
        if (s.sourceDisplayId < 0 && sourceDisplayId >= Display.DEFAULT_DISPLAY) {
            s.sourceDisplayId = sourceDisplayId;
        }
        recordLocked(s.id, EventType.DRAGGED_TASK_IDENTIFIED, nowElapsedMs, -1L, nowElapsedMs, 0L, false,
                s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId, detail);
    }

    /** Isolates manual transfer events under session 0L (s#manual), never attaching to a drag session. */
    synchronized void recordManualOrTransferEvent(
            boolean isManualTest,
            EventType type,
            long nowElapsedMs,
            int sourceDisplayId,
            int targetDisplayId,
            int taskId,
            String detail
    ) {
        long sid = isManualTest ? 0L : (currentSession != null ? currentSession.id : 0L);
        recordLocked(sid, type, nowElapsedMs, -1L, nowElapsedMs, 0L, false,
                sourceDisplayId, targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId, detail);
    }

    synchronized void record(EventType type, long sourceMs, long readMs, int sourceDisplayId, int targetDisplayId,
                             float rawX, float rawY, float dpX, float dpY, int taskId, String detail) {
        long sid = (type == EventType.NATIVE_TRANSFER_ATTEMPT || type == EventType.NATIVE_TRANSFER_RESULT)
                ? 0L
                : (currentSession != null ? currentSession.id : 0L);
        recordLocked(sid, type, sourceMs, -1L, readMs, 0L, false,
                sourceDisplayId, targetDisplayId, rawX, rawY, dpX, dpY, taskId, detail);
    }

    private void recordLocked(
            long sessionId,
            EventType type,
            long normMs,
            long rawLogMs,
            long readMs,
            long clockOffsetMs,
            boolean monotonicConverted,
            int sourceDisplayId,
            int targetDisplayId,
            float rawX,
            float rawY,
            float dpX,
            float dpY,
            int taskId,
            String detail
    ) {
        String safeDetail = detail == null ? "" : detail;
        SessionState s = currentSession;
        boolean matchesCurrent = s != null && sessionId == s.id && sessionId > 0L;
        int effSrc = sourceDisplayId;
        int effDst = targetDisplayId;
        if (matchesCurrent) {
            if (effSrc < 0 && s.sourceDisplayId >= 0) effSrc = s.sourceDisplayId;
            if (effDst < 0 && s.targetDisplayId >= 0) effDst = s.targetDisplayId;
            switch (type) {
                case SHARED_EDGE_APPROACH -> {
                    if (sourceDisplayId >= 0) s.sourceDisplayId = sourceDisplayId;
                    if (targetDisplayId >= 0) s.targetDisplayId = targetDisplayId;
                }
                case VIRTUAL_MOUSE_RESET -> {
                    if (safeDetail.contains("result=ok")) {
                        s.resetSent = true;
                        s.resetSentNormMs = normMs >= 0L ? normMs : readMs;
                    } else if (safeDetail.contains("result=fail")) {
                        s.resetFailed = true;
                    }
                }
                case POINTER_CHOREOGRAPHER_DRAG_END -> {
                    s.dragEndSeen = true;
                    s.dragEndNormMs = normMs >= 0L ? normMs : readMs;
                }
                case WM_DRAG_END -> s.wmDragEnded = true;
                case POINTER_DISPLAY_CHANGED -> {
                    s.pointerMoved = true;
                    s.pointerMoveDetail = "d" + sourceDisplayId + "->d" + targetDisplayId;
                    if (s.sourceDisplayId < 0 && sourceDisplayId >= 0) s.sourceDisplayId = sourceDisplayId;
                    if (s.targetDisplayId < 0 && targetDisplayId >= 0) s.targetDisplayId = targetDisplayId;
                }
                case SNAP_INDICATOR_CREATED -> s.snapCreated = true;
                case SNAP_INDICATOR_ACTIVATED -> s.snapActivated = true;
                case SNAP_INDICATOR_RELEASED -> s.snapReleased = true;
                case SNAP_HANDLER_EXECUTED -> s.snapHandlerExecuted = true;
                case SNAP_COMMITTED -> s.snapCommitted = true;
                case SNAP_RECOVERED -> {
                    s.recoveryVerdict = "MOVED_TO_TARGET_CONTINUOUS_DRAG_UNSUPPORTED";
                    s.abortReason = "no_uid2000_drag_continuation_api";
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
                        safeDetail = safeDetail + " [taskMatch=EXACT]";
                    } else if (s.identifiedTaskId > 0 && taskId > 0) {
                        if (!s.taskMovedVerified) {
                            s.taskMatchStatus = "MISMATCH(expected=" + s.identifiedTaskId + ",saw=" + taskId + ")";
                        }
                        safeDetail = safeDetail + " [taskMatch=MISMATCH expected=" + s.identifiedTaskId + "]";
                    } else {
                        if (!s.taskMovedVerified) s.taskMatchStatus = "UNVERIFIED(no_identified_task)";
                        safeDetail = safeDetail + " [taskMatch=UNVERIFIED]";
                    }
                }
                case CONTINUOUS_DRAG_VERIFIED -> s.continuousDragVerified = true;
                default -> {}
            }
        }
        if (events.size() >= MAX_TIMELINE_EVENTS) events.removeFirst();
        events.addLast(new TimelineEvent(
                sessionId, normMs, rawLogMs, readMs, clockOffsetMs, monotonicConverted,
                type, effSrc, effDst, rawX, rawY, dpX, dpY, taskId, safeDetail));
    }

    synchronized void observePointerDisplay(long nowMs, int displayId,
                                            float rawX, float rawY, float dpX, float dpY,
                                            boolean postReset) {
        if (displayId < Display.DEFAULT_DISPLAY) return;
        SessionState s = currentSession;
        if (s == null) return;
        int prev = s.lastPointerDisplayId;
        s.lastPointerDisplayId = displayId;
        if (s.sourceDisplayId < 0) s.sourceDisplayId = displayId;
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId) {
            long resetDelta = s.resetSentNormMs >= 0L ? Math.max(0L, nowMs - s.resetSentNormMs) : -1L;
            String note = (postReset ? "post_reset" : "during_drag")
                    + (resetDelta >= 0L ? " +reset=" + resetDelta + "ms" : "");
            recordLocked(s.id, EventType.POINTER_DISPLAY_CHANGED, nowMs, -1L, nowMs, 0L, false,
                    prev, displayId, rawX, rawY, dpX, dpY, s.identifiedTaskId, note);
        }
    }

    synchronized void finishPostResetObservation(long nowMs, long windowMs) {
        SessionState s = currentSession;
        if (s == null) return;
        OutcomeSummary outcome = s.toSummary();
        String detail = "window=" + windowMs + "ms"
                + " resetSent=" + outcome.resetCommandSent()
                + " dragLockReleased=" + outcome.dragLockReleased()
                + " pointerChanged=" + outcome.pointerDisplayChanged()
                + " taskChanged=" + outcome.taskDisplayChanged()
                + " taskMatch=" + outcome.taskMatchStatus()
                + " verdict=" + outcome.transferVerdict();
        if ("MOVED_TO_TARGET".equals(outcome.transferVerdict())) {
            recordLocked(s.id, EventType.TRANSFER_SUCCESS, nowMs, -1L, nowMs, 0L, false,
                    s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, detail);
        } else if ("NOT_MOVED".equals(outcome.transferVerdict())) {
            recordLocked(s.id, EventType.TRANSFER_FAILED, nowMs, -1L, nowMs, 0L, false,
                    s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, detail);
        }
        archiveCurrentSessionLocked();
    }

    synchronized void syncFromRecoverySnapshot(EdgeSnapRecoveryStateMachine.Snapshot snap) {
        if (snap == null || currentSession == null || snap.dragSessionId() != currentSession.id) return;
        SessionState s = currentSession;
        if (!"NONE".equals(snap.nativeTransferMethod())) s.nativeTransferMethod = snap.nativeTransferMethod();
        if (snap.nativeTransferLatencyMs() >= 0L) s.nativeTransferLatencyMs = snap.nativeTransferLatencyMs();
        if (snap.actualTaskDisplayId() >= 0) s.actualTaskDisplayId = snap.actualTaskDisplayId();
        if (!"UNKNOWN".equals(snap.finalTaskBounds())) s.finalBounds = snap.finalTaskBounds();
        if (!"UNKNOWN".equals(snap.snappedTaskBounds())) s.snappedBounds = snap.snappedTaskBounds();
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
                "UNKNOWN", "UNKNOWN", "UNKNOWN",
                TriState.UNKNOWN, TriState.UNKNOWN, TriState.UNKNOWN, -1L,
                TriState.UNKNOWN, "",
                TriState.UNKNOWN, TriState.UNKNOWN, TriState.UNKNOWN,
                TriState.UNKNOWN, TriState.UNKNOWN,
                "NONE", -1L, TriState.UNKNOWN, "UNKNOWN",
                TriState.FALSE, TriState.UNKNOWN,
                "UNKNOWN", "", "UNKNOWN");
    }

    synchronized List<OutcomeSummary> snapshotSessionHistory() {
        List<OutcomeSummary> out = new ArrayList<>(sessionHistory);
        if (currentSession != null && !currentSession.archived) {
            out.add(currentSession.toSummary());
        }
        return out;
    }

    synchronized List<TimelineEvent> snapshotEvents() {
        return new ArrayList<>(events);
    }

    synchronized List<BufferedLogLine> snapshotLogs() {
        return new ArrayList<>(logBuffer);
    }

    synchronized long clockOffsetMs() { return clockNormalizer.offsetMs(); }
    synchronized long clockSamples() { return clockNormalizer.samples(); }

    void startLogCollector() {
        if (!logRunning.compareAndSet(false, true)) return;
        logCollectorStatus = "STARTING";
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
        if (!"STARTING".equals(logCollectorStatus)) {
            logCollectorStatus = "STOPPED";
        }
    }

    private void runLogCollector() {
        try {
            java.lang.Process p = new ProcessBuilder(
                    "/system/bin/logcat", "-T", "1", "-v", "monotonic")
                    .redirectErrorStream(true)
                    .start();
            logProcess = p;
            logCollectorStatus = "ACTIVE";
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (logRunning.get() && (line = reader.readLine()) != null) {
                    totalLinesRead++;
                    long readMs = SystemClock.elapsedRealtime();
                    if (!RELEVANT_LOG_LINE.matcher(line).find()) continue;
                    matchedLines++;
                    long monoMs = parseMonotonicMs(line);
                    ingestLogLine(line, monoMs, readMs);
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

    synchronized void ingestLogLine(String line, long rawMonotonicMs, long readElapsedMs) {
        long normMs = clockNormalizer.normalize(rawMonotonicMs, readElapsedMs);
        long effNorm = normMs >= 0L ? normMs : readElapsedMs;
        long offset = clockNormalizer.offsetMs();
        String trimmed = compact(line, 260);
        LogEvidence ev = parseLogLineForEvidence(trimmed);

        long sid = (currentSession != null && !currentSession.archived) ? currentSession.id : 0L;
        RecoverySignalListener cb = listener;

        // If a new WM_DRAG_START arrives after session ended or for a DIFFERENT task, NEVER attach to old session!
        if (ev != null && ev.type() == EventType.WM_DRAG_START) {
            boolean belongsToCurrent = currentSession != null && !currentSession.archived
                    && !currentSession.dragEndSeen && !currentSession.wmDragEnded
                    && (currentSession.identifiedTaskId <= 0 || currentSession.identifiedTaskId == ev.taskId());
            if (ev.taskId() > 0 && ev.ctrlType() == 0) {
                var cand = new EdgeSnapRecoveryStateMachine.PendingDragCandidate(
                        ev.taskId(), ev.sourceDisplayId(), ev.ctrlType(),
                        ev.bounds(), ev.windowingMode(), "ResizeTaskPositioner", effNorm);
                if (!belongsToCurrent) {
                    pendingCandidate = cand;
                    sid = 0L; // Keep unattached until beginDragSession binds it to the new session!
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
                                ev.ctrlType(), ev.bounds(), "ResizeTaskPositioner", effNorm);
                    }
                }
            }
        }

        if (logBuffer.size() >= MAX_LOG_LINES) logBuffer.removeFirst();
        logBuffer.addLast(new BufferedLogLine(sid, normMs, rawMonotonicMs, readElapsedMs, trimmed));

        if (ev != null) {
            recordLocked(sid, ev.type(), effNorm, rawMonotonicMs, readElapsedMs, offset, rawMonotonicMs >= 0L,
                    ev.sourceDisplayId(), ev.targetDisplayId(), Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    ev.taskId(), ev.line());
            if (cb != null && sid > 0L) {
                if (ev.type() == EventType.SNAP_HANDLER_EXECUTED || ev.type() == EventType.SNAP_COMMITTED
                        || ev.type() == EventType.SNAP_INDICATOR_ACTIVATED) {
                    cb.onSnapDetected(sid, ev.taskId(),
                            ev.type() == EventType.SNAP_HANDLER_EXECUTED,
                            ev.type() == EventType.SNAP_COMMITTED,
                            ev.bounds());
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
        // DEV7 Bug D fix: reject Java stack traces & exception lines before ANY classification.
        if (STACK_TRACE_REJECT_PATTERN.matcher(line).find()) return null;

        int taskId = extractTaskId(line);
        int ctrlType = extractInt(CTRL_TYPE_PATTERN, line, -1);
        int srcDisp = extractInt(DISPLAY_ID_PATTERN, line, -1);
        int dstDisp = extractTargetDisplayId(line);
        String bounds = extractBounds(line);
        String mode = extractString(WINDOWING_MODE_PATTERN, line, "unknown");

        // DEV7 Bug F fix: display_move(tid=54215, 113->114)
        Matcher dm = DISPLAY_MOVE_PAIR_PATTERN.matcher(line);
        if (dm.find()) {
            if (taskId <= 0 && dm.group(1) != null) taskId = safeParseInt(dm.group(1), -1);
            srcDisp = safeParseInt(dm.group(2), srcDisp);
            dstDisp = safeParseInt(dm.group(3), dstDisp);
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }

        if (WM_DRAG_START_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.WM_DRAG_START, taskId, ctrlType, srcDisp, -1,
                    bounds, mode, compact(line, 200));
        }
        if (WM_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.WM_DRAG_END, taskId, ctrlType, srcDisp, -1,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_HANDLER_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_HANDLER_EXECUTED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_INDICATOR_CREATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_CREATED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        // Check RELEASE before COMMITTED before ACTIVATED (and setVisualIndicator NEVER matches RELEASED!).
        if (SNAP_RELEASED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_RELEASED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_COMMITTED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_COMMITTED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        if (SNAP_ACTIVATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_ACTIVATED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        if (!TASK_DISPLAY_CHANGE_REJECT_PATTERN.matcher(line).find()
                && TASK_DISPLAY_CHANGE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, ctrlType, srcDisp, dstDisp,
                    bounds, mode, compact(line, 200));
        }
        if (CHOREOGRAPHER_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.POINTER_CHOREOGRAPHER_DRAG_END, taskId, ctrlType, srcDisp, -1,
                    bounds, mode, compact(line, 200));
        }
        return null;
    }

    static int extractTaskId(String line) {
        return extractInt(TASK_ID_PATTERN, line, -1);
    }

    static int extractTargetDisplayId(String line) {
        return extractInt(DISPLAY_CHANGE_TARGET_PATTERN, line, -1);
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
        if (!m.find()) return fallback;
        return safeParseInt(m.group(1), fallback);
    }

    private static String extractString(Pattern p, String line, String fallback) {
        if (line == null) return fallback;
        Matcher m = p.matcher(line);
        return m.find() ? m.group(1) : fallback;
    }

    private static int safeParseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    static String collectFirmwareSnapContext() {
        StringBuilder sb = new StringBuilder();
        sb.append("-- WMSHELL DUMP (FILTERED, READ-ONLY) --\n");
        sb.append(runFilteredCommand(4, WMSHELL_FILTER, MAX_WMSHELL_LINES,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell")).append('\n');

        sb.append("-- ACTIVE TASKS SNAPSHOT (dumpsys activity activities, FILTERED, READ-ONLY) --\n");
        sb.append(runFilteredCommand(4,
                Pattern.compile("Display #|Task\\{|mBounds=|windowingMode=|freeform|desktop|topActivity=", Pattern.CASE_INSENSITIVE),
                60, "/system/bin/dumpsys", "activity", "activities"));
        return sb.toString();
    }

    private static String runFilteredCommand(int timeoutSec, Pattern filter, int maxLines, String... args) {
        java.lang.Process p = null;
        try {
            List<String> argv = new ArrayList<>();
            argv.add("/system/bin/timeout");
            argv.add("-k");
            argv.add("2");
            argv.add(Integer.toString(timeoutSec));
            for (String a : args) argv.add(a);
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            List<String> matched = new ArrayList<>();
            int read = 0;
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    read++;
                    if (read > 4000) break;
                    if (filter.matcher(line).find()) {
                        matched.add(compact(line, 200));
                        if (matched.size() >= maxLines) break;
                    }
                }
            }
            p.waitFor();
            if (matched.isEmpty()) return "(no matching lines)\n";
            return String.join("\n", matched) + "\n";
        } catch (Throwable ex) {
            return "CMD_ERROR: " + ex.getClass().getSimpleName()
                    + (ex.getMessage() == null ? "" : ": " + compact(ex.getMessage(), 100)) + "\n";
        } finally {
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    static String formatTopology(List<MiracastPlatform.Screen> screens,
                                 List<EdgeTriggerGeometry.DexTile> tiles,
                                 List<EdgeTriggerGeometry.SharedEdge> edges,
                                 Boolean phoneInTopology) {
        StringBuilder sb = new StringBuilder();
        sb.append("phoneInTopology=").append(phoneInTopology == null ? "UNKNOWN" : phoneInTopology).append('\n');
        if (screens == null || screens.isEmpty()) {
            sb.append("displays=none\n");
        } else {
            for (var s : screens) {
                String kind = s.id() == Display.DEFAULT_DISPLAY ? "phone"
                        : s.type() == MiracastPlatform.TYPE_WIRED ? "wired"
                        : s.type() == MiracastPlatform.TYPE_WIFI ? "wifi"
                        : s.type() == MiracastPlatform.TYPE_VIRTUAL ? "virtual" : "other";
                sb.append("- d").append(s.id()).append(" (").append(kind).append(") ")
                        .append(s.width()).append('x').append(s.height())
                        .append(" dpi=").append(s.dpi())
                        .append(" refresh=").append(s.hz())
                        .append(" state=").append(s.state())
                        .append(" layerStack=").append(s.layerStack())
                        .append('\n');
            }
        }
        sb.append("tiles=").append(tiles == null ? 0 : tiles.size())
                .append(" sharedEdges=").append(edges == null ? 0 : edges.size()).append('\n');
        if (edges != null) {
            for (var e : edges) {
                sb.append("- edge ").append(e.key())
                        .append(" pos=").append(e.edgePos())
                        .append(" overlap=[").append(e.overlapStart()).append("..").append(e.overlapEnd()).append("]\n");
            }
        }
        return sb.toString();
    }

    static String renderReport(
            String timestampIso,
            String manufacturer,
            String model,
            String androidRelease,
            int androidApi,
            String oneUiPlatform,
            int shizukuUid,
            String dragSettingsSummary,
            String topologySummary,
            String logStatus,
            long linesRead,
            long linesMatched,
            long clockOffsetMs,
            long clockSamples,
            String manualTransferSummary,
            String verifiedRoutesSummary,
            OutcomeSummary outcome,
            List<OutcomeSummary> sessions,
            List<TimelineEvent> timeline,
            List<BufferedLogLine> logs,
            String firmwareContext
    ) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.7 — Edge Snap & Drag Session Diagnostic\n");
        sb.append("timestamp=").append(timestampIso).append('\n');
        sb.append("device=").append(manufacturer).append(' ').append(model)
                .append(" android=").append(androidRelease).append(" (API ").append(androidApi).append(")")
                .append(" oneUiPlatform=").append(oneUiPlatform)
                .append(" shizukuUid=").append(shizukuUid).append('\n');
        sb.append("clockNormalizer=offsetMs:").append(clockSamples > 0 ? clockOffsetMs : "UNKNOWN")
                .append(" samples:").append(clockSamples)
                .append(" (unified CLOCK_BOOTTIME / elapsedRealtime)\n");
        sb.append("verifiedRoutes=").append(verifiedRoutesSummary).append('\n');
        sb.append("latestManualTransfer=").append(manualTransferSummary).append('\n');
        sb.append("logCollector=status:").append(logStatus)
                .append(" linesRead:").append(linesRead)
                .append(" linesMatched:").append(linesMatched)
                .append(" buffered:").append(logs.size()).append('/').append(MAX_LOG_LINES).append('\n');
        sb.append("dragSettings=").append(dragSettingsSummary).append("\n\n");

        // All 21 exact DEV7 diagnostic fields
        sb.append("=== DEV7 SESSION OUTCOME ===\n");
        sb.append("DragSessionId=").append(outcome.dragSessionId() > 0 ? "s#" + outcome.dragSessionId() : "NONE").append('\n');
        sb.append("IdentifiedTaskId=").append(outcome.identifiedTaskId() > 0 ? outcome.identifiedTaskId() : "UNKNOWN").append('\n');
        sb.append("TaskIdentificationSource=").append(outcome.taskIdentificationSource()).append('\n');
        sb.append("SourceDisplayId=").append(outcome.sourceDisplayId() >= 0 ? outcome.sourceDisplayId() : "UNKNOWN").append('\n');
        sb.append("IntendedTargetDisplayId=").append(outcome.intendedTargetDisplayId() >= 0 ? outcome.intendedTargetDisplayId() : "UNKNOWN").append('\n');
        sb.append("ActualTaskDisplayId=").append(outcome.actualTaskDisplayId() >= 0 ? outcome.actualTaskDisplayId() : "UNKNOWN").append('\n');
        sb.append("OriginalTaskBounds=").append(outcome.originalTaskBounds()).append('\n');
        sb.append("SnappedTaskBounds=").append(outcome.snappedTaskBounds()).append('\n');
        sb.append("FinalTaskBounds=").append(outcome.finalTaskBounds()).append('\n');
        sb.append("PhysicalButtonState=").append(outcome.physicalButtonState()).append('\n');
        sb.append("PointerLockReleased=").append(outcome.dragLockReleased())
                .append(outcome.resetToDragEndMs() >= 0 ? " (+" + outcome.resetToDragEndMs() + "ms norm after reset)" : "").append('\n');
        sb.append("PointerCrossed=").append(outcome.pointerDisplayChanged())
                .append(outcome.pointerMoveDetail().isEmpty() ? "" : " (" + outcome.pointerMoveDetail() + ")").append('\n');
        sb.append("SnapHandlerExecuted=").append(outcome.snapHandlerExecuted()).append('\n');
        sb.append("SnapCommitted=").append(outcome.snapCommitted()).append('\n');
        sb.append("NativeTransferMethod=").append(outcome.nativeTransferMethod()).append('\n');
        sb.append("NativeTransferLatencyMs=").append(outcome.nativeTransferLatencyMs() >= 0 ? outcome.nativeTransferLatencyMs() : "UNKNOWN").append('\n');
        sb.append("TaskTransferVerified=").append(outcome.taskDisplayChanged())
                .append(" (").append(outcome.taskMatchStatus()).append(")\n");
        sb.append("NativeDragContinuationSupported=").append(outcome.nativeDragContinuationSupported()).append('\n');
        sb.append("ContinuousDragVerified=").append(outcome.continuousDragVerified()).append('\n');
        sb.append("RecoveryVerdict=").append(outcome.recoveryVerdict()).append('\n');
        sb.append("AbortReason=").append(outcome.abortReason().isEmpty() ? "NONE" : outcome.abortReason()).append("\n\n");

        if (sessions != null && !sessions.isEmpty()) {
            sb.append("=== SESSION HISTORY (").append(sessions.size()).append(" recent) ===\n");
            for (OutcomeSummary s : sessions) {
                sb.append("- s#").append(s.dragSessionId())
                        .append(" d").append(s.sourceDisplayId() >= 0 ? s.sourceDisplayId() : "?")
                        .append("->d").append(s.intendedTargetDisplayId() >= 0 ? s.intendedTargetDisplayId() : "?")
                        .append(" task=").append(s.identifiedTaskId() > 0 ? s.identifiedTaskId() : "UNKNOWN")
                        .append(" ptr=").append(s.pointerDisplayChanged())
                        .append(" snapH=").append(s.snapHandlerExecuted())
                        .append(" snapCom=").append(s.snapCommitted())
                        .append(" taskMoved=").append(s.taskDisplayChanged())
                        .append(" verdict=").append(s.transferVerdict()).append('\n');
            }
            sb.append('\n');
        }

        sb.append("=== DISPLAY TOPOLOGY ===\n").append(topologySummary).append('\n');

        sb.append("=== NORMALIZED TIMELINE (").append(timeline.size()).append(" events; s#manual=isolated manual test) ===\n");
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

        sb.append("\n=== FILTERED LOGCAT RING BUFFER (").append(logs.size()).append(" lines, tagged by session) ===\n");
        if (logs.isEmpty()) {
            sb.append("(no matching lines buffered yet; status=").append(logStatus).append(")\n");
        } else {
            for (BufferedLogLine line : logs) {
                if (!appendSafe(sb, line.format() + "\n")) break;
            }
        }

        sb.append("\n=== NOTE ===\n");
        sb.append("DEV7 keeps DEV2 Virtual Mouse Reset (uinput, REL_X=1, 2dp, 0.5dp, 20ms, 0ms default) 100% unchanged.\n");
        sb.append("NativeDragContinuationSupported=FALSE under non-root Shizuku UID 2000.\n");
        sb.append("Unobserved outcomes are explicitly marked UNKNOWN.\n");
        return sb.toString();
    }

    String buildReport(String dragSettingsSummary, String topologySummary, String verifiedRoutesSummary) {
        return renderReport(
                Instant.now().toString(),
                safeStr(() -> Build.MANUFACTURER),
                safeStr(() -> Build.MODEL),
                safeStr(() -> Build.VERSION.RELEASE),
                safeInt(() -> Build.VERSION.SDK_INT, -1),
                readOneUiPlatform(),
                safeInt(Process::myUid, -1),
                dragSettingsSummary,
                topologySummary,
                logCollectorStatus,
                totalLinesRead,
                matchedLines,
                clockOffsetMs(),
                clockSamples(),
                latestManualTransferSummary,
                verifiedRoutesSummary,
                outcomeSummary(),
                snapshotSessionHistory(),
                snapshotEvents(),
                snapshotLogs(),
                collectFirmwareSnapContext()
        );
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
        try {
            return Integer.toString(Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null));
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String safeStr(java.util.concurrent.Callable<String> fn) {
        try {
            String value = fn.call();
            return value == null ? "unknown" : value;
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static int safeInt(java.util.concurrent.Callable<Integer> fn, int fallback) {
        try {
            Integer value = fn.call();
            return value == null ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
