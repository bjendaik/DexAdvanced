package com.dexadvanced.multimonitor;

import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import android.view.Display;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV8 Exact-Target Task Transfer Engine & Read-Only Native Capability Probe.
 *
 * <p>Critical DEV7 findings enforced here:
 * <ul>
 *   <li>{@code WMShell moveToNextDisplay} is RELATIVE (d126→d125 deterministically landed on d0
 *       fullscreen twice!) — it is strictly restricted to explicit manual compatibility tests and
 *       NEVER used automatically as an exact-target primitive.</li>
 *   <li>No force-stop/relaunch, no intent reopening, no root desk moves, no repeated
 *       {@code moveToNextDisplay} hops, no intermediate d0 detours, no blind Binder transactions.</li>
 *   <li>If no safe exact-target API is available to UID 2000, returns
 *       {@code EXACT_TARGET_TRANSFER_UNSUPPORTED} honestly.</li>
 *   <li>Probes handoff candidates ({@code IWindowSession.startMovingTask},
 *       {@code IWindowManager.transferTouchGesture}, {@code IMultiTaskingBinder.notifyDragTaskToMoveStarted},
 *       {@code MultiDisplayTaskMover}, {@code RootTaskDesksOrganizer}) strictly read-only.</li>
 * </ul>
 */
final class NativeTaskTransfer {
    static final String METHOD_EXACT_AUTO = "exact_auto";
    static final String METHOD_ATM_MOVE_TASK = "atm_move_task";
    static final String METHOD_WMSHELL_MOVE_TO_DISPLAY = "wmshell_move_to_display";
    static final String METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT = "wmshell_move_to_next";

    private static final Pattern DISPLAY_HEADER = Pattern.compile("Display #(\\d+)\\b");
    private static final Pattern TASK_HEADER = Pattern.compile("Task\\{[0-9a-fA-F]+\\s+#(\\d+)\\s+(.*)");
    private static final Pattern ACTIVITY_PAIR = Pattern.compile("(?:realActivity|topActivity|A)=([A-Za-z0-9._:/-]+)");
    private static final Pattern TYPE_PATTERN = Pattern.compile("type=([a-zA-Z0-9_]+)");
    private static final Pattern MODE_PATTERN = Pattern.compile("(?:mode|windowingMode)=([a-zA-Z0-9_]+)");
    private static final Pattern BOUNDS_PATTERN = Pattern.compile("mBounds=Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern PLAIN_RECT_PATTERN = Pattern.compile("Rect\\((-?\\d+),\\s*(-?\\d+)\\s*-\\s*(-?\\d+),\\s*(-?\\d+)\\)");
    private static final Pattern CHILD_COUNT_PATTERN = Pattern.compile("numActivities=(\\d+)");
    private static final Pattern ROOT_TASK_ID_PATTERN = Pattern.compile("rootTaskId=(\\d+)");
    private static final Pattern IS_LEAF_PATTERN = Pattern.compile("isLeafTask=(true|false)");

    private static volatile String exactTransferSupportStatus = "UNKNOWN";
    private static volatile EdgeSnapRecoveryStateMachine.HandoffCapability handoffCapability =
            EdgeSnapRecoveryStateMachine.HandoffCapability.UNKNOWN;

    record ActiveTask(
            int taskId,
            int displayId,
            int rootTaskId,
            String component,
            String type,
            String windowingMode,
            String bounds,
            int numActivities,
            boolean isDeskOrMultiWindowContainer
    ) {
        String summary() {
            return "taskId=" + taskId
                    + " displayId=" + displayId
                    + " rootTaskId=" + rootTaskId
                    + " type=" + type
                    + " mode=" + windowingMode
                    + " bounds=" + bounds
                    + " numActivities=" + numActivities
                    + " deskOrContainer=" + isDeskOrMultiWindowContainer
                    + " component=" + component;
        }

        Bundle toBundle() {
            Bundle b = new Bundle();
            b.putInt("taskId", taskId);
            b.putInt("displayId", displayId);
            b.putInt("rootTaskId", rootTaskId);
            b.putString("component", component);
            b.putString("type", type);
            b.putString("windowingMode", windowingMode);
            b.putString("bounds", bounds);
            b.putInt("numActivities", numActivities);
            b.putBoolean("deskOrContainer", isDeskOrMultiWindowContainer);
            return b;
        }
    }

    record CommandResult(int exitCode, String output, String error) {}

    record TransferOutcome(
            EdgeSnapRecoveryStateMachine.TransferVerdict verdict,
            String methodUsed,
            int taskId,
            int sourceDisplayId,
            int targetDisplayId,
            int actualDisplayId,
            String beforeMode,
            String afterMode,
            long commandLatencyMs,
            long verifyLatencyMs,
            String beforeBounds,
            String afterBounds,
            String execDetail,
            String report
    ) {}

    private NativeTaskTransfer() {}

    static String exactSupportStatus() { return exactTransferSupportStatus; }
    static EdgeSnapRecoveryStateMachine.HandoffCapability handoffCapability() { return handoffCapability; }

    /** Rejects impossible intermediate bounds such as Rect(3850,1098-4806,2122) on a 1920x1080 display. */
    static boolean isValidLocalBounds(String bounds, int displayWidth, int displayHeight) {
        if (bounds == null || bounds.isBlank() || displayWidth <= 0 || displayHeight <= 0) return false;
        Matcher m = PLAIN_RECT_PATTERN.matcher(bounds);
        if (!m.find()) return false;
        int l = safeParseInt(m.group(1), -1);
        int t = safeParseInt(m.group(2), -1);
        int r = safeParseInt(m.group(3), -1);
        int b = safeParseInt(m.group(4), -1);
        if (r <= l || b <= t) return false;
        // Reject bounds completely outside the display or larger than 1.5x display dimensions.
        if (l >= displayWidth || t >= displayHeight || r <= 0 || b <= 0) return false;
        return (r - l) <= displayWidth * 3 / 2 && (b - t) <= displayHeight * 3 / 2;
    }

    static List<ActiveTask> parseActiveTasks(String dumpsysOutput) {
        if (dumpsysOutput == null || dumpsysOutput.isBlank()) return List.of();
        Map<Integer, ActiveTask> byId = new LinkedHashMap<>();
        int currentDisplay = -1;
        int taskId = -1;
        int rootTaskId = -1;
        String component = "";
        String type = "unknown";
        String mode = "unknown";
        String bounds = "unknown";
        int numActivities = -1;
        boolean hasDeskHint = false;
        boolean leafTaskFlag = true;
        boolean seenLeafFlag = false;

        for (String raw : dumpsysOutput.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;

            Matcher dm = DISPLAY_HEADER.matcher(line);
            if (dm.find() && line.startsWith("Display #")) {
                flushTask(byId, taskId, currentDisplay, rootTaskId, component, type, mode, bounds,
                        numActivities, hasDeskHint || (seenLeafFlag && !leafTaskFlag));
                taskId = -1;
                currentDisplay = safeParseInt(dm.group(1), -1);
                continue;
            }

            Matcher tm = TASK_HEADER.matcher(line);
            if (tm.find() && (line.startsWith("* Task{") || line.startsWith("Task{"))) {
                flushTask(byId, taskId, currentDisplay, rootTaskId, component, type, mode, bounds,
                        numActivities, hasDeskHint || (seenLeafFlag && !leafTaskFlag));
                taskId = safeParseInt(tm.group(1), -1);
                String rest = tm.group(2);
                rootTaskId = taskId;
                component = "";
                type = "unknown";
                mode = "unknown";
                bounds = "unknown";
                numActivities = -1;
                String lowerRest = rest.toLowerCase(Locale.ROOT);
                hasDeskHint = lowerRest.contains("desk") || lowerRest.contains("stage")
                        || lowerRest.contains("minimizeddesk");
                leafTaskFlag = true;
                seenLeafFlag = false;

                Matcher typeM = TYPE_PATTERN.matcher(rest);
                if (typeM.find()) type = typeM.group(1);
                Matcher modeM = MODE_PATTERN.matcher(rest);
                if (modeM.find()) mode = modeM.group(1);
                Matcher actM = ACTIVITY_PAIR.matcher(rest);
                if (actM.find()) component = actM.group(1);
                Matcher rootM = ROOT_TASK_ID_PATTERN.matcher(rest);
                if (rootM.find()) rootTaskId = safeParseInt(rootM.group(1), taskId);
                Matcher leafM = IS_LEAF_PATTERN.matcher(rest);
                if (leafM.find()) {
                    seenLeafFlag = true;
                    leafTaskFlag = Boolean.parseBoolean(leafM.group(1));
                }
                continue;
            }

            if (taskId <= 0) continue;

            if (bounds.equals("unknown")) {
                Matcher bm = BOUNDS_PATTERN.matcher(line);
                if (bm.find()) {
                    bounds = "Rect(" + bm.group(1) + "," + bm.group(2) + "-" + bm.group(3) + "," + bm.group(4) + ")";
                }
            }
            if (component.isEmpty()) {
                Matcher actM = ACTIVITY_PAIR.matcher(line);
                if (actM.find()) component = actM.group(1);
            }
            if (mode.equals("unknown")) {
                Matcher modeM = MODE_PATTERN.matcher(line);
                if (modeM.find()) mode = modeM.group(1);
            }
            if (numActivities < 0) {
                Matcher nm = CHILD_COUNT_PATTERN.matcher(line);
                if (nm.find()) numActivities = safeParseInt(nm.group(1), -1);
            }
            if (rootTaskId == taskId) {
                Matcher rm = ROOT_TASK_ID_PATTERN.matcher(line);
                if (rm.find()) rootTaskId = safeParseInt(rm.group(1), taskId);
            }
            if (!seenLeafFlag) {
                Matcher lm = IS_LEAF_PATTERN.matcher(line);
                if (lm.find()) {
                    seenLeafFlag = true;
                    leafTaskFlag = Boolean.parseBoolean(lm.group(1));
                }
            }
            String lowerLine = line.toLowerCase(Locale.ROOT);
            if (lowerLine.contains("isdeskroot=true") || lowerLine.contains("haschildtasks=true")
                    || lowerLine.contains("minimizeddesk")) {
                hasDeskHint = true;
            }
        }
        flushTask(byId, taskId, currentDisplay, rootTaskId, component, type, mode, bounds,
                numActivities, hasDeskHint || (seenLeafFlag && !leafTaskFlag));
        return new ArrayList<>(byId.values());
    }

    private static void flushTask(
            Map<Integer, ActiveTask> out, int taskId, int displayId, int rootTaskId,
            String component, String type, String mode, String bounds,
            int numActivities, boolean isDeskOrContainer
    ) {
        if (taskId <= 0 || displayId < Display.DEFAULT_DISPLAY) return;
        String lowerType = type.toLowerCase(Locale.ROOT);
        if ("home".equals(lowerType) || "recents".equals(lowerType) || "dream".equals(lowerType)) return;
        if (component.isEmpty() && !isDeskOrContainer) return;
        if (component.contains("Launcher") && "home".equals(lowerType)) return;
        ActiveTask existing = out.get(taskId);
        if (existing != null && !existing.bounds().equals("unknown") && bounds.equals("unknown")) return;
        out.put(taskId, new ActiveTask(
                taskId, displayId, rootTaskId,
                component.isEmpty() ? "(container)" : component,
                type, mode, bounds, numActivities, isDeskOrContainer));
    }

    /** Computes DPI-scaled, target-clamped restored freeform bounds without jumping off-screen. */
    static String computeRestoredBounds(
            String originalBounds,
            int srcWidth, int srcHeight, int srcDpi,
            int dstWidth, int dstHeight, int dstDpi
    ) {
        if (!isValidLocalBounds(originalBounds, srcWidth, srcHeight) || dstWidth <= 0 || dstHeight <= 0) {
            return "UNKNOWN";
        }
        Matcher m = PLAIN_RECT_PATTERN.matcher(originalBounds);
        if (!m.find()) return "UNKNOWN";
        int l = safeParseInt(m.group(1), 0);
        int t = safeParseInt(m.group(2), 0);
        int r = safeParseInt(m.group(3), 0);
        int b = safeParseInt(m.group(4), 0);
        int origW = r - l;
        int origH = b - t;
        float scale = (srcDpi > 0 && dstDpi > 0) ? ((float) dstDpi / (float) srcDpi) : 1f;
        int targetW = Math.min(dstWidth, Math.max(200, Math.round(origW * scale)));
        int targetH = Math.min(dstHeight, Math.max(150, Math.round(origH * scale)));
        float xRatio = Math.max(0f, Math.min(1f, (float) l / (float) srcWidth));
        float yRatio = Math.max(0f, Math.min(1f, (float) t / (float) srcHeight));
        int newL = Math.max(0, Math.min(dstWidth - targetW, Math.round(xRatio * dstWidth)));
        int newT = Math.max(0, Math.min(dstHeight - targetH, Math.round(yRatio * dstHeight)));
        return "Rect(" + newL + "," + newT + "-" + (newL + targetW) + "," + (newT + targetH) + ")";
    }

    /** Strict DEV8 verification classifier — never trusts exit code 0 alone. */
    static EdgeSnapRecoveryStateMachine.TransferVerdict classifyTransferVerdict(
            int beforeDisplayId,
            int targetDisplayId,
            String beforeMode,
            int afterDisplayId,
            String afterMode,
            boolean afterFound,
            String execDetail
    ) {
        String lower = execDetail == null ? "" : execDetail.toLowerCase(Locale.ROOT);
        if (lower.contains("securityexception") || lower.contains("permission denial")
                || lower.contains("requires permission") || lower.contains("permission_denied")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.PERMISSION_DENIED;
        }
        if (lower.contains("method_not_found") || lower.contains("does not advertise")
                || lower.contains("unknown command") || lower.contains("exact_target_transfer_unsupported")
                || lower.startsWith("skipped")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED;
        }
        if (afterFound) {
            if (afterDisplayId == targetDisplayId) {
                if ("freeform".equalsIgnoreCase(beforeMode) && "fullscreen".equalsIgnoreCase(afterMode)) {
                    return EdgeSnapRecoveryStateMachine.TransferVerdict.WINDOWING_MODE_CHANGED_UNEXPECTEDLY;
                }
                return EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET;
            }
            if (afterDisplayId >= Display.DEFAULT_DISPLAY && afterDisplayId != beforeDisplayId) {
                return EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY;
            }
            if (afterDisplayId == beforeDisplayId) {
                return EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_NOT_MOVED;
            }
        } else if (lower.startsWith("ok") || lower.contains("exit=0")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_VANISHED;
        }
        if (lower.startsWith("fail") || lower.contains("error=")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.FAILED;
        }
        return EdgeSnapRecoveryStateMachine.TransferVerdict.TRANSFER_UNVERIFIED;
    }

    static List<ActiveTask> listActiveTasks() {
        CommandResult res = runShell(5, "/system/bin/dumpsys", "activity", "activities");
        return parseActiveTasks(res.output());
    }

    static Bundle listActiveTasksBundle(DisplayTopologyRegistry topology) {
        Bundle result = new Bundle();
        ArrayList<Bundle> taskBundles = new ArrayList<>();
        for (ActiveTask t : listActiveTasks()) {
            taskBundles.add(t.toBundle());
        }
        ArrayList<Bundle> displayBundles = new ArrayList<>();
        if (topology != null) {
            for (var d : topology.snapshotDisplays()) {
                if (!d.desktopEligible() && d.runtimeId() != Display.DEFAULT_DISPLAY) continue;
                if (d.state() != Display.STATE_ON || d.type() == MiracastPlatform.TYPE_VIRTUAL) continue;
                Bundle b = new Bundle();
                b.putInt("id", d.runtimeId());
                b.putString("name", d.name());
                b.putString("uniqueId", d.uniqueId());
                b.putInt("width", d.width());
                b.putInt("height", d.height());
                b.putInt("dpi", d.dpi());
                b.putString("kind", d.kind());
                b.putBoolean("desktopEligible", d.desktopEligible());
                displayBundles.add(b);
            }
        }
        result.putParcelableArrayList("tasks", taskBundles);
        result.putParcelableArrayList("displays", displayBundles);
        result.putLong("topologyGeneration", topology != null ? topology.generation() : 0L);
        result.putLong("refreshedAtMs", System.currentTimeMillis());
        return result;
    }

    static ActiveTask findTaskById(int taskId) {
        for (ActiveTask t : listActiveTasks()) {
            if (t.taskId() == taskId) return t;
        }
        return null;
    }

    /** Strictly read-only capability probe of exact-transfer & native drag-handoff candidates. */
    static String probeCapabilities(DisplayTopologyRegistry topology) {
        handoffCapability = EdgeSnapRecoveryStateMachine.HandoffCapability.PROBING;
        StringBuilder sb = new StringBuilder();
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.8 — Native Exact Transfer & Drag Handoff Probe\n");
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(" oneUiPlatform=").append(readOneUiPlatform())
                .append(" shizukuUid=").append(Process.myUid()).append('\n');
        if (topology != null) {
            sb.append("topologyGeneration=").append(topology.generation())
                    .append(" defaultDisplayDesktopEligible=").append(topology.defaultDisplayDesktopEligible()).append('\n');
            sb.append(topology.formatDisplaysSummary()).append("\n\n");
        }

        sb.append("=== 1. WMShell desktopmode help ===\n");
        CommandResult desktopHelp = runShell(4,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "desktopmode", "help");
        String helpText = desktopHelp.output();
        String lowerHelp = helpText.toLowerCase(Locale.ROOT);
        boolean hasMoveToDisplay = lowerHelp.contains("movetodisplay");
        boolean hasMoveToNext = lowerHelp.contains("movetonextdisplay");
        sb.append("exit=").append(desktopHelp.exitCode()).append('\n');
        sb.append(truncate(filterNonBlank(helpText, 80), 4_500)).append('\n');
        sb.append("hasExactMoveToDisplay=").append(hasMoveToDisplay)
                .append(" hasRelativeMoveToNextDisplay=").append(hasMoveToNext).append("\n\n");

        sb.append("=== 2. WMShell MultiDisplayTaskMover / RootTaskDesksOrganizer dump (READ-ONLY) ===\n");
        CommandResult wmDump = runShell(4,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell");
        sb.append(filterPattern(wmDump.output(),
                Pattern.compile("MultiDisplayTaskMover|RootTaskDesks|DesktopTasksController|deskId|isDefaultDisplayDesktopEligible|deferring move|bounds restore", Pattern.CASE_INSENSITIVE),
                60)).append("\n\n");

        sb.append("=== 3. IActivityTaskManager exact moveTaskToDisplay check (NOT invoked) ===\n");
        String atmReport = probeAtmMethods();
        boolean hasAtmExact = atmReport.contains("moveTaskToDisplay(");
        sb.append(atmReport).append('\n');

        sb.append("=== 4. Native Gesture Handoff Candidates (reflection metadata ONLY, NOT invoked) ===\n");
        sb.append(probeHandoffCandidates()).append('\n');

        sb.append("=== 5. ActivityTaskManager shell command help (READ-ONLY) ===\n");
        CommandResult amHelp = runShell(3, "/system/bin/cmd", "activity", "help");
        sb.append(filterPattern(amHelp.output(),
                Pattern.compile("display|move|task|reparent|desktop|freeform", Pattern.CASE_INSENSITIVE), 35)).append("\n\n");

        exactTransferSupportStatus = (hasAtmExact || hasMoveToDisplay) ? "SUPPORTED" : "EXACT_TARGET_TRANSFER_UNSUPPORTED";
        // Metadata inspection alone never proves UID 2000 drag-handoff permission or semantics.
        handoffCapability = EdgeSnapRecoveryStateMachine.HandoffCapability.UNSUPPORTED_CONFIRMED;
        sb.append("=== CAPABILITY SUMMARY ===\n");
        sb.append("exactTargetTransfer=").append(exactTransferSupportStatus).append('\n');
        sb.append("relativeMoveToNextDisplay=").append(hasMoveToNext ? "AVAILABLE_MANUAL_COMPAT_ONLY" : "UNAVAILABLE").append('\n');
        sb.append("nativeDragHandoff=").append(handoffCapability.name())
                .append(" (MultiDisplayTaskMover lives in SystemUI; startMovingTask/transferTouchGesture require owning window/channel)\n");
        return sb.toString();
    }

    private static String probeAtmMethods() {
        try {
            Object atmProxy = getAtmProxy();
            if (atmProxy == null) return "activity_task=SERVICE_NULL\n";
            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager", false, NativeTaskTransfer.class.getClassLoader());
            List<String> hits = new ArrayList<>();
            for (Method m : atmClass.getDeclaredMethods()) {
                String n = m.getName().toLowerCase(Locale.ROOT);
                if (n.contains("movetask") || n.contains("moveroot") || n.contains("display")
                        || n.contains("reparent") || n.contains("startmoving")) {
                    hits.add("  - " + SamsungDragApiProbe.formatSignature(m));
                }
            }
            return "atmProxy=" + atmProxy.getClass().getName() + " matches=" + hits.size() + "\n"
                    + (hits.isEmpty() ? "  (none)\n" : String.join("\n", hits) + "\n");
        } catch (Throwable ex) {
            return "error=" + ex.getClass().getSimpleName() + ": " + ex.getMessage() + "\n";
        }
    }

    private static String probeHandoffCandidates() {
        StringBuilder sb = new StringBuilder();
        sb.append(inspectMethods("android.view.IWindowSession", "startMovingTask", "finishMovingTask", "transfer"));
        sb.append(inspectMethods("android.view.IWindowManager", "transferTouchGesture", "transferTouch", "pilfer", "display"));
        sb.append(inspectMethods("com.samsung.android.multiwindow.IMultiTaskingBinder",
                "notifyDragTask", "drag", "moveTask", "desktop", "display"));
        sb.append(inspectClassLoadable("com.android.wm.shell.windowdecor.MultiDisplayTaskMover"));
        sb.append(inspectClassLoadable("com.android.wm.shell.desktopmode.DesktopTasksController"));
        sb.append(inspectClassLoadable("com.android.wm.shell.desks.RootTaskDesksOrganizer"));
        return sb.toString();
    }

    private static String inspectMethods(String className, String... keywords) {
        try {
            Class<?> cls = Class.forName(className, false, NativeTaskTransfer.class.getClassLoader());
            List<String> hits = new ArrayList<>();
            for (Method m : cls.getDeclaredMethods()) {
                String lower = m.getName().toLowerCase(Locale.ROOT);
                for (String kw : keywords) {
                    if (lower.contains(kw.toLowerCase(Locale.ROOT))) {
                        hits.add("    * " + SamsungDragApiProbe.formatSignature(m));
                        break;
                    }
                }
            }
            return "- " + className + " => IN_BOOTCLASSPATH matches=" + hits.size() + "\n"
                    + (hits.isEmpty() ? "    (no matching methods)\n" : String.join("\n", hits) + "\n");
        } catch (Throwable ex) {
            return "- " + className + " => NOT_LOADABLE (" + ex.getClass().getSimpleName() + ")\n";
        }
    }

    private static String inspectClassLoadable(String className) {
        try {
            Class.forName(className, false, NativeTaskTransfer.class.getClassLoader());
            return "- " + className + " => IN_BOOTCLASSPATH\n";
        } catch (Throwable ignored) {
            return "- " + className + " => SYSTEMUI_ONLY (not loadable from UID 2000)\n";
        }
    }

    /** Executes one task transfer and strictly verifies same taskId, target displayId, mode, and bounds. */
    static TransferOutcome executeTransfer(
            int taskId,
            int targetDisplayId,
            String methodKey,
            DisplayTopologyRegistry topology,
            EdgeSnapDiagnostics diagnostics,
            EdgeSnapRecoveryStateMachine fsm,
            boolean isManualTest
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.8 — ")
                .append(isManualTest ? "Manual Task Transfer Test" : "Automatic Exact Task Transfer")
                .append('\n');
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("methodRequested=").append(methodKey)
                .append(" taskId=").append(taskId)
                .append(" targetDisplayId=").append(targetDisplayId)
                .append(" topologyGeneration=").append(topology != null ? topology.generation() : 0L).append('\n');

        // Strict prohibition: never auto-run relative moveToNextDisplay!
        if (!isManualTest && METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT.equals(methodKey)) {
            String msg = "moveToNextDisplay is relative and forbidden for automatic exact transfer";
            sb.append("VERDICT=EXACT_TARGET_TRANSFER_UNSUPPORTED (").append(msg).append(")\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED,
                    methodKey, taskId, -1, targetDisplayId, -1, "unknown", "unknown", 0L, 0L,
                    "UNKNOWN", "UNKNOWN", msg, sb.toString());
        }

        if (topology != null && !topology.isDesktopTransferTargetEligible(targetDisplayId)) {
            String msg = "targetDisplayId " + targetDisplayId + " is not desktop-transfer eligible (e.g. d0 phone/virtual/private)";
            sb.append("VERDICT=EXACT_TARGET_TRANSFER_UNSUPPORTED (").append(msg).append(")\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED,
                    methodKey, taskId, -1, targetDisplayId, -1, "unknown", "unknown", 0L, 0L,
                    "UNKNOWN", "UNKNOWN", msg, sb.toString());
        }

        ActiveTask before = findTaskById(taskId);
        if (before == null) {
            sb.append("BEFORE=NOT_FOUND\nVERDICT=TASK_VANISHED (taskId not running)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.TASK_VANISHED,
                    methodKey, taskId, -1, targetDisplayId, -1, "unknown", "unknown", 0L, 0L,
                    "UNKNOWN", "UNKNOWN", "task_not_running", sb.toString());
        }
        sb.append("BEFORE: ").append(before.summary()).append('\n');
        if (before.isDeskOrMultiWindowContainer()) {
            sb.append("VERDICT=EXACT_TARGET_TRANSFER_UNSUPPORTED (refusing to move desk/minimized desk/container)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED,
                    methodKey, taskId, before.displayId(), targetDisplayId, before.displayId(),
                    before.windowingMode(), before.windowingMode(), 0L, 0L,
                    before.bounds(), before.bounds(), "container_blocked", sb.toString());
        }
        if (before.displayId() == targetDisplayId) {
            sb.append("VERDICT=MOVED_TO_TARGET (already on target display)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET,
                    methodKey, taskId, before.displayId(), targetDisplayId, before.displayId(),
                    before.windowingMode(), before.windowingMode(), 0L, 0L,
                    before.bounds(), before.bounds(), "already_on_target", sb.toString());
        }

        long attemptMs = SystemClock.elapsedRealtime();
        if (diagnostics != null) {
            diagnostics.recordManualOrTransferEvent(isManualTest,
                    EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_ATTEMPT,
                    attemptMs, before.displayId(), targetDisplayId, taskId,
                    "method=" + methodKey + " beforeMode=" + before.windowingMode());
        }

        String[] execResult = executeTransferMethod(methodKey, taskId, targetDisplayId);
        long cmdDoneMs = SystemClock.elapsedRealtime();
        long cmdLatencyMs = Math.max(0L, cmdDoneMs - attemptMs);
        String actualMethodUsed = execResult[0];
        String execDetail = execResult[1];
        sb.append("EXEC [").append(actualMethodUsed).append("] cmdMs=").append(cmdLatencyMs)
                .append(": ").append(execDetail).append('\n');

        ActiveTask after = null;
        long verifiedAtMs = cmdDoneMs;
        if (!execDetail.startsWith("SKIPPED") && !execDetail.contains("METHOD_NOT_FOUND")) {
            for (int i = 0; i < 12; i++) {
                try { Thread.sleep(120L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
                after = findTaskById(taskId);
                verifiedAtMs = SystemClock.elapsedRealtime();
                if (after != null && after.displayId() != before.displayId()) break;
            }
        }
        long verifyLatencyMs = Math.max(0L, verifiedAtMs - attemptMs);
        int actualDisplayId = after != null ? after.displayId() : -1;
        String afterMode = after != null ? after.windowingMode() : "unknown";
        String afterBounds = after != null ? after.bounds() : "UNKNOWN";

        var verdict = classifyTransferVerdict(
                before.displayId(), targetDisplayId, before.windowingMode(),
                actualDisplayId, afterMode, after != null, execDetail);

        boolean exactMethod = METHOD_ATM_MOVE_TASK.equals(actualMethodUsed)
                || METHOD_WMSHELL_MOVE_TO_DISPLAY.equals(actualMethodUsed);
        if (after != null) sb.append("AFTER: ").append(after.summary()).append('\n');
        else sb.append("AFTER: NOT_FOUND\n");
        sb.append("COMMAND_LATENCY_MS=").append(cmdLatencyMs)
                .append(" VERIFY_LATENCY_MS=").append(verifyLatencyMs).append('\n');
        sb.append("VERDICT=").append(verdict.name()).append('\n');

        if (verdict == EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET) {
            if (exactMethod) {
                exactTransferSupportStatus = "SUPPORTED";
                if (isManualTest && fsm != null) {
                    fsm.markExactRouteVerified(before.displayId(), targetDisplayId, actualMethodUsed);
                    sb.append("EXACT_ROUTE_VERIFIED=d").append(before.displayId())
                            .append("->d").append(targetDisplayId).append(" via ").append(actualMethodUsed).append('\n');
                }
            }
            if (topology != null) {
                topology.recordRouteResult(before.displayId(), targetDisplayId, actualMethodUsed,
                        exactMethod, true, verdict.name(), verifyLatencyMs);
            }
            if (diagnostics != null) {
                diagnostics.recordManualOrTransferEvent(isManualTest,
                        EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED,
                        verifiedAtMs, before.displayId(), targetDisplayId, taskId,
                        "verified_by_dumpsys method=" + actualMethodUsed + " verifyMs=" + verifyLatencyMs);
            }
        } else if (verdict == EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY) {
            if (topology != null) {
                topology.invalidateDirection(before.displayId(), targetDisplayId,
                        "WRONG_DISPLAY_d" + actualDisplayId);
            }
            if (fsm != null) {
                fsm.invalidateRoute(before.displayId(), targetDisplayId);
            }
            sb.append("SAFETY_INVALIDATED=direction d").append(before.displayId())
                    .append("->d").append(targetDisplayId)
                    .append(" disabled after landing on d").append(actualDisplayId).append('\n');
        } else if (verdict == EdgeSnapRecoveryStateMachine.TransferVerdict.EXACT_TARGET_TRANSFER_UNSUPPORTED
                && exactMethod && "UNKNOWN".equals(exactTransferSupportStatus)) {
            exactTransferSupportStatus = "EXACT_TARGET_TRANSFER_UNSUPPORTED";
        }

        if (diagnostics != null) {
            diagnostics.recordManualOrTransferEvent(isManualTest,
                    EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_RESULT,
                    verifiedAtMs, before.displayId(), targetDisplayId, taskId,
                    "method=" + actualMethodUsed + " verdict=" + verdict.name()
                            + " actualDisplay=" + actualDisplayId + " cmdMs=" + cmdLatencyMs
                            + " verifyMs=" + verifyLatencyMs);
            if (isManualTest) {
                diagnostics.recordManualTransferSummary(
                        "taskId=" + taskId + " d" + before.displayId() + "->d" + targetDisplayId
                                + " actual=d" + actualDisplayId + " mode=" + before.windowingMode() + "->" + afterMode
                                + " method=" + actualMethodUsed + " verdict=" + verdict.name()
                                + " cmdMs=" + cmdLatencyMs + " verifyMs=" + verifyLatencyMs);
            }
        }
        return new TransferOutcome(
                verdict, actualMethodUsed, taskId, before.displayId(), targetDisplayId,
                actualDisplayId, before.windowingMode(), afterMode, cmdLatencyMs, verifyLatencyMs,
                before.bounds(), afterBounds, execDetail, sb.toString());
    }

    private static String[] executeTransferMethod(String methodKey, int taskId, int targetDisplayId) {
        return switch (methodKey) {
            case METHOD_ATM_MOVE_TASK ->
                    new String[]{METHOD_ATM_MOVE_TASK, invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId)};
            case METHOD_WMSHELL_MOVE_TO_DISPLAY ->
                    new String[]{METHOD_WMSHELL_MOVE_TO_DISPLAY, runWmshellMoveToDisplay(taskId, targetDisplayId)};
            case METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT -> {
                CommandResult r = runShell(5,
                        "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell",
                        "desktopmode", "moveToNextDisplay", Integer.toString(taskId));
                yield new String[]{METHOD_WMSHELL_MOVE_TO_NEXT_COMPAT,
                        "wmshell.moveToNextDisplay(COMPAT_ONLY) exit=" + r.exitCode()
                                + (r.error().isEmpty() ? "" : " error=" + r.error())
                                + " out=" + compactOneLine(r.output(), 220)};
            }
            case METHOD_EXACT_AUTO -> {
                String r1 = invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId);
                if (r1.startsWith("OK")) yield new String[]{METHOD_ATM_MOVE_TASK, r1};
                String r2 = runWmshellMoveToDisplay(taskId, targetDisplayId);
                if (!r2.startsWith("SKIPPED")) yield new String[]{METHOD_WMSHELL_MOVE_TO_DISPLAY, r2};
                // DEV8 strict rule: NEVER fall back to relative moveToNextDisplay!
                yield new String[]{METHOD_EXACT_AUTO,
                        "EXACT_TARGET_TRANSFER_UNSUPPORTED (" + r1 + " || " + r2 + ")"};
            }
            default -> new String[]{methodKey, "EXACT_TARGET_TRANSFER_UNSUPPORTED:" + methodKey};
        };
    }

    private static String runWmshellMoveToDisplay(int taskId, int targetDisplayId) {
        CommandResult help = runShell(4,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "desktopmode", "help");
        if (!help.output().toLowerCase(Locale.ROOT).contains("movetodisplay")) {
            return "SKIPPED (WMShell desktopmode help does not advertise moveToDisplay)";
        }
        CommandResult r = runShell(5,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell",
                "desktopmode", "moveToDisplay", Integer.toString(taskId), Integer.toString(targetDisplayId));
        return "wmshell.moveToDisplay exit=" + r.exitCode()
                + (r.error().isEmpty() ? "" : " error=" + r.error())
                + " out=" + compactOneLine(r.output(), 220);
    }

    private static String invokeAtmIntInt(String methodName, int taskId, int targetDisplayId) {
        try {
            Object atmProxy = getAtmProxy();
            if (atmProxy == null) return methodName + ": SERVICE_NULL";
            Method m;
            try {
                m = atmProxy.getClass().getMethod(methodName, int.class, int.class);
            } catch (NoSuchMethodException missing) {
                return methodName + ": METHOD_NOT_FOUND(int,int)";
            }
            Object ret = m.invoke(atmProxy, taskId, targetDisplayId);
            return "OK " + methodName + "(" + taskId + "," + targetDisplayId + ") ret=" + ret;
        } catch (Throwable ex) {
            Throwable cause = ex.getCause() != null ? ex.getCause() : ex;
            return "FAIL " + methodName + ": " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : ": " + compactOneLine(cause.getMessage(), 180));
        }
    }

    private static Object getAtmProxy() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager", false, NativeTaskTransfer.class.getClassLoader());
        IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "activity_task");
        if (binder == null) return null;
        Class<?> atmClass = Class.forName("android.app.IActivityTaskManager", false, NativeTaskTransfer.class.getClassLoader());
        Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub", false, atmClass.getClassLoader());
        return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
    }

    private static CommandResult runShell(int timeoutSec, String... args) {
        java.lang.Process p = null;
        try {
            List<String> argv = new ArrayList<>();
            argv.add("/system/bin/timeout");
            argv.add("-k");
            argv.add("2");
            argv.add(Integer.toString(timeoutSec));
            for (String a : args) argv.add(a);
            p = new ProcessBuilder(argv).redirectErrorStream(true).start();
            StringBuilder out = new StringBuilder();
            try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (out.length() > 350_000) break;
                    out.append(line).append('\n');
                }
            }
            return new CommandResult(p.waitFor(), out.toString(), "");
        } catch (Throwable ex) {
            return new CommandResult(-1, "", ex.getClass().getSimpleName()
                    + (ex.getMessage() == null ? "" : ": " + ex.getMessage()));
        } finally {
            if (p != null) {
                p.destroy();
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    private static String filterNonBlank(String text, int maxLines) {
        if (text == null || text.isBlank()) return "(empty)";
        List<String> kept = new ArrayList<>();
        for (String line : text.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            kept.add(t.length() > 220 ? t.substring(0, 220) + "…" : t);
            if (kept.size() >= maxLines) break;
        }
        return kept.isEmpty() ? "(empty)" : String.join("\n", kept);
    }

    private static String filterPattern(String text, Pattern pattern, int maxLines) {
        if (text == null || text.isBlank()) return "(empty)";
        List<String> kept = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (pattern.matcher(line).find()) {
                kept.add(compactOneLine(line, 220));
                if (kept.size() >= maxLines) break;
            }
        }
        return kept.isEmpty() ? "(no matching lines)" : String.join("\n", kept);
    }

    private static String truncate(String s, int maxChars) {
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "\n… (truncated)";
    }

    private static String compactOneLine(String s, int maxChars) {
        if (s == null) return "";
        String single = s.replace('\r', ' ').replace('\n', ' ').trim();
        return single.length() <= maxChars ? single : single.substring(0, maxChars) + "…";
    }

    private static int safeParseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static String readOneUiPlatform() {
        try {
            return Integer.toString(Build.VERSION.class.getField("SEM_PLATFORM_INT").getInt(null));
        } catch (Throwable ignored) {
            return "unknown";
        }
    }
}
