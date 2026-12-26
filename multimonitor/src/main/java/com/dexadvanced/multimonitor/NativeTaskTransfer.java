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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DEV7 Native Task Transfer Engine (independent of DEV2 Virtual Mouse Reset).
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>No hardcoded display IDs (113/114); all routing comes from live display topology.</li>
 *   <li>Never defaults blindly to {@code moveToNextDisplay}; only uses it automatically when
 *       the predicted next eligible desktop display matches the intended target display.</li>
 *   <li>Refuses to move root desks or multi-window containers.</li>
 *   <li>Never closes apps or launches new instances.</li>
 *   <li>Never treats exit code 0 as success; always verifies the SAME {@code taskId} moved.</li>
 *   <li>Never simulates {@code ACTION_UP}, {@code ACTION_DOWN}, {@code BTN_LEFT}, or clicks.</li>
 * </ul>
 */
final class NativeTaskTransfer {
    static final String METHOD_AUTO_EXACT = "auto_exact";
    static final String METHOD_ATM_MOVE_TASK = "atm_move_task";
    static final String METHOD_ATM_MOVE_ROOT_TASK = "atm_move_root_task";
    static final String METHOD_WMSHELL_MOVE_TO_DISPLAY = "wmshell_move_to_display";
    static final String METHOD_WMSHELL_MOVE_TO_NEXT = "wmshell_move_to_next";

    static final String[] ALL_METHODS = {
            METHOD_AUTO_EXACT,
            METHOD_ATM_MOVE_TASK,
            METHOD_ATM_MOVE_ROOT_TASK,
            METHOD_WMSHELL_MOVE_TO_DISPLAY,
            METHOD_WMSHELL_MOVE_TO_NEXT,
    };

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

    private static volatile String lastKnownSupportStatus = "UNKNOWN";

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
            long latencyMs,
            String beforeBounds,
            String afterBounds,
            String execDetail,
            String report
    ) {}

    private NativeTaskTransfer() {}

    static String supportStatus() {
        return lastKnownSupportStatus;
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

        String[] lines = dumpsysOutput.split("\n");
        for (String raw : lines) {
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
                hasDeskHint = lowerRest.contains("desk") || lowerRest.contains("stage");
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
            if (lowerLine.contains("isdeskroot=true") || lowerLine.contains("haschildtasks=true")) {
                hasDeskHint = true;
            }
        }
        flushTask(byId, taskId, currentDisplay, rootTaskId, component, type, mode, bounds,
                numActivities, hasDeskHint || (seenLeafFlag && !leafTaskFlag));
        return new ArrayList<>(byId.values());
    }

    private static void flushTask(
            Map<Integer, ActiveTask> out,
            int taskId,
            int displayId,
            int rootTaskId,
            String component,
            String type,
            String mode,
            String bounds,
            int numActivities,
            boolean isDeskOrContainer
    ) {
        if (taskId <= 0 || displayId < Display.DEFAULT_DISPLAY) return;
        String lowerType = type.toLowerCase(Locale.ROOT);
        if ("home".equals(lowerType) || "recents".equals(lowerType) || "dream".equals(lowerType)) return;
        if (component.isEmpty() && !isDeskOrContainer) return;
        if (component.contains("Launcher") && "home".equals(lowerType)) return;
        ActiveTask existing = out.get(taskId);
        if (existing != null && !existing.bounds().equals("unknown") && bounds.equals("unknown")) {
            return;
        }
        out.put(taskId, new ActiveTask(
                taskId, displayId, rootTaskId,
                component.isEmpty() ? "(container)" : component,
                type, mode, bounds, numActivities, isDeskOrContainer));
    }

    /**
     * Dynamically predicts which display {@code WMShell desktopmode moveToNextDisplay} targets
     * among active non-virtual, non-private external desktop displays (never hardcodes IDs).
     */
    static int resolvePredictedNextDisplayId(int currentDisplayId, List<MiracastPlatform.Screen> screens) {
        if (screens == null || screens.isEmpty()) return -1;
        List<MiracastPlatform.Screen> desktop = new ArrayList<>();
        for (var s : screens) {
            if (s != null
                    && s.id() > Display.DEFAULT_DISPLAY
                    && s.state() == Display.STATE_ON
                    && s.type() != MiracastPlatform.TYPE_VIRTUAL
                    && (s.flags() & Display.FLAG_PRIVATE) == 0) {
                desktop.add(s);
            }
        }
        if (desktop.size() < 2) return -1;
        desktop.sort(Comparator.comparingInt(MiracastPlatform.Screen::id));
        for (int i = 0; i < desktop.size(); i++) {
            if (desktop.get(i).id() == currentDisplayId) {
                return desktop.get((i + 1) % desktop.size()).id();
            }
        }
        return -1;
    }

    /**
     * Computes restored freeform bounds when moving a window from source to target display,
     * scaling by DPI ratio and clamping to the target display size so windows do not jump off-screen.
     */
    static String computeRestoredBounds(
            String originalBounds,
            int srcWidth, int srcHeight, int srcDpi,
            int dstWidth, int dstHeight, int dstDpi
    ) {
        if (originalBounds == null || originalBounds.isBlank() || dstWidth <= 0 || dstHeight <= 0) {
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
        if (origW <= 0 || origH <= 0) return "UNKNOWN";

        float scale = (srcDpi > 0 && dstDpi > 0) ? ((float) dstDpi / (float) srcDpi) : 1f;
        int targetW = Math.min(dstWidth, Math.max(200, Math.round(origW * scale)));
        int targetH = Math.min(dstHeight, Math.max(150, Math.round(origH * scale)));
        float xRatio = srcWidth > 0 ? Math.max(0f, Math.min(1f, (float) l / (float) srcWidth)) : 0f;
        float yRatio = srcHeight > 0 ? Math.max(0f, Math.min(1f, (float) t / (float) srcHeight)) : 0f;
        int newL = Math.max(0, Math.min(dstWidth - targetW, Math.round(xRatio * dstWidth)));
        int newT = Math.max(0, Math.min(dstHeight - targetH, Math.round(yRatio * dstHeight)));
        return "Rect(" + newL + "," + newT + "-" + (newL + targetW) + "," + (newT + targetH) + ")";
    }

    /** Pure-Java strict verdict classification — never trusts exit code 0 alone. */
    static EdgeSnapRecoveryStateMachine.TransferVerdict classifyTransferVerdict(
            int beforeDisplayId,
            int targetDisplayId,
            int afterDisplayId,
            boolean afterFound,
            String execDetail
    ) {
        String lower = execDetail == null ? "" : execDetail.toLowerCase(Locale.ROOT);
        if (lower.contains("securityexception") || lower.contains("permission denial")
                || lower.contains("requires permission") || lower.contains("permission_denied")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.PERMISSION_DENIED;
        }
        if (lower.contains("method_not_found") || lower.contains("does not advertise")
                || lower.contains("unknown command") || lower.contains("unsupported_method")
                || lower.startsWith("skipped")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.UNSUPPORTED;
        }
        if (afterFound) {
            if (afterDisplayId == targetDisplayId) {
                return EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET;
            }
            if (afterDisplayId >= Display.DEFAULT_DISPLAY && afterDisplayId != beforeDisplayId) {
                return EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_WRONG_DISPLAY;
            }
            if (afterDisplayId == beforeDisplayId) {
                return EdgeSnapRecoveryStateMachine.TransferVerdict.NOT_MOVED;
            }
        }
        if (lower.startsWith("fail") || lower.contains("error=")) {
            return EdgeSnapRecoveryStateMachine.TransferVerdict.FAILED;
        }
        return EdgeSnapRecoveryStateMachine.TransferVerdict.UNKNOWN;
    }

    static List<ActiveTask> listActiveTasks() {
        CommandResult res = runShell(5, "/system/bin/dumpsys", "activity", "activities");
        return parseActiveTasks(res.output());
    }

    static Bundle listActiveTasksBundle(List<MiracastPlatform.Screen> screens) {
        Bundle result = new Bundle();
        ArrayList<Bundle> taskBundles = new ArrayList<>();
        for (ActiveTask t : listActiveTasks()) {
            taskBundles.add(t.toBundle());
        }
        ArrayList<Bundle> displayBundles = new ArrayList<>();
        if (screens != null) {
            for (var s : screens) {
                if (s.state() != Display.STATE_ON
                        || s.type() == MiracastPlatform.TYPE_VIRTUAL
                        || (s.flags() & Display.FLAG_PRIVATE) != 0) continue;
                Bundle d = new Bundle();
                d.putInt("id", s.id());
                d.putString("name", s.name());
                d.putInt("width", s.width());
                d.putInt("height", s.height());
                d.putInt("dpi", s.dpi());
                String kind = s.id() == Display.DEFAULT_DISPLAY ? "phone"
                        : s.type() == MiracastPlatform.TYPE_WIRED ? "wired"
                        : s.type() == MiracastPlatform.TYPE_WIFI ? "wifi" : "other";
                d.putString("kind", kind);
                displayBundles.add(d);
            }
        }
        result.putParcelableArrayList("tasks", taskBundles);
        result.putParcelableArrayList("displays", displayBundles);
        result.putLong("refreshedAtMs", System.currentTimeMillis());
        return result;
    }

    static ActiveTask findTaskById(int taskId) {
        for (ActiveTask t : listActiveTasks()) {
            if (t.taskId() == taskId) return t;
        }
        return null;
    }

    /** Strictly read-only probe of WMShell desktopmode commands and ATMS/WOC transfer APIs. */
    static String probeCapabilities() {
        StringBuilder sb = new StringBuilder();
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.7 — Native Task Transfer Capability Probe\n");
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(" oneUiPlatform=").append(readOneUiPlatform())
                .append(" shizukuUid=").append(Process.myUid()).append('\n');
        sb.append("continuousDragSupported=FALSE (no verified UID 2000 drag-ownership continuation API)\n\n");

        sb.append("=== 1. WMShell help ===\n");
        CommandResult shellHelp = runShell(4,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "help");
        sb.append("exit=").append(shellHelp.exitCode())
                .append(shellHelp.error().isEmpty() ? "" : " error=" + shellHelp.error()).append('\n');
        sb.append(truncate(filterNonBlank(shellHelp.output(), 90), 5_000)).append("\n\n");

        sb.append("=== 2. WMShell desktopmode help ===\n");
        CommandResult desktopHelp = runShell(4,
                "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell", "desktopmode", "help");
        sb.append("exit=").append(desktopHelp.exitCode())
                .append(desktopHelp.error().isEmpty() ? "" : " error=" + desktopHelp.error()).append('\n');
        String desktopHelpText = desktopHelp.output();
        String lowerHelp = desktopHelpText.toLowerCase(Locale.ROOT);
        boolean hasMoveToDisplay = lowerHelp.contains("movetodisplay");
        boolean hasMoveToNext = lowerHelp.contains("movetonextdisplay");
        sb.append(truncate(filterNonBlank(desktopHelpText, 90), 5_000)).append('\n');
        sb.append("hasMoveToDisplay=").append(hasMoveToDisplay).append('\n');
        sb.append("hasMoveToNextDisplay=").append(hasMoveToNext).append("\n\n");

        if (hasMoveToDisplay || hasMoveToNext) {
            lastKnownSupportStatus = "SUPPORTED";
        } else {
            lastKnownSupportStatus = "UNSUPPORTED";
        }

        sb.append("=== 3. IActivityTaskManager transfer methods (reflection, NOT invoked) ===\n");
        sb.append(probeAtmTransferMethods()).append('\n');

        sb.append("=== 4. IWindowOrganizerController & WindowContainerTransaction.reparent (reflection, NOT invoked) ===\n");
        sb.append(probeWocMethods()).append('\n');

        sb.append("=== NOTE ===\n");
        sb.append("Method/command existence does NOT prove UID 2000 permission or single-task safety.\n");
        sb.append("Automatic Edge Snap Recovery only unlocks routes verified via manual 'Test Native Transfer'.\n");
        return sb.toString();
    }

    private static String probeAtmTransferMethods() {
        try {
            Object atmProxy = getAtmProxy();
            if (atmProxy == null) return "activity_task=SERVICE_NULL\n";
            Class<?> atmClass = Class.forName("android.app.IActivityTaskManager", false, NativeTaskTransfer.class.getClassLoader());
            List<String> hits = new ArrayList<>();
            for (Method m : atmClass.getDeclaredMethods()) {
                String n = m.getName().toLowerCase(Locale.ROOT);
                if (n.contains("movetask") || n.contains("moveroot") || n.contains("reparent")
                        || n.contains("display") || n.contains("organizer") || n.contains("gettasks")
                        || n.contains("roottask")) {
                    hits.add("  - " + SamsungDragApiProbe.formatSignature(m));
                }
            }
            return "atmProxy=" + atmProxy.getClass().getName() + " matches=" + hits.size() + "\n"
                    + (hits.isEmpty() ? "  (none)\n" : String.join("\n", hits) + "\n");
        } catch (Throwable ex) {
            return "error=" + ex.getClass().getSimpleName() + ": " + ex.getMessage() + "\n";
        }
    }

    private static String probeWocMethods() {
        StringBuilder sb = new StringBuilder();
        try {
            Object atmProxy = getAtmProxy();
            if (atmProxy != null) {
                try {
                    Method getter = atmProxy.getClass().getMethod("getWindowOrganizerController");
                    Object woc = getter.invoke(atmProxy);
                    sb.append("ATM.getWindowOrganizerController() => ")
                            .append(woc != null ? woc.getClass().getName() : "null").append('\n');
                } catch (Throwable ex) {
                    sb.append("ATM.getWindowOrganizerController() error => ")
                            .append(ex.getClass().getSimpleName()).append(": ").append(ex.getMessage()).append('\n');
                }
            }
            Class<?> wocClass = Class.forName("android.window.IWindowOrganizerController", false, NativeTaskTransfer.class.getClassLoader());
            for (Method m : wocClass.getDeclaredMethods()) {
                sb.append("  - ").append(SamsungDragApiProbe.formatSignature(m)).append('\n');
            }
        } catch (Throwable ex) {
            sb.append("IWindowOrganizerController error => ").append(ex.getClass().getSimpleName()).append(": ").append(ex.getMessage()).append('\n');
        }
        try {
            Class<?> wctClass = Class.forName("android.window.WindowContainerTransaction", false, NativeTaskTransfer.class.getClassLoader());
            sb.append("WindowContainerTransaction reparent/move methods:\n");
            for (Method m : wctClass.getDeclaredMethods()) {
                String n = m.getName().toLowerCase(Locale.ROOT);
                if (n.contains("reparent") || n.contains("move") || n.contains("display")) {
                    sb.append("  - ").append(SamsungDragApiProbe.formatSignature(m)).append('\n');
                }
            }
        } catch (Throwable ex) {
            sb.append("WindowContainerTransaction error => ").append(ex.getClass().getSimpleName()).append(": ").append(ex.getMessage()).append('\n');
        }
        return sb.toString();
    }

    /** Executes a transfer (manual or verified auto-recovery) and strictly verifies the SAME taskId. */
    static TransferOutcome executeTransfer(
            int taskId,
            int targetDisplayId,
            String methodKey,
            List<MiracastPlatform.Screen> screens,
            EdgeSnapDiagnostics diagnostics,
            EdgeSnapRecoveryStateMachine fsm,
            boolean isManualTest
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.7 — ")
                .append(isManualTest ? "Manual Native Task Transfer Test" : "Automatic Edge Snap Recovery Transfer")
                .append('\n');
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("methodRequested=").append(methodKey)
                .append(" taskId=").append(taskId)
                .append(" targetDisplayId=").append(targetDisplayId).append('\n');

        MiracastPlatform.Screen targetScreen = findEligibleTarget(screens, targetDisplayId);
        if (targetScreen == null) {
            String msg = "targetDisplayId " + targetDisplayId + " is not an active non-virtual non-private display";
            sb.append("VERDICT=UNSUPPORTED (").append(msg).append(")\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.UNSUPPORTED,
                    methodKey, taskId, -1, targetDisplayId, -1, 0L, "UNKNOWN", "UNKNOWN", msg, sb.toString());
        }

        ActiveTask before = findTaskById(taskId);
        if (before == null) {
            sb.append("BEFORE=NOT_FOUND\nVERDICT=FAILED (taskId not found)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.FAILED,
                    methodKey, taskId, -1, targetDisplayId, -1, 0L, "UNKNOWN", "UNKNOWN", "task_not_found", sb.toString());
        }
        sb.append("BEFORE: ").append(before.summary()).append('\n');
        if (before.isDeskOrMultiWindowContainer()) {
            sb.append("VERDICT=UNSUPPORTED (refusing to move root desk or multi-window container)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.UNSUPPORTED,
                    methodKey, taskId, before.displayId(), targetDisplayId, before.displayId(), 0L,
                    before.bounds(), before.bounds(), "root_desk_blocked", sb.toString());
        }
        if (before.displayId() == targetDisplayId) {
            sb.append("VERDICT=MOVED_TO_TARGET (already on target display)\n");
            return new TransferOutcome(EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET,
                    methodKey, taskId, before.displayId(), targetDisplayId, before.displayId(), 0L,
                    before.bounds(), before.bounds(), "already_on_target", sb.toString());
        }

        MiracastPlatform.Screen srcScreen = findScreenById(screens, before.displayId());
        String predictedRestored = (srcScreen != null)
                ? computeRestoredBounds(before.bounds(), srcScreen.width(), srcScreen.height(), srcScreen.dpi(),
                targetScreen.width(), targetScreen.height(), targetScreen.dpi())
                : "UNKNOWN";
        int predictedNext = resolvePredictedNextDisplayId(before.displayId(), screens);
        sb.append("predictedNextDisplayId=").append(predictedNext >= 0 ? predictedNext : "UNKNOWN")
                .append(" restoredBoundsEstimate=").append(predictedRestored).append('\n');

        long attemptMs = SystemClock.elapsedRealtime();
        if (diagnostics != null) {
            diagnostics.recordManualOrTransferEvent(
                    isManualTest,
                    EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_ATTEMPT,
                    attemptMs, before.displayId(), targetDisplayId, taskId,
                    "method=" + methodKey + " predictedNext=" + predictedNext);
        }

        String[] execResult = executeTransferMethod(methodKey, taskId, targetDisplayId, predictedNext, !isManualTest);
        String actualMethodUsed = execResult[0];
        String execDetail = execResult[1];
        sb.append("EXEC [").append(actualMethodUsed).append("]: ").append(execDetail).append('\n');

        ActiveTask after = null;
        long verifiedAtMs = attemptMs;
        for (int i = 0; i < 10; i++) {
            try { Thread.sleep(120L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
            after = findTaskById(taskId);
            verifiedAtMs = SystemClock.elapsedRealtime();
            if (after != null && after.displayId() == targetDisplayId) break;
        }
        long latencyMs = Math.max(0L, verifiedAtMs - attemptMs);
        int actualDisplayId = after != null ? after.displayId() : -1;
        String afterBounds = after != null ? after.bounds() : "UNKNOWN";

        EdgeSnapRecoveryStateMachine.TransferVerdict verdict = classifyTransferVerdict(
                before.displayId(), targetDisplayId, after != null ? after.displayId() : -1, after != null, execDetail);

        if (after != null) {
            sb.append("AFTER: ").append(after.summary()).append('\n');
        } else {
            sb.append("AFTER: NOT_FOUND\n");
        }
        sb.append("LATENCY_MS=").append(latencyMs).append('\n');
        sb.append("VERDICT=").append(verdict.name()).append('\n');
        sb.append("CONTINUOUS_DRAG_SUPPORTED=FALSE (non-root Shizuku UID 2000 cannot transfer WM Shell drag ownership)\n");

        if (verdict == EdgeSnapRecoveryStateMachine.TransferVerdict.MOVED_TO_TARGET) {
            lastKnownSupportStatus = "SUPPORTED";
            if (isManualTest && fsm != null) {
                fsm.markRouteVerified(before.displayId(), targetDisplayId, actualMethodUsed);
                sb.append("ROUTE_UNLOCKED=d").append(before.displayId()).append("->d").append(targetDisplayId)
                        .append(" via ").append(actualMethodUsed).append('\n');
            }
            if (diagnostics != null) {
                diagnostics.recordManualOrTransferEvent(
                        isManualTest,
                        EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED,
                        verifiedAtMs, before.displayId(), targetDisplayId, taskId,
                        "verified_by_dumpsys method=" + actualMethodUsed + " latencyMs=" + latencyMs);
            }
        } else if (verdict == EdgeSnapRecoveryStateMachine.TransferVerdict.UNSUPPORTED
                && "UNKNOWN".equals(lastKnownSupportStatus)) {
            lastKnownSupportStatus = "UNSUPPORTED";
        }

        if (diagnostics != null) {
            diagnostics.recordManualOrTransferEvent(
                    isManualTest,
                    EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_RESULT,
                    verifiedAtMs, before.displayId(), targetDisplayId, taskId,
                    "method=" + actualMethodUsed + " verdict=" + verdict.name()
                            + " actualDisplay=" + actualDisplayId + " latencyMs=" + latencyMs);
            if (isManualTest) {
                diagnostics.recordManualTransferSummary(
                        "taskId=" + taskId + " d" + before.displayId() + "->d" + targetDisplayId
                                + " actual=d" + actualDisplayId + " method=" + actualMethodUsed
                                + " verdict=" + verdict.name() + " latencyMs=" + latencyMs);
            }
        }

        return new TransferOutcome(
                verdict, actualMethodUsed, taskId, before.displayId(), targetDisplayId,
                actualDisplayId, latencyMs, before.bounds(), afterBounds, execDetail, sb.toString());
    }

    private static String[] executeTransferMethod(
            String methodKey, int taskId, int targetDisplayId, int predictedNextDisplayId, boolean autoMode
    ) {
        return switch (methodKey) {
            case METHOD_ATM_MOVE_TASK -> new String[]{METHOD_ATM_MOVE_TASK, invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId)};
            case METHOD_ATM_MOVE_ROOT_TASK -> {
                // Only allowed for non-desk leaf task (caller already checked isDeskOrMultiWindowContainer).
                yield new String[]{METHOD_ATM_MOVE_ROOT_TASK, invokeAtmIntInt("moveRootTaskToDisplay", taskId, targetDisplayId)};
            }
            case METHOD_WMSHELL_MOVE_TO_DISPLAY -> new String[]{METHOD_WMSHELL_MOVE_TO_DISPLAY, runWmshellMoveToDisplay(taskId, targetDisplayId)};
            case METHOD_WMSHELL_MOVE_TO_NEXT -> {
                if (autoMode && predictedNextDisplayId != targetDisplayId) {
                    yield new String[]{METHOD_WMSHELL_MOVE_TO_NEXT,
                            "SKIPPED (predictedNext=" + predictedNextDisplayId + " != target=" + targetDisplayId + ")"};
                }
                CommandResult r = runShell(5,
                        "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell",
                        "desktopmode", "moveToNextDisplay", Integer.toString(taskId));
                yield new String[]{METHOD_WMSHELL_MOVE_TO_NEXT,
                        "wmshell.moveToNextDisplay exit=" + r.exitCode()
                                + (r.error().isEmpty() ? "" : " error=" + r.error())
                                + " out=" + compactOneLine(r.output(), 220)};
            }
            case METHOD_AUTO_EXACT -> {
                String r1 = invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId);
                if (r1.startsWith("OK")) yield new String[]{METHOD_ATM_MOVE_TASK, r1};
                String r2 = runWmshellMoveToDisplay(taskId, targetDisplayId);
                if (!r2.startsWith("SKIPPED")) yield new String[]{METHOD_WMSHELL_MOVE_TO_DISPLAY, r2};
                // Only fall back to moveToNextDisplay when dynamic topology confirms next == target!
                if (predictedNextDisplayId == targetDisplayId) {
                    CommandResult r3 = runShell(5,
                            "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell",
                            "desktopmode", "moveToNextDisplay", Integer.toString(taskId));
                    yield new String[]{METHOD_WMSHELL_MOVE_TO_NEXT,
                            "wmshell.moveToNextDisplay(verifiedNext) exit=" + r3.exitCode()
                                    + (r3.error().isEmpty() ? "" : " error=" + r3.error())
                                    + " out=" + compactOneLine(r3.output(), 220)};
                }
                yield new String[]{METHOD_AUTO_EXACT, r1 + " || " + r2
                        + " || moveToNextDisplay skipped (predictedNext=" + predictedNextDisplayId + " != target=" + targetDisplayId + ")"};
            }
            default -> new String[]{methodKey, "UNSUPPORTED_METHOD:" + methodKey};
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

    private static MiracastPlatform.Screen findEligibleTarget(List<MiracastPlatform.Screen> screens, int targetDisplayId) {
        if (screens == null) return null;
        for (var s : screens) {
            if (s != null && s.id() == targetDisplayId
                    && s.state() == Display.STATE_ON
                    && s.type() != MiracastPlatform.TYPE_VIRTUAL
                    && (s.flags() & Display.FLAG_PRIVATE) == 0) {
                return s;
            }
        }
        return null;
    }

    private static MiracastPlatform.Screen findScreenById(List<MiracastPlatform.Screen> screens, int displayId) {
        if (screens == null) return null;
        for (var s : screens) {
            if (s != null && s.id() == displayId) return s;
        }
        return null;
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
            int code = p.waitFor();
            return new CommandResult(code, out.toString(), "");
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
