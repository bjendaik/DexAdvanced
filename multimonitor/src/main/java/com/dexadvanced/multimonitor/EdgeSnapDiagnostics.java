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
 * DEV6 Edge Snap & drag-session diagnostics (strictly read-only observer).
 *
 * <p>Fixes all four DEV5 diagnostic defects:
 * <ol>
 *   <li>Rejects {@code moveHomeTaskToTop} / {@code moveTaskToFront} / {@code moveTaskToBack} /
 *       {@code moveToTop} from {@code TASK_DISPLAY_CHANGED} matching.</li>
 *   <li>Separates {@code SNAP_INDICATOR_RELEASED} (checked first), {@code SNAP_COMMITTED}, and
 *       {@code SNAP_INDICATOR_ACTIVATED}; {@code releaseVisualIndicator} is never misclassified
 *       as activation.</li>
 *   <li>Eliminates all {@code ever*} cross-session leakage. Every drag gets a unique
 *       {@code dragSessionId} tracking its own {@code taskId}, {@code sourceDisplayId}, and
 *       {@code targetDisplayId}.</li>
 *   <li>Normalizes logcat {@code CLOCK_MONOTONIC} timestamps onto {@code CLOCK_BOOTTIME}
 *       ({@link SystemClock#elapsedRealtime()}) before computing cross-source latencies.</li>
 * </ol>
 */
final class EdgeSnapDiagnostics {
    static final long POST_RESET_OBSERVE_MS = 2_000L;
    static final int MAX_TIMELINE_EVENTS = 260;
    static final int MAX_LOG_LINES = 600;
    static final int MAX_SESSION_HISTORY = 8;
    static final int MAX_REPORT_CHARS = 220_000;
    static final int MAX_WMSHELL_LINES = 80;
    static final int MAX_CONFIG_LINES = 80;

    private static final Pattern MONOTONIC_STAMP = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s+");
    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPLAY_CHANGE_TARGET_PATTERN = Pattern.compile(
            "(?:displayId\\s*(?:->|changed to|=)\\s*|toDisplay(?:Id)?\\s*[=:]\\s*|move(?:Root)?TaskToDisplay\\s*\\(\\s*\\d+\\s*,\\s*)(\\d{1,4})",
            Pattern.CASE_INSENSITIVE);

    // Bug 2 fix: check RELEASED before COMMITTED before ACTIVATED.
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
                    + "|DexSnappingGuide[^\\n]*show|DexSnappingGuideWindow"
                    + "|onWindowSnappingChanged|\\bmLastSnapType\\s*[=:]\\s*[1-9]|\\bsnapType\\s*[=:]\\s*[1-9]"
                    + "|snapping\\s*(?:show|guide|bound)"
                    + "|tiling\\s*(?:indicator|preview|show|snap|activate)"
                    + "|DesktopModeVisualIndicator[^\\n]*(?:show|update|create|snap|tile|split|left|right)",
            Pattern.CASE_INSENSITIVE);

    // Bug 1 fix: explicitly reject non-display-transfer task-stack operations.
    private static final Pattern TASK_DISPLAY_CHANGE_REJECT_PATTERN = Pattern.compile(
            "moveHomeTaskToTop|moveTaskToFront|moveTaskToBack|moveToTop",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_PATTERN = Pattern.compile(
            "(?:onTaskMovedToDisplay|moveTaskToDisplay|moveRootTaskToDisplay"
                    + "|reparent[^\\n]*display|task[^\\n]*displayId\\s*(?:->|changed to)"
                    + "|DesktopTasksController[^\\n]*move(?:ToDisplay|ToNextDisplay))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern CHOREOGRAPHER_DRAG_END_PATTERN = Pattern.compile(
            "PointerChoreographer[^\\n]*(?:Window drag finished|drag finished|ACTION_CANCEL)",
            Pattern.CASE_INSENSITIVE);

    // Reduced-noise filter keeping drag, snap, indicator, and display-transfer signals.
    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "PointerChoreographer|DesktopTasksController|DesktopModeVisualIndicator"
                    + "|DesktopModeWindowDecor|TaskPositioner|ShellTaskOrganizer"
                    + "|DexSnapping|DexDocking|DeXWindowDrag|MultiTasking"
                    + "|moveTaskToDisplay|moveRootTaskToDisplay|onTaskMovedToDisplay"
                    + "|releaseVisualIndicator|hideVisualIndicator|clearVisualIndicator"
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
        SHARED_EDGE_APPROACH,
        SNAP_INDICATOR_ACTIVATED,
        VIRTUAL_MOUSE_RESET,
        POINTER_CHOREOGRAPHER_DRAG_END,
        POINTER_DISPLAY_CHANGED,
        SNAP_INDICATOR_RELEASED,
        SNAP_COMMITTED,
        NATIVE_TRANSFER_ATTEMPT,
        NATIVE_TRANSFER_RESULT,
        TASK_DISPLAY_CHANGED,
        CONTINUOUS_DRAG_VERIFIED,
        TRANSFER_SUCCESS,
        TRANSFER_FAILED
    }

    enum TriState { TRUE, FALSE, UNKNOWN }

    /**
     * Aligns logcat {@code CLOCK_MONOTONIC} timestamps onto {@code CLOCK_BOOTTIME}
     * ({@code SystemClock.elapsedRealtime()}) using the rolling minimum observed offset.
     */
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
            String sid = dragSessionId > 0 ? "s#" + dragSessionId : "s#0";
            String ts = normMs >= 0
                    ? "norm=" + normMs + " mono=" + rawLogMs + " read=" + readMs
                    : "mono=UNKNOWN read=" + readMs;
            return "[" + sid + " " + ts + "] " + text;
        }
    }

    record LogEvidence(EventType type, int taskId, int targetDisplayId, String line) {}

    record OutcomeSummary(
            long dragSessionId,
            int identifiedTaskId,
            int sourceDisplayId,
            int targetDisplayId,
            TriState resetCommandSent,
            TriState dragLockReleased,
            long resetToDragEndMs,
            TriState pointerDisplayChanged,
            String pointerMoveDetail,
            TriState snapIndicatorActivated,
            TriState snapIndicatorReleased,
            TriState snapCommitted,
            TriState taskDisplayChanged,
            String taskMatchStatus,
            TriState continuousDragVerified,
            String transferVerdict
    ) {}

    private static final class SessionState {
        final long id;
        int identifiedTaskId = -1;
        int sourceDisplayId = -1;
        int targetDisplayId = -1;
        int lastPointerDisplayId = -1;
        long resetSentNormMs = -1L;
        long dragEndNormMs = -1L;
        boolean resetSent;
        boolean resetFailed;
        boolean dragEndSeen;
        boolean pointerMoved;
        String pointerMoveDetail = "";
        boolean snapActivated;
        boolean snapReleased;
        boolean snapCommitted;
        boolean taskMovedVerified;
        boolean unverifiedTaskMoveSeen;
        String taskMatchStatus = "UNKNOWN";
        boolean continuousDragVerified;
        boolean archived;

        SessionState(long id, int sourceDisplayId, int targetDisplayId) {
            this.id = id;
            this.sourceDisplayId = sourceDisplayId;
            this.targetDisplayId = targetDisplayId;
        }

        OutcomeSummary toSummary() {
            long resetToEnd = (resetSentNormMs >= 0L && dragEndNormMs >= resetSentNormMs)
                    ? (dragEndNormMs - resetSentNormMs) : -1L;
            TriState resetState = resetSent ? TriState.TRUE : (resetFailed ? TriState.FALSE : TriState.UNKNOWN);
            TriState dragEndState = dragEndSeen ? TriState.TRUE : TriState.UNKNOWN;
            TriState pointerState = pointerMoved ? TriState.TRUE : TriState.UNKNOWN;
            TriState snapActState = snapActivated ? TriState.TRUE : TriState.UNKNOWN;
            TriState snapRelState = snapReleased ? TriState.TRUE : TriState.UNKNOWN;
            TriState snapComState = snapCommitted ? TriState.TRUE : TriState.UNKNOWN;
            TriState taskState = taskMovedVerified ? TriState.TRUE : TriState.UNKNOWN;
            TriState contState = continuousDragVerified ? TriState.TRUE : TriState.UNKNOWN;
            String verdict;
            if (pointerMoved && taskMovedVerified) {
                verdict = "SUCCESS";
            } else if (resetFailed || (snapCommitted && !taskMovedVerified)) {
                verdict = "FAILED";
            } else {
                verdict = "UNKNOWN";
            }
            return new OutcomeSummary(
                    id, identifiedTaskId, sourceDisplayId, targetDisplayId,
                    resetState, dragEndState, resetToEnd,
                    pointerState, pointerMoveDetail,
                    snapActState, snapRelState, snapComState,
                    taskState, taskMatchStatus, contState, verdict);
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

    private long nextSessionId = 1L;
    private SessionState currentSession;

    synchronized long beginDragSession(long nowElapsedMs, String detail) {
        return beginDragSession(nowElapsedMs, nowElapsedMs, -1, -1, detail);
    }

    synchronized long beginDragSession(long sourceMs, long readMs, int sourceDisplayId, int targetDisplayId, String detail) {
        archiveCurrentSessionLocked();
        SessionState s = new SessionState(nextSessionId++, sourceDisplayId, targetDisplayId);
        currentSession = s;
        recordLocked(s.id, EventType.DRAG_SESSION_START, sourceMs, -1L, readMs, 0L, false,
                sourceDisplayId, targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, detail);
        return s.id;
    }

    synchronized void identifyDraggedTask(long nowElapsedMs, int taskId, int sourceDisplayId, String detail) {
        if (taskId <= 0) return;
        SessionState s = currentSession;
        if (s == null) return;
        s.identifiedTaskId = taskId;
        if (s.sourceDisplayId < 0 && sourceDisplayId >= Display.DEFAULT_DISPLAY) {
            s.sourceDisplayId = sourceDisplayId;
        }
        recordLocked(s.id, EventType.DRAGGED_TASK_IDENTIFIED, nowElapsedMs, -1L, nowElapsedMs, 0L, false,
                s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId, detail);
    }

    /** Records an in-process event (already in CLOCK_BOOTTIME / elapsedRealtime domain). */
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
        boolean matchesCurrent = s != null && sessionId == s.id;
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
                case POINTER_DISPLAY_CHANGED -> {
                    s.pointerMoved = true;
                    s.pointerMoveDetail = "d" + sourceDisplayId + "->d" + targetDisplayId;
                    if (s.sourceDisplayId < 0 && sourceDisplayId >= 0) s.sourceDisplayId = sourceDisplayId;
                    if (s.targetDisplayId < 0 && targetDisplayId >= 0) s.targetDisplayId = targetDisplayId;
                }
                case SNAP_INDICATOR_ACTIVATED -> s.snapActivated = true;
                case SNAP_INDICATOR_RELEASED -> s.snapReleased = true;
                case SNAP_COMMITTED -> s.snapCommitted = true;
                case TASK_DISPLAY_CHANGED -> {
                    boolean verifiedDumpsys = safeDetail.contains("verified_by_dumpsys");
                    if (verifiedDumpsys && taskId > 0) {
                        s.taskMovedVerified = true;
                        s.taskMatchStatus = "VERIFIED_DUMPSYS";
                    } else if (s.identifiedTaskId > 0 && taskId == s.identifiedTaskId) {
                        s.taskMovedVerified = true;
                        s.taskMatchStatus = "EXACT_MATCH";
                        safeDetail = safeDetail + " [taskMatch=EXACT]";
                    } else if (s.identifiedTaskId > 0 && taskId > 0) {
                        s.unverifiedTaskMoveSeen = true;
                        if (!s.taskMovedVerified) s.taskMatchStatus = "MISMATCH(expected=" + s.identifiedTaskId + ",saw=" + taskId + ")";
                        safeDetail = safeDetail + " [taskMatch=MISMATCH expected=" + s.identifiedTaskId + "]";
                    } else {
                        s.unverifiedTaskMoveSeen = true;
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
        if ("SUCCESS".equals(outcome.transferVerdict())) {
            recordLocked(s.id, EventType.TRANSFER_SUCCESS, nowMs, -1L, nowMs, 0L, false,
                    s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, detail);
        } else if ("FAILED".equals(outcome.transferVerdict())) {
            recordLocked(s.id, EventType.TRANSFER_FAILED, nowMs, -1L, nowMs, 0L, false,
                    s.sourceDisplayId, s.targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    s.identifiedTaskId, detail);
        }
        archiveCurrentSessionLocked();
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
                0L, -1, -1, -1,
                TriState.UNKNOWN, TriState.UNKNOWN, -1L,
                TriState.UNKNOWN, "",
                TriState.UNKNOWN, TriState.UNKNOWN, TriState.UNKNOWN,
                TriState.UNKNOWN, "UNKNOWN",
                TriState.UNKNOWN, "UNKNOWN");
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

    synchronized long clockOffsetMs() {
        return clockNormalizer.offsetMs();
    }

    synchronized long clockSamples() {
        return clockNormalizer.samples();
    }

    /** Starts the continuous bounded logcat reader daemon thread (read-only). */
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
            if (logRunning.get()) {
                logCollectorStatus = "EXITED";
            }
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
        long offset = clockNormalizer.offsetMs();
        long sid = currentSession != null ? currentSession.id : 0L;
        String trimmed = compact(line, 260);
        if (logBuffer.size() >= MAX_LOG_LINES) logBuffer.removeFirst();
        logBuffer.addLast(new BufferedLogLine(sid, normMs, rawMonotonicMs, readElapsedMs, trimmed));

        LogEvidence ev = parseLogLineForEvidence(trimmed);
        if (ev != null) {
            recordLocked(sid, ev.type(), normMs >= 0L ? normMs : readElapsedMs,
                    rawMonotonicMs, readElapsedMs, offset, rawMonotonicMs >= 0L,
                    -1, ev.targetDisplayId(), Float.NaN, Float.NaN, Float.NaN, Float.NaN,
                    ev.taskId(), ev.line());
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
        int taskId = extractTaskId(line);
        int targetDisplay = extractTargetDisplayId(line);

        // Bug 2 fix: check indicator RELEASE before COMMITTED before ACTIVATED.
        if (SNAP_RELEASED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_RELEASED, taskId, targetDisplay, compact(line, 200));
        }
        if (SNAP_COMMITTED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_COMMITTED, taskId, targetDisplay, compact(line, 200));
        }
        if (SNAP_ACTIVATED_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_INDICATOR_ACTIVATED, taskId, targetDisplay, compact(line, 200));
        }
        // Bug 1 fix: explicitly ignore moveHomeTaskToTop / moveTaskToFront / moveTaskToBack / moveToTop.
        if (!TASK_DISPLAY_CHANGE_REJECT_PATTERN.matcher(line).find()
                && TASK_DISPLAY_CHANGE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, targetDisplay, compact(line, 200));
        }
        if (CHOREOGRAPHER_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.POINTER_CHOREOGRAPHER_DRAG_END, taskId, -1, compact(line, 200));
        }
        return null;
    }

    static int extractTaskId(String line) {
        if (line == null) return -1;
        Matcher m = TASK_ID_PATTERN.matcher(line);
        if (!m.find()) return -1;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static int extractTargetDisplayId(String line) {
        if (line == null) return -1;
        Matcher m = DISPLAY_CHANGE_TARGET_PATTERN.matcher(line);
        if (!m.find()) return -1;
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Off-thread read-only One UI 9 WM Shell / Settings / DeviceConfig / Task snapshot. */
    static String collectFirmwareSnapContext() {
        StringBuilder sb = new StringBuilder();
        sb.append("-- CANDIDATE ONE UI 9 / AOSP DESKTOP CLASSES (UID 2000 bootclasspath check) --\n");
        for (String cls : ONEUI9_CANDIDATE_CLASSES) {
            try {
                Class.forName(cls, false, EdgeSnapDiagnostics.class.getClassLoader());
                sb.append("- ").append(cls).append(" => IN_BOOTCLASSPATH\n");
            } catch (Throwable ex) {
                sb.append("- ").append(cls).append(" => NOT_LOADABLE_FROM_UID2000 (lives in SystemUI/system_server APK)\n");
            }
        }
        sb.append("-- notifyDragTaskToMoveStarted METADATA (NOT INVOKED) --\n");
        sb.append(inspectNotifyDragTaskToMoveStarted()).append('\n');

        sb.append("-- WMSHELL DUMP (FILTERED, READ-ONLY) --\n");
        sb.append(runFilteredCommand(4, WMSHELL_FILTER, MAX_WMSHELL_LINES,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell")).append('\n');

        sb.append("-- SETTINGS (global/secure/system, FILTERED, READ-ONLY) --\n");
        for (String ns : new String[]{"global", "secure", "system"}) {
            sb.append("[").append(ns).append("]\n");
            sb.append(runFilteredCommand(3, SETTINGS_FILTER, 35,
                    "/system/bin/settings", "list", ns));
        }

        sb.append("\n-- DEVICE_CONFIG (FILTERED, READ-ONLY) --\n");
        sb.append(runFilteredCommand(4, SETTINGS_FILTER, MAX_CONFIG_LINES,
                "/system/bin/cmd", "device_config", "list")).append('\n');

        sb.append("-- ACTIVE TASKS SNAPSHOT (dumpsys activity activities, FILTERED, READ-ONLY) --\n");
        sb.append(runFilteredCommand(4,
                Pattern.compile("Display #|Task\\{|mBounds=|windowingMode=|freeform|desktop|topActivity=", Pattern.CASE_INSENSITIVE),
                60, "/system/bin/dumpsys", "activity", "activities"));
        return sb.toString();
    }

    private static String inspectNotifyDragTaskToMoveStarted() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager", false, EdgeSnapDiagnostics.class.getClassLoader());
            IBinder atmBinder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "activity_task");
            if (atmBinder == null) return "activity_task=SERVICE_NULL";
            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager", false, EdgeSnapDiagnostics.class.getClassLoader());
            Object atmProxy = Class.forName("android.app.IActivityTaskManager$Stub", false, atmClass.getClassLoader())
                    .getMethod("asInterface", IBinder.class).invoke(null, atmBinder);
            Object mtRaw = atmProxy.getClass().getMethod("getMultiTaskingBinder").invoke(atmProxy);
            Class<?> mtClass = Class.forName("com.samsung.android.multiwindow.IMultiTaskingBinder", false, EdgeSnapDiagnostics.class.getClassLoader());
            List<String> hits = new ArrayList<>();
            for (Method m : mtClass.getDeclaredMethods()) {
                String n = m.getName().toLowerCase(Locale.ROOT);
                if (n.contains("dragtask") || n.contains("snapping") || n.contains("dock")) {
                    hits.add(SamsungDragApiProbe.formatSignature(m));
                }
            }
            return "mtReturned=" + (mtRaw != null ? mtRaw.getClass().getName() : "null")
                    + " matchingDeclared=" + (hits.isEmpty() ? "(none)" : String.join(" ; ", hits))
                    + " (NEVER INVOKED)";
        } catch (Throwable ex) {
            return "error=" + ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + compact(ex.getMessage(), 120));
        }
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
            OutcomeSummary outcome,
            List<OutcomeSummary> sessions,
            List<TimelineEvent> timeline,
            List<BufferedLogLine> logs,
            String firmwareContext
    ) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.6 — Edge Snap & Drag Session Diagnostic\n");
        sb.append("timestamp=").append(timestampIso).append('\n');
        sb.append("device=").append(manufacturer).append(' ').append(model)
                .append(" android=").append(androidRelease).append(" (API ").append(androidApi).append(")")
                .append(" oneUiPlatform=").append(oneUiPlatform)
                .append(" shizukuUid=").append(shizukuUid).append('\n');
        sb.append("edgeSnapRecoveryStatus=MANUAL_TEST_ONLY (auto recovery NOT enabled until manual Native Task Transfer is verified on real hardware)\n");
        sb.append("clockNormalizer=offsetMs:").append(clockSamples > 0 ? clockOffsetMs : "UNKNOWN")
                .append(" samples:").append(clockSamples)
                .append(" (aligns logcat CLOCK_MONOTONIC onto CLOCK_BOOTTIME/elapsedRealtime)\n");
        sb.append("logCollector=status:").append(logStatus)
                .append(" linesRead:").append(linesRead)
                .append(" linesMatched:").append(linesMatched)
                .append(" buffered:").append(logs.size()).append('/').append(MAX_LOG_LINES).append('\n');
        sb.append("dragSettings=").append(dragSettingsSummary).append("\n\n");

        sb.append("=== CURRENT / LATEST SESSION OUTCOME (SESSION-SCOPED, NO ever* LEAKAGE) ===\n");
        sb.append("dragSessionId=").append(outcome.dragSessionId() > 0 ? "s#" + outcome.dragSessionId() : "NONE").append('\n');
        sb.append("identifiedTaskId=").append(outcome.identifiedTaskId() > 0 ? outcome.identifiedTaskId() : "UNKNOWN").append('\n');
        sb.append("sourceDisplayId=").append(outcome.sourceDisplayId() >= 0 ? outcome.sourceDisplayId() : "UNKNOWN")
                .append(" targetDisplayId=").append(outcome.targetDisplayId() >= 0 ? outcome.targetDisplayId() : "UNKNOWN").append('\n');
        sb.append("resetCommandSent=").append(outcome.resetCommandSent()).append('\n');
        sb.append("dragLockReleased(PointerChoreographer)=").append(outcome.dragLockReleased())
                .append(outcome.resetToDragEndMs() >= 0 ? " (+" + outcome.resetToDragEndMs() + "ms norm after reset)" : "").append('\n');
        sb.append("pointerDisplayChanged=").append(outcome.pointerDisplayChanged())
                .append(outcome.pointerMoveDetail().isEmpty() ? "" : " (" + outcome.pointerMoveDetail() + ")").append('\n');
        sb.append("snapIndicatorActivated=").append(outcome.snapIndicatorActivated()).append('\n');
        sb.append("snapIndicatorReleased=").append(outcome.snapIndicatorReleased()).append('\n');
        sb.append("snapCommitted=").append(outcome.snapCommitted()).append('\n');
        sb.append("taskDisplayChanged=").append(outcome.taskDisplayChanged())
                .append(" taskMatch=").append(outcome.taskMatchStatus()).append('\n');
        sb.append("continuousDragVerified=").append(outcome.continuousDragVerified()).append('\n');
        sb.append("transferVerdict=").append(outcome.transferVerdict()).append("\n\n");

        if (sessions != null && !sessions.isEmpty()) {
            sb.append("=== SESSION HISTORY (").append(sessions.size()).append(" recent) ===\n");
            for (OutcomeSummary s : sessions) {
                sb.append("- s#").append(s.dragSessionId())
                        .append(" d").append(s.sourceDisplayId() >= 0 ? s.sourceDisplayId() : "?")
                        .append("->d").append(s.targetDisplayId() >= 0 ? s.targetDisplayId() : "?")
                        .append(" task=").append(s.identifiedTaskId() > 0 ? s.identifiedTaskId() : "UNKNOWN")
                        .append(" reset=").append(s.resetCommandSent())
                        .append(" dragEnd=").append(s.dragLockReleased())
                        .append(" ptr=").append(s.pointerDisplayChanged())
                        .append(" indAct=").append(s.snapIndicatorActivated())
                        .append(" indRel=").append(s.snapIndicatorReleased())
                        .append(" snapCom=").append(s.snapCommitted())
                        .append(" taskMoved=").append(s.taskDisplayChanged())
                        .append(" verdict=").append(s.transferVerdict()).append('\n');
            }
            sb.append('\n');
        }

        sb.append("=== DISPLAY TOPOLOGY ===\n").append(topologySummary).append('\n');

        sb.append("=== NORMALIZED TIMELINE (").append(timeline.size()).append(" events; s#=dragSessionId) ===\n");
        if (timeline.isEmpty()) {
            sb.append("(no drag events captured yet — enable Window Drag, drag a window slowly across a shared edge, wait 2s, then collect)\n");
        } else {
            for (TimelineEvent ev : timeline) {
                if (!appendSafe(sb, "- " + ev.format() + "\n")) break;
            }
        }

        if (firmwareContext != null && !firmwareContext.isEmpty()) {
            sb.append("\n=== ONE UI 9 WMSHELL / SETTINGS / DEVICE_CONFIG / TASKS (READ-ONLY) ===\n");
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
        sb.append("DEV6 keeps DEV2 reset/uinput/REL_X/2dp/0.5dp/20ms/delay unchanged.\n");
        sb.append("All latencies use CLOCK_BOOTTIME normalized timestamps.\n");
        sb.append("Unobserved outcomes are explicitly marked UNKNOWN.\n");
        return sb.toString();
    }

    String buildReport(String dragSettingsSummary, String topologySummary) {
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
