package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.Process;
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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Non-blocking monotonic timeline recorder and off-thread diagnostic report builder for
 * Samsung DeX Edge Snap vs. cross-display window drag conflicts.
 *
 * <p>Recording into this class is O(1) in memory — never performs IPC, I/O, or {@code dumpsys}
 * inside the cursor polling loop.
 */
final class EdgeSnapDiagnostics {
    static final int MAX_TIMELINE_EVENTS = 160;
    static final int MAX_LOGCAT_LINES = 120;
    static final int MAX_REPORT_CHARS = 180_000;

    private static final Pattern TASK_ID_PATTERN = Pattern.compile(
            "(?:taskId|mTaskId|task\\s*#)\\s*[=:]?\\s*(\\d{1,7})", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNAP_EVIDENCE_PATTERN = Pattern.compile(
            "DexSnappingGuide|onWindowSnappingChanged|mLastSnapType|DexSnappingGuideWindow|"
                    + "DexDockingController|snapType\\s*[=:]\\s*[1-9]|snapping\\s*(?:show|guide|bound)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TASK_DISPLAY_CHANGE_PATTERN = Pattern.compile(
            "(?:onTaskMovedToDisplay|moveTaskToDisplay|reparent.*display|task.*displayId\\s*(?:->|changed to))",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern RELEVANT_LOG_LINE = Pattern.compile(
            "WindowManager|InputManager|PointerChoreographer|SystemUI|WMShell|ShellTaskOrganizer|"
                    + "DexSnapping|DexDocking|TaskPositioner|MultiTasking|MultiWindow|Freeform|"
                    + "DesktopMode|DeXWindowDrag|DexController|SnappingGuide|WindowDecoration",
            Pattern.CASE_INSENSITIVE);

    enum EventType {
        DRAG_DETECTED,
        SHARED_EDGE_ENTER,
        SNAP_DETECTED,
        SNAP_SUPPRESS_ATTEMPT,
        SNAP_SUPPRESS_RESULT,
        VIRTUAL_MOUSE_RESET,
        POINTER_DISPLAY_CHANGED,
        TASK_DISPLAY_CHANGED,
        SHARED_EDGE_EXIT,
        SNAP_RESTORED,
        DRAG_END
    }

    record TimelineEvent(
            long monotonicMs,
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
            return monotonicMs + "ms " + type.name() + " " + disp + " " + pos + " " + dpPos
                    + " " + task + (detail.isEmpty() ? "" : " | " + detail);
        }
    }

    record LogEvidence(EventType type, int taskId, String line) {}

    private final Deque<TimelineEvent> events = new ArrayDeque<>();
    private int lastPointerDisplayId = -1;
    private boolean snapEvidenceSeen;
    private boolean taskDisplayChangeSeen;
    private int lastObservedTaskId = -1;

    synchronized void clear() {
        events.clear();
        lastPointerDisplayId = -1;
        snapEvidenceSeen = false;
        taskDisplayChangeSeen = false;
        lastObservedTaskId = -1;
    }

    synchronized void record(EventType type, long monotonicMs, int displayId, int targetDisplayId,
                             float rawX, float rawY, float dpX, float dpY, int taskId, String detail) {
        if (type == EventType.SNAP_DETECTED) snapEvidenceSeen = true;
        if (type == EventType.TASK_DISPLAY_CHANGED) taskDisplayChangeSeen = true;
        if (taskId > 0) lastObservedTaskId = taskId;
        if (events.size() >= MAX_TIMELINE_EVENTS) events.removeFirst();
        events.addLast(new TimelineEvent(
                monotonicMs, type, displayId, targetDisplayId, rawX, rawY, dpX, dpY, taskId,
                detail == null ? "" : detail));
    }

    synchronized void observePointerDisplay(long monotonicMs, int displayId,
                                            float rawX, float rawY, float dpX, float dpY) {
        if (displayId < Display.DEFAULT_DISPLAY) return;
        int prev = lastPointerDisplayId;
        lastPointerDisplayId = displayId;
        if (prev >= Display.DEFAULT_DISPLAY && prev != displayId) {
            record(EventType.POINTER_DISPLAY_CHANGED, monotonicMs, prev, displayId,
                    rawX, rawY, dpX, dpY, -1, "pointer_moved_display");
        }
    }

    synchronized void resetPointerDisplay() {
        lastPointerDisplayId = -1;
    }

    synchronized List<TimelineEvent> snapshotEvents() {
        return new ArrayList<>(events);
    }

    synchronized boolean snapEvidenceSeen() {
        return snapEvidenceSeen;
    }

    synchronized boolean taskDisplayChangeSeen() {
        return taskDisplayChangeSeen;
    }

    synchronized int lastObservedTaskId() {
        return lastObservedTaskId;
    }

    static LogEvidence parseLogLineForEvidence(String line) {
        if (line == null || line.isBlank()) return null;
        int taskId = extractTaskId(line);
        if (SNAP_EVIDENCE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.SNAP_DETECTED, taskId, compact(line, 220));
        }
        if (TASK_DISPLAY_CHANGE_PATTERN.matcher(line).find()) {
            return new LogEvidence(EventType.TASK_DISPLAY_CHANGED, taskId, compact(line, 220));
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

    static List<String> filterRelevantLogcat(String rawLogcat, int maxLines) {
        if (rawLogcat == null || rawLogcat.isBlank() || maxLines <= 0) return List.of();
        List<String> matched = new ArrayList<>();
        for (String line : rawLogcat.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (RELEVANT_LOG_LINE.matcher(trimmed).find()) {
                matched.add(compact(trimmed, 240));
            }
        }
        if (matched.size() <= maxLines) return matched;
        return new ArrayList<>(matched.subList(matched.size() - maxLines, matched.size()));
    }

    /** Captures bounded recent logcat off the mouse polling thread (never inside pollEdgeOnce). */
    static String captureRecentLogcat() {
        java.lang.Process process = null;
        try {
            process = new ProcessBuilder(
                    "/system/bin/timeout", "-k", "2", "4",
                    "/system/bin/logcat", "-d", "-t", "350", "-v", "monotonic")
                    .redirectErrorStream(true)
                    .start();
            StringBuilder out = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (out.length() > 200_000) break;
                    out.append(line).append('\n');
                }
            }
            process.waitFor();
            return out.toString();
        } catch (Throwable ex) {
            return "LOGCAT_ERROR: " + ex.getClass().getSimpleName()
                    + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
        } finally {
            if (process != null) {
                process.destroy();
                if (process.isAlive()) process.destroyForcibly();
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
                        .append(" dpi=").append(s.densityDpi())
                        .append(" refresh=").append(s.refreshRate())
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
            List<TimelineEvent> timeline,
            boolean snapSeenInTimeline,
            boolean taskDisplayChangedInTimeline,
            String rawLogcat
    ) {
        List<String> filteredLogs = filterRelevantLogcat(rawLogcat, MAX_LOGCAT_LINES);
        List<LogEvidence> logEvidences = new ArrayList<>();
        boolean snapSeenInLog = false;
        boolean taskMoveSeenInLog = false;
        int logTaskId = -1;
        for (String line : filteredLogs) {
            LogEvidence ev = parseLogLineForEvidence(line);
            if (ev != null) {
                logEvidences.add(ev);
                if (ev.type() == EventType.SNAP_DETECTED) snapSeenInLog = true;
                if (ev.type() == EventType.TASK_DISPLAY_CHANGED) taskMoveSeenInLog = true;
                if (ev.taskId() > 0 && logTaskId < 0) logTaskId = ev.taskId();
            }
        }

        boolean snapObserved = snapSeenInTimeline || snapSeenInLog;
        boolean taskMoveObserved = taskDisplayChangedInTimeline || taskMoveSeenInLog;

        StringBuilder sb = new StringBuilder(16_384);
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.4 — Edge Snap Diagnostic\n");
        sb.append("timestamp=").append(timestampIso).append('\n');
        sb.append("device=").append(manufacturer).append(' ').append(model)
                .append(" android=").append(androidRelease).append(" (API ").append(androidApi).append(")")
                .append(" oneUiPlatform=").append(oneUiPlatform)
                .append(" shizukuUid=").append(shizukuUid).append('\n');
        sb.append("edgeSnapGuardStatus=NOT_IMPLEMENTED (no verified Samsung per-edge snap-suppression API found yet; awaiting One UI 8/9 probe)\n");
        sb.append("refFrameworkFinding=488315/samsung_framework executes DexSnappingGuide inside SystemUI/WM Shell; ATM.getMultiTaskingBinder() callbacks are observer-only\n");
        sb.append("dragSettings=").append(dragSettingsSummary).append('\n');
        sb.append("evidenceStatus=SNAP_DETECTED:")
                .append(snapObserved ? "OBSERVED" : "UNKNOWN")
                .append(" TASK_DISPLAY_CHANGED:")
                .append(taskMoveObserved ? "OBSERVED" : "UNKNOWN")
                .append(" taskId:")
                .append(logTaskId > 0 ? Integer.toString(logTaskId) : "UNKNOWN")
                .append(" SNAP_SUPPRESS_ATTEMPT:NONE (no verified API)")
                .append(" SNAP_SUPPRESS_RESULT:NOT_SUPPORTED")
                .append(" SNAP_RESTORED:NOT_APPLICABLE")
                .append("\n\n");

        sb.append("=== DISPLAY TOPOLOGY ===\n").append(topologySummary).append('\n');

        sb.append("=== MONOTONIC TIMELINE (").append(timeline.size()).append(" events) ===\n");
        if (timeline.isEmpty()) {
            sb.append("(no drag events captured yet — enable Window Drag, drag a window slowly into a shared edge, then run Edge Snap Diagnostic again)\n");
        } else {
            for (TimelineEvent ev : timeline) {
                if (!appendSafe(sb, "- " + ev.format() + "\n")) break;
            }
        }

        sb.append("\n=== LOGCAT SNAP / TASK-DISPLAY EVIDENCE (").append(logEvidences.size()).append(") ===\n");
        if (logEvidences.isEmpty()) {
            sb.append("SNAP_DETECTED=UNKNOWN; TASK_DISPLAY_CHANGED=UNKNOWN (no matching SystemUI/WM Shell evidence in recent logcat slice)\n");
        } else {
            for (LogEvidence ev : logEvidences) {
                String line = "- " + ev.type().name()
                        + (ev.taskId() > 0 ? " task=" + ev.taskId() : " task=UNKNOWN")
                        + " | " + ev.line() + "\n";
                if (!appendSafe(sb, line)) break;
            }
        }

        sb.append("\n=== FILTERED LOGCAT EXCERPT (").append(filteredLogs.size()).append(" lines) ===\n");
        if (filteredLogs.isEmpty()) {
            sb.append(rawLogcat != null && rawLogcat.startsWith("LOGCAT_ERROR:") ? rawLogcat + "\n" : "(no matching log lines)\n");
        } else {
            for (String line : filteredLogs) {
                if (!appendSafe(sb, line + "\n")) break;
            }
        }

        sb.append("\n=== NOTE ===\n");
        sb.append("Only observed events are recorded. Unobserved SNAP_DETECTED / TASK_DISPLAY_CHANGED / taskId are explicitly marked UNKNOWN.\n");
        sb.append("No dumpsys or blocking Binder calls run inside the 20ms cursor polling loop.\n");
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
                snapshotEvents(),
                snapEvidenceSeen(),
                taskDisplayChangeSeen(),
                captureRecentLogcat()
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
