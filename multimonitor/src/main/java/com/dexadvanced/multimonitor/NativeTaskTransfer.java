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
 * Manual, exact-taskId / exact-displayId native task transfer probe and verifier for DEV6.
 *
 * <p>Safety invariants:
 * <ul>
 *   <li>Never defaults to {@code moveToNextDisplay}.</li>
 *   <li>Refuses to transfer root desks or containers with multiple child tasks.</li>
 *   <li>Never closes apps or launches new instances.</li>
 *   <li>Always verifies the SAME {@code taskId} before and after transfer; exit code 0 alone
 *       is never treated as success.</li>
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
    private static final Pattern CHILD_COUNT_PATTERN = Pattern.compile("numActivities=(\\d+)");
    private static final Pattern ROOT_TASK_ID_PATTERN = Pattern.compile("rootTaskId=(\\d+)");
    private static final Pattern IS_LEAF_PATTERN = Pattern.compile("isLeafTask=(true|false)");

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
        String label() {
            String shortComp = component;
            int slash = shortComp.indexOf('/');
            if (slash > 0) {
                shortComp = shortComp.substring(0, slash);
            }
            if (shortComp.length() > 30) {
                shortComp = "…" + shortComp.substring(shortComp.length() - 29);
            }
            return "#" + taskId + " " + shortComp + " (d" + displayId + " " + windowingMode + ")";
        }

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

    record CommandResult(int exitCode, String output, String error) {
        boolean ok() {
            return exitCode == 0 && error.isEmpty();
        }
    }

    private NativeTaskTransfer() {}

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
                hasDeskHint = rest.toLowerCase(Locale.ROOT).contains("desk")
                        || rest.toLowerCase(Locale.ROOT).contains("stage");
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
            if (line.toLowerCase(Locale.ROOT).contains("isdeskroot=true")
                    || line.toLowerCase(Locale.ROOT).contains("haschildtasks=true")) {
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
        // Skip system/launcher root home containers that lack a real app activity.
        if (component.contains("Launcher") && "home".equals(lowerType)) return;
        ActiveTask existing = out.get(taskId);
        // Prefer richer entry with known bounds/component.
        if (existing != null && !existing.bounds().equals("unknown") && bounds.equals("unknown")) {
            return;
        }
        out.put(taskId, new ActiveTask(
                taskId, displayId, rootTaskId,
                component.isEmpty() ? "(container)" : component,
                type, mode, bounds, numActivities, isDeskOrContainer));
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
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.6 — Native Task Transfer Capability Probe\n");
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("device=").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" android=").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(" oneUiPlatform=").append(readOneUiPlatform())
                .append(" shizukuUid=").append(Process.myUid()).append("\n\n");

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
        sb.append(truncate(filterNonBlank(desktopHelpText, 90), 5_000)).append('\n');
        sb.append("hasMoveToDisplay=")
                .append(desktopHelpText.toLowerCase(Locale.ROOT).contains("movetodisplay")).append('\n');
        sb.append("hasMoveToNextDisplay=")
                .append(desktopHelpText.toLowerCase(Locale.ROOT).contains("movetonextdisplay")).append("\n\n");

        sb.append("=== 3. IActivityTaskManager transfer methods (reflection, NOT invoked) ===\n");
        sb.append(probeAtmTransferMethods()).append('\n');

        sb.append("=== 4. IWindowOrganizerController & WindowContainerTransaction.reparent (reflection, NOT invoked) ===\n");
        sb.append(probeWocMethods()).append('\n');

        sb.append("=== NOTE ===\n");
        sb.append("Method/command existence does NOT prove UID 2000 permission or single-task safety.\n");
        sb.append("Use the manual 'Test Native Transfer' button to verify the same taskId moves to the target displayId.\n");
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
                        || n.contains("rootTask".toLowerCase(Locale.ROOT))) {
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

    /** Executes one manual native task transfer test and verifies the SAME taskId before & after. */
    static String testTransfer(
            int taskId,
            int targetDisplayId,
            String methodKey,
            List<MiracastPlatform.Screen> screens,
            EdgeSnapDiagnostics diagnostics
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("DexAdvanced MultiMonitor 1.2.1-dev.6 — Manual Native Task Transfer Test\n");
        sb.append("timestamp=").append(Instant.now()).append('\n');
        sb.append("method=").append(methodKey)
                .append(" taskId=").append(taskId)
                .append(" targetDisplayId=").append(targetDisplayId).append('\n');

        boolean targetActive = false;
        if (screens != null) {
            for (var s : screens) {
                if (s.id() == targetDisplayId
                        && s.state() == Display.STATE_ON
                        && s.type() != MiracastPlatform.TYPE_VIRTUAL
                        && (s.flags() & Display.FLAG_PRIVATE) == 0) {
                    targetActive = true;
                    break;
                }
            }
        }
        if (!targetActive) {
            sb.append("verdict=BLOCKED (targetDisplayId ").append(targetDisplayId).append(" is not an active non-virtual display)\n");
            return sb.toString();
        }

        ActiveTask before = findTaskById(taskId);
        if (before == null) {
            sb.append("BEFORE=NOT_FOUND\nverdict=FAILED (taskId not found in dumpsys activity activities)\n");
            return sb.toString();
        }
        sb.append("BEFORE: ").append(before.summary()).append('\n');
        if (before.isDeskOrMultiWindowContainer()) {
            sb.append("verdict=BLOCKED (refusing to move a root desk or multi-window container)\n");
            return sb.toString();
        }
        if (before.displayId() == targetDisplayId) {
            sb.append("verdict=SKIPPED (task is already on target display)\n");
            return sb.toString();
        }

        long attemptMs = SystemClock.elapsedRealtime();
        if (diagnostics != null) {
            diagnostics.record(EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_ATTEMPT, attemptMs, attemptMs,
                    before.displayId(), targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId,
                    "method=" + methodKey);
        }

        String execDetail = executeTransferMethod(methodKey, taskId, targetDisplayId);
        sb.append("EXEC: ").append(execDetail).append('\n');

        ActiveTask after = null;
        long verifiedAtMs = attemptMs;
        for (int i = 0; i < 10; i++) {
            try { Thread.sleep(120L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); break; }
            after = findTaskById(taskId);
            verifiedAtMs = SystemClock.elapsedRealtime();
            if (after != null && after.displayId() == targetDisplayId) break;
        }

        String verdict;
        if (after == null) {
            verdict = "UNKNOWN (taskId disappeared or could not be re-read after transfer)";
        } else {
            sb.append("AFTER: ").append(after.summary()).append('\n');
            if (after.taskId() == taskId && after.displayId() == targetDisplayId) {
                verdict = "VERIFIED_MOVED (same taskId confirmed on targetDisplayId=" + targetDisplayId
                        + " in " + Math.max(0L, verifiedAtMs - attemptMs) + "ms)";
                if (diagnostics != null) {
                    diagnostics.record(EdgeSnapDiagnostics.EventType.TASK_DISPLAY_CHANGED, verifiedAtMs, verifiedAtMs,
                            before.displayId(), targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId,
                            "verified_by_dumpsys method=" + methodKey);
                }
            } else {
                verdict = "NOT_MOVED (taskId=" + taskId + " remained on displayId=" + after.displayId() + ")";
            }
        }
        sb.append("VERDICT: ").append(verdict).append('\n');
        sb.append("NOTE: Automatic Edge Snap Recovery is NOT enabled in DEV6 until this manual transfer is verified on real hardware.\n");
        if (diagnostics != null) {
            diagnostics.record(EdgeSnapDiagnostics.EventType.NATIVE_TRANSFER_RESULT, verifiedAtMs, verifiedAtMs,
                    before.displayId(), targetDisplayId, Float.NaN, Float.NaN, Float.NaN, Float.NaN, taskId,
                    verdict);
        }
        return sb.toString();
    }

    private static String executeTransferMethod(String methodKey, int taskId, int targetDisplayId) {
        return switch (methodKey) {
            case METHOD_ATM_MOVE_TASK -> invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId);
            case METHOD_ATM_MOVE_ROOT_TASK -> invokeAtmIntInt("moveRootTaskToDisplay", taskId, targetDisplayId);
            case METHOD_WMSHELL_MOVE_TO_DISPLAY -> runWmshellMoveToDisplay(taskId, targetDisplayId);
            case METHOD_WMSHELL_MOVE_TO_NEXT -> {
                CommandResult r = runShell(5,
                        "/system/bin/dumpsys", "activity", "service", "SystemUIService", "WMShell",
                        "desktopmode", "moveToNextDisplay", Integer.toString(taskId));
                yield "wmshell.moveToNextDisplay exit=" + r.exitCode()
                        + (r.error().isEmpty() ? "" : " error=" + r.error())
                        + " out=" + compactOneLine(r.output(), 220);
            }
            case METHOD_AUTO_EXACT -> {
                String r1 = invokeAtmIntInt("moveTaskToDisplay", taskId, targetDisplayId);
                if (r1.startsWith("OK")) yield r1;
                String r2 = runWmshellMoveToDisplay(taskId, targetDisplayId);
                yield r1 + " || fallback: " + r2;
            }
            default -> "UNSUPPORTED_METHOD:" + methodKey;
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
