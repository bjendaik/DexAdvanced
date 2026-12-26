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
 * Independent, strictly read-only Edge Snap & post-reset observer diagnostics for DEV5.
 *
 * <p>Key design invariants:
 * <ul>
 *   <li>Recording events is O(1) in memory — never runs {@code dumpsys}, Binder calls, or I/O
 *       inside cursor polling loops.</li>
 *   <li>Continuous bounded logcat collection ({@code MAX_LOG_LINES = 600}) runs on a dedicated
 *       low-priority daemon thread and tracks both {@code srcMs} (log source monotonic time) and
 *       {@code readMs} (collector read monotonic time).</li>
 *   <li>Post-reset observation runs independently for {@value #POST_RESET_OBSERVE_MS} ms after
 *       {@code DRAG_END} and holds NO reference to uinput or reset injection.</li>
 *   <li>Never conflates reset-sent, drag-lock-released, pointer-display-changed, and
 *       task-display-changed; unobserved outcomes are explicitly reported as {@code UNKNOWN}.</li>
 * </ul>
 */
final class EdgeSnapDiagnostics {
    static final long POST_RESET_OBSERVE_MS = 2_000L;
    static final int MAX_TIMELINE_EVENTS = 220;
    static final int MAX_LOG_LINES = 600;
    static final int MAX_REPORT_CHARS = 220_000;
    static final int MAX_WMSHELL_LINES = 80;
    static final int MAX_CONFIG_LINES = 80;

    private static final Pattern MONOTONIC_STAMP = Pattern.compile("^\\s*(\\d+(?:\\.\\d+)?)\\s+");
    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_EVIDENCE_PATTERN = Pattern.compile(
            "DexSnappingGuide|onWindowSnappingChanged|mLastSnapType|DexSnappingGuideWindow|"
                    + "DexDockingController|DesktopModeVisualIndicator.*(?:snap|tile|split|left|right)|"
                    + "snapType\\s*[=:]\\s*[1-9]|snapping\\s*(?:show|guide|bound)|"
                    + "tiling\\s*(?:indicator|preview|show|snap|activate)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_PATTERN = Pattern.compile(
            "(?:onTaskMovedToDisplay|moveTaskToDisplay|reparent.*display|"
                    + "task.*displayId\\s*(?:->|changed to)|DesktopTasksController.*move.*display)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CHOREOGRAPHER_DRAG_END_PATTERN = Pattern.compile(
            "PointerChoreographer.*(?:Window drag finished|drag finished|ACTION_CANCEL)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BUTTON_RELEASE_PATTERN = Pattern.compile(
            "(?:ACTION_BUTTON_RELEASE|BUTTON_PRIMARY[^\\n]*(?:UP|RELEASE)|mouse[^\\n]*button[^\\n]*release)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "PointerChoreographer|WindowManager|InputManager|InputDispatcher|SystemUI|WMShell|"
                    + "ShellTaskOrganizer|DesktopTasksController|DesktopMode|TaskPositioner|"
                    + "DexSnapping|DexDocking|DexController|MultiTasking|MultiWindow|Freeform|"
                    + "SnappingGuide|WindowDecoration|DeXWindowDrag|SplitScreen|Transition|tiling",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SETTINGS_FILTER = Pattern.compile(
            "snap|dock|split|tiling|desktop|dex|drag|freeform|multiwindow|pointer|topology|edge|mouse",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WMSHELL_FILTER = Pattern.compile(
            "Desktop|Snap|Dock|Tiling|Drag|TaskPositioner|Freeform|Indicator|Visual|Edge|Display|Transition|Split",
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
        DRAG_START,
        SHARED_EDGE_APPROACH,
        SNAP_ACTIVATED,
        SNAP_SUPPRESS_ATTEMPT,
        SNAP_SUPPRESS_SUCCESS,
        SNAP_SUPPRESS_FAILED,
        VIRTUAL_MOUSE_RESET,
        POINTER_CHOREOGRAPHER_DRAG_END,
        POINTER_DISPLAY_CHANGED,
        TASK_DISPLAY_CHANGED,
        PHYSICAL_BUTTON_RELEASE,
        SNAP_RESTORED,
        TRANSFER_SUCCESS,
        TRANSFER_FAILED,
        POST_RESET_OBSERVATION_END
    }

    enum TriState { TRUE, FALSE, UNKNOWN }

    record TimelineEvent(
            long sourceMs,
            long readMs,
            EventType type,
            int displayId,
            int targetDisplayId,
            float rawX,
            float rawY,
            float dpX,
            float dpY,
            int taskId,
            String detail
    ) {
        String format() {
            String disp = displayId >= 0 ? "d" + displayId : "d?";
            if (targetDisplayId >= 0) disp += "->d" + targetDisplayId;
            String pos = (Float.isFinite(rawX) && Float.isFinite(rawY))
                    ? String.format(Locale.US, "raw=(%.1f,%.1f)", rawX, rawY)
                    : "raw=unknown";
            String dpPos = (Float.isFinite(dpX) && Float.isFinite(dpY))
                    ? String.format(Locale.US, "dp=(%.1f,%.1f)", dpX, dpY)
                    : "dp=unknown";
            String task = taskId > 0 ? "task=" + taskId : "task=UNKNOWN";
            long skew = readMs - sourceMs;
            String ts = sourceMs >= 0
                    ? "src=" + sourceMs + "ms read=" + readMs + "ms" + (skew != 0 ? " (skew=" + skew + "ms)" : "")
                    : "src=UNKNOWN read=" + readMs + "ms";
            return ts + " " + type.name() + " " + disp + " " + pos + " " + dpPos
                    + " " + task + (detail.isEmpty() ? "" : " | " + detail);
        }
    }

    record BufferedLogLine(long sourceMs, long readMs, String text) {
        String format() {
            String ts = sourceMs >= 0 ? "[src=" + sourceMs + " read=" + readMs + "] " : "[src=UNKNOWN read=" + readMs + "] ";
            return ts + text;
        }
    }

    record LogEvidence(EventType type, int taskId, String line) {}

    record OutcomeSummary(
            TriState resetCommandSent,
            TriState dragLockReleased,
            long resetToDragEndMs,
            TriState pointerDisplayChanged,
            String pointerMoveDetail,
            TriState taskDisplayChanged,
            int observedTaskId,
            TriState physicalButtonRelease,
            TriState snapActivated,
            String transferVerdict
    ) {}

    private final Deque<TimelineEvent> events = new ArrayDeque<>();
    private final Deque<BufferedLogLine> logBuffer = new ArrayDeque<>();
    private final AtomicBoolean logRunning = new AtomicBoolean(false);
    private volatile java.lang.Process logProcess;
    private volatile Thread logThread;
    private volatile String logCollectorStatus = "IDLE";
    private volatile long totalLinesRead;
    private volatile long matchedLines;

    private int lastPointerDisplayId = -1;
    private long activeResetSentMs = -1L;
    private long activeDragEndMs = -1L;
    private boolean cycleResetSent;
    private boolean cycleResetFailed;
    private boolean cycleDragEndSeen;
    private boolean cyclePointerMoved;
    private String cyclePointerMoveDetail = "";
    private boolean cycleTaskMoved;
    private boolean cycleSnapSeen;
    private boolean cycleButtonReleaseSeen;
    private int lastObservedTaskId = -1;
    private boolean everResetSent;
    private boolean everDragEndSeen;
    private boolean everPointerMoved;
    private boolean everTaskMoved;
    private boolean everSnapSeen;
    private boolean everButtonReleaseSeen;

    synchronized void beginDragCycle(long sourceMs, long readMs, String detail) {
        activeResetSentMs = -1L;
        activeDragEndMs = -1L;
        cycleResetSent = false;
        cycleResetFailed = false;
        cycleDragEndSeen = false;
        cyclePointerMoved = false;
        cyclePointerMoveDetail = "";
        cycleTaskMoved = false;
        cycleSnapSeen = false;
        cycleButtonReleaseSeen = false;
        lastPointerDisplayId = -1;
        record(EventType.DRAG_START, sourceMs, readMs, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, -1, detail);
    }

    synchronized void record(EventType type, long sourceMs, long readMs, int displayId, int targetDisplayId,
                             float rawX, float rawY, float dpX, float dpY, int taskId, String detail) {
        if (taskId > 0) lastObservedTaskId = taskId;
        switch (type) {
            case VIRTUAL_MOUSE_RESET -> {
                if (detail != null && detail.contains("result=ok")) {
                    cycleResetSent = true;
                    everResetSent = true;
                    activeResetSentMs = sourceMs >= 0 ? sourceMs : readMs;
                } else if (detail != null && detail.contains("result=fail")) {
                    cycleResetFailed = true;
                }
            }
            case POINTER_CHOREOGRAPHER_DRAG_END -> {
                cycleDragEndSeen = true;
                everDragEndSeen = true;
                activeDragEndMs = sourceMs >= 0 ? sourceMs : readMs;
            }
            case POINTER_DISPLAY_CHANGED -> {
                cyclePointerMoved = true;
                everPointerMoved = true;
                cyclePointerMoveDetail = "d" + displayId + "->d" + targetDisplayId;
            }
            case TASK_DISPLAY_CHANGED -> {
                cycleTaskMoved = true;
                everTaskMoved = true;
            }
            case SNAP_ACTIVATED -> {
                cycleSnapSeen = true;
                everSnapSeen = true;
            }
            case PHYSICAL_BUTTON_RELEASE -> {
                cycleButtonReleaseSeen = true;
                everButtonReleaseSeen = true;
            }
            default -> {}
        }
        if (events.size() >= MAX_TIMELINE_EVENTS) events.removeFirst();
        events.addLast(new TimelineEvent(
                sourceMs, readMs, type, displayId, targetDisplayId,
                rawX, rawY, dpX, dpY, taskId, detail == null ? "" : detail));
    }

    synchronized void observePointerDisplay(long nowMs, int displayId,
                                            float rawX, float rawY, float dpX, float dpY,
                                            boolean postReset) {
        if (displayId < Display.DEFAULT_DISPLAY) return;
        int prev = lastPointerDisplayId;
        lastPointerDisplayId = displayId;
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId) {
            long resetDelta = activeResetSentMs >= 0 ? Math.max(0L, nowMs - activeResetSentMs) : -1L;
            String note = (postReset ? "post_reset" : "during_drag")
                    + (resetDelta >= 0 ? " +reset=" + resetDelta + "ms" : "");
            record(EventType.POINTER_DISPLAY_CHANGED, nowMs, nowMs, prev, displayId,
                    rawX, rawY, dpX, dpY, -1, note);
        }
    }

    synchronized void finishPostResetObservation(long nowMs, long windowMs) {
        OutcomeSummary outcome = currentOutcomeLocked();
        String detail = "window=" + windowMs + "ms"
                + " resetSent=" + outcome.resetCommandSent()
                + " dragLockReleased=" + outcome.dragLockReleased()
                + " pointerChanged=" + outcome.pointerDisplayChanged()
                + " taskChanged=" + outcome.taskDisplayChanged()
                + " verdict=" + outcome.transferVerdict();
        if ("SUCCESS".equals(outcome.transferVerdict())) {
            record(EventType.TRANSFER_SUCCESS, nowMs, nowMs, -1, -1,
                    Float.NaN, Float.NaN, Float.NaN, Float.NaN, outcome.observedTaskId(), detail);
        } else if ("FAILED".equals(outcome.transferVerdict())) {
            record(EventType.TRANSFER_FAILED, nowMs, nowMs, -1, -1,
                    Float.NaN, Float.NaN, Float.NaN, Float.NaN, outcome.observedTaskId(), detail);
        }
        record(EventType.POST_RESET_OBSERVATION_END, nowMs, nowMs, -1, -1,
                Float.NaN, Float.NaN, Float.NaN, Float.NaN, outcome.observedTaskId(), detail);
    }

    private OutcomeSummary currentOutcomeLocked() {
        long resetToEnd = (activeResetSentMs >= 0 && activeDragEndMs >= activeResetSentMs)
                ? (activeDragEndMs - activeResetSentMs) : -1L;
        TriState resetState = cycleResetSent ? TriState.TRUE
                : (cycleResetFailed ? TriState.FALSE : (everResetSent ? TriState.TRUE : TriState.UNKNOWN));
        TriState dragEndState = cycleDragEndSeen ? TriState.TRUE
                : (everDragEndSeen ? TriState.TRUE : TriState.UNKNOWN);
        TriState pointerState = cyclePointerMoved ? TriState.TRUE
                : (everPointerMoved ? TriState.TRUE : TriState.UNKNOWN);
        TriState taskState = cycleTaskMoved ? TriState.TRUE
                : (everTaskMoved ? TriState.TRUE : TriState.UNKNOWN);
        TriState buttonState = (cycleButtonReleaseSeen || everButtonReleaseSeen) ? TriState.TRUE : TriState.UNKNOWN;
        TriState snapState = (cycleSnapSeen || everSnapSeen) ? TriState.TRUE : TriState.UNKNOWN;

        // Strict verdict: NEVER conflate reset sent / drag end / pointer move with actual window transfer!
        String verdict;
        if (cyclePointerMoved && cycleTaskMoved) {
            verdict = "SUCCESS";
        } else if (cycleResetFailed || (cycleSnapSeen && !cycleTaskMoved)) {
            verdict = "FAILED";
        } else {
            verdict = "UNKNOWN";
        }
        return new OutcomeSummary(
                resetState, dragEndState, resetToEnd, pointerState, cyclePointerMoveDetail,
                taskState, lastObservedTaskId, buttonState, snapState, verdict);
    }

    synchronized OutcomeSummary outcomeSummary() {
        return currentOutcomeLocked();
    }

    synchronized List<TimelineEvent> snapshotEvents() {
        return new ArrayList<>(events);
    }

    synchronized List<BufferedLogLine> snapshotLogs() {
        return new ArrayList<>(logBuffer);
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
                    long srcMs = parseMonotonicMs(line);
                    ingestLogLine(line, srcMs, readMs);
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

    synchronized void ingestLogLine(String line, long sourceMs, long readMs) {
        String trimmed = compact(line, 260);
        if (logBuffer.size() >= MAX_LOG_LINES) logBuffer.removeFirst();
        logBuffer.addLast(new BufferedLogLine(sourceMs, readMs, trimmed));

        LogEvidence ev = parseLogLineForEvidence(trimmed);
        if (ev != null) {
            record(ev.type(), sourceMs, readMs, -1, -1,
                    Float.NaN, Float.NaN, Float.NaN, Float.NaN, ev.taskId(), ev.line());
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
        if (SNAP_EVIDENCE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_ACTIVATED, taskId, compact(line, 200));
        }
        if (TASK_DISPLAY_CHANGE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, compact(line, 200));
        }
        if (BUTTON_RELEASE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.PHYSICAL_BUTTON_RELEASE, taskId, compact(line, 200));
        }
        if (CHOREOGRAPHER_DRAG_END_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.POINTER_CHOREOGRAPHER_DRAG_END, taskId, compact(line, 200));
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
                if (m.getName().toLowerCase(Locale.ROOT).contains("dragtask")
                        || m.getName().toLowerCase(Locale.ROOT).contains("snapping")
                        || m.getName().toLowerCase(Locale.ROOT).contains("dock")) {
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
            OutcomeSummary outcome,
            List<TimelineEvent> timeline,
            List<BufferedLogLine> logs,
            String firmwareContext
    ) {
        StringBuilder sb = new StringBuilder(16_384);
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.5 — Edge Snap & Post-Reset Diagnostic\n");
        sb.append("timestamp=").append(timestampIso).append('\n');
        sb.append("device=").append(manufacturer).append(' ').append(model)
                .append(" android=").append(androidRelease).append(" (API ").append(androidApi).append(")")
                .append(" oneUiPlatform=").append(oneUiPlatform)
                .append(" shizukuUid=").append(shizukuUid).append('\n');
        sb.append("edgeSnapGuardStatus=NOT_IMPLEMENTED (One UI 9 removed legacy registerDexSnappingCallback; WM Shell/DesktopMode runs in SystemUI — no verified UID 2000 per-edge suppression API)\n");
        sb.append("postResetObserver=INDEPENDENT_READ_ONLY window=").append(POST_RESET_OBSERVE_MS).append("ms (never injects reset)\n");
        sb.append("logCollector=status:").append(logStatus)
                .append(" linesRead:").append(linesRead)
                .append(" linesMatched:").append(linesMatched)
                .append(" buffered:").append(logs.size()).append('/').append(MAX_LOG_LINES).append('\n');
        sb.append("dragSettings=").append(dragSettingsSummary).append("\n\n");

        sb.append("=== SEPARATED OUTCOMES (DO NOT CONFLATE) ===\n");
        sb.append("resetCommandSent=").append(outcome.resetCommandSent()).append('\n');
        sb.append("dragLockReleased(PointerChoreographer)=").append(outcome.dragLockReleased())
                .append(outcome.resetToDragEndMs() >= 0 ? " (+" + outcome.resetToDragEndMs() + "ms after reset)" : "").append('\n');
        sb.append("pointerDisplayChanged=").append(outcome.pointerDisplayChanged())
                .append(outcome.pointerMoveDetail().isEmpty() ? "" : " (" + outcome.pointerMoveDetail() + ")").append('\n');
        sb.append("taskDisplayChanged=").append(outcome.taskDisplayChanged())
                .append(" taskId=").append(outcome.observedTaskId() > 0 ? outcome.observedTaskId() : "UNKNOWN").append('\n');
        sb.append("physicalButtonRelease=").append(outcome.physicalButtonRelease())
                .append(outcome.physicalButtonRelease() == TriState.UNKNOWN ? " (unavailable without MONITOR_INPUT)" : "").append('\n');
        sb.append("snapActivated=").append(outcome.snapActivated()).append('\n');
        sb.append("snapSuppressAttempt=NONE (no verified per-edge API)\n");
        sb.append("transferVerdict=").append(outcome.transferVerdict()).append("\n\n");

        sb.append("=== DISPLAY TOPOLOGY ===\n").append(topologySummary).append('\n');

        sb.append("=== MONOTONIC TIMELINE (").append(timeline.size()).append(" events; src=event time, read=collector time) ===\n");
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

        sb.append("\n=== CONTINUOUS LOGCAT RING BUFFER (").append(logs.size()).append(" lines) ===\n");
        if (logs.isEmpty()) {
            sb.append("(no matching lines buffered yet; status=").append(logStatus).append(")\n");
        } else {
            for (BufferedLogLine line : logs) {
                if (!appendSafe(sb, line.format() + "\n")) break;
            }
        }

        sb.append("\n=== NOTE ===\n");
        sb.append("DEV5 keeps DEV2 reset/uinput/REL_X/2dp/0.5dp/20ms/delay unchanged.\n");
        sb.append("Post-reset observer is strictly read-only and never triggers reset.\n");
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
                outcomeSummary(),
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
