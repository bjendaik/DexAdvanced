package com.nhb.sda;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automatic DeX Session Recovery monitor (DEV 3 experimental).
 *
 * Detects the Samsung One UI 9 wired-DeX black-screen workspace loss that can occur after
 * disconnecting a concurrent wireless DeX display (Desk root task replaced/empty,
 * SecondaryLauncher gone, tasks evacuated to display 0, while physical signal stays healthy).
 * Uses only read-only dumpsys inspection and triggers QualcommModeController.reconnectTo()
 * with the current physical timing — never screenshots, cmd display disable/enable, or force-stop.
 */
final class DexWorkspaceRecovery {
    static final long DEBOUNCE_MS = 2_500L;
    static final long COOLDOWN_MS = 30_000L;
    static final long TOPOLOGY_SETTLE_MS = 2_000L;
    static final long WATCH_WINDOW_MS = 60_000L;
    static final long MODE_ACTION_QUIET_MS = 10_000L;

    private static final Pattern DISPLAY_SECTION = Pattern.compile("(?m)^\\s*Display\\s+#(\\d+)\\b");
    private static final Pattern FOCUS_DISPLAY = Pattern.compile(
            "(?i)(?:Display\\s+#(\\d+)|mDisplayId=(\\d+)).*?(?:mCurrentFocus|mFocusedWindow)\\s*=\\s*(\\S+)");
    private static final Pattern FOCUS_LINE = Pattern.compile(
            "(?i)(?:mCurrentFocus|mFocusedWindow)\\s*=\\s*(\\S+)");
    private static final Pattern DESK_MARKER = Pattern.compile(
            "(?i)(?:DeskRootTask|isDesk\\s*=\\s*true|type\\s*=\\s*desk|windowingMode\\s*=\\s*freeform|\\bDesk\\s*#\\d+|DesktopRootTask)");
    private static final Pattern SECONDARY_LAUNCHER = Pattern.compile(
            "(?i)(?:SecondaryLauncher|com\\.sec\\.android\\.app\\.desktoplauncher|DesktopLauncher)");
    private static final Pattern TASK_LINE = Pattern.compile("(?i)\\b(?:Task|TaskRecord)\\s*\\{");
    private static final Pattern VISIBLE_TRUE = Pattern.compile(
            "(?i)(?:mVisible|isVisible|visible|visibleRequested)\\s*=\\s*true");

    enum State {
        IDLE,
        WATCHING,
        DEBOUNCING,
        RECOVERED,
        COOLDOWN,
        SKIPPED
    }

    enum Action {
        NONE,
        DEBOUNCE,
        RECOVER,
        SKIP
    }

    record WorkspaceSnapshot(
            boolean dumpAvailable,
            int displayId,
            String physicalId,
            String stableIdentity,
            boolean hasDeskRootTask,
            boolean deskVisible,
            boolean hasSecondaryLauncher,
            boolean secondaryLauncherVisible,
            int visibleDesktopTasks,
            boolean hasFocusedWindowOnDisplay,
            boolean qualcommTimingHealthy,
            boolean sfTimingHealthy
    ) {}

    record SafetyGates(
            boolean qualcommAvailable,
            boolean wiredConnected,
            int wiredExternalCount,
            int totalExternalCount,
            boolean identityVerified,
            boolean topologyStable,
            boolean trialPending,
            boolean rollbackOrRecovering,
            boolean userChangingMode,
            boolean recentModeOrAutoApplyAction,
            boolean samsungUnlockActive,
            boolean foreignPacesetterConflict,
            boolean hasValidPhysicalTimingAndSignature
    ) {
        String blockReason() {
            if (!qualcommAvailable) return "Qualcomm HAL unavailable";
            if (!wiredConnected || wiredExternalCount != 1) return "Requires exactly one wired display";
            if (totalExternalCount != 1) return "Multiple external displays still connected";
            if (!identityVerified) return "Display identity unverified";
            if (!topologyStable) return "Display topology still settling";
            if (trialPending) return "Mode trial pending";
            if (rollbackOrRecovering) return "Rollback or recovery in progress";
            if (userChangingMode) return "User mode change in progress";
            if (recentModeOrAutoApplyAction) return "Recent mode or AutoApply action";
            if (!samsungUnlockActive) return "Samsung Resolution Unlock is off";
            if (foreignPacesetterConflict) return "Foreign app owns SurfaceFlinger pacing";
            if (!hasValidPhysicalTimingAndSignature) return "Physical timing or signature unreadable";
            return "";
        }
    }

    record Decision(Action action, State state, String reason) {}

    State state = State.IDLE;
    String reason = "";
    String watchedIdentity = "";
    long watchUntilMs = -1L;
    long topologyChangedAtMs = -1L;
    long lastModeActionAtMs = -1L;
    long brokenSinceMs = -1L;
    long lastRecoveryAtMs = -1L;
    String recoveredIncidentKey = "";
    boolean sawHealthyWorkspace;
    int lastVisibleTasks;
    int recoveryCount;
    private String lastIncidentToken = "";

    void onTopologyChanged(long nowMs, String stableWiredIdentity, boolean wirelessDisconnected) {
        topologyChangedAtMs = nowMs;
        brokenSinceMs = -1L;
        if (wirelessDisconnected && stableWiredIdentity != null && !stableWiredIdentity.isEmpty()) {
            watchedIdentity = stableWiredIdentity;
            watchUntilMs = nowMs + WATCH_WINDOW_MS;
            if (state == State.IDLE || state == State.SKIPPED) {
                state = State.WATCHING;
                reason = "Wireless DeX disconnected; monitoring wired workspace";
            }
            // Start a distinct incident key only if not already in cooldown / same watch window.
            if (lastRecoveryAtMs < 0 || nowMs - lastRecoveryAtMs >= COOLDOWN_MS) {
                String token = stableWiredIdentity + "@" + (nowMs / 1_000L);
                if (!token.equals(lastIncidentToken)) {
                    lastIncidentToken = token;
                    recoveredIncidentKey = "";
                }
            }
        }
    }

    void onWiredDisconnected() {
        watchedIdentity = "";
        watchUntilMs = -1L;
        brokenSinceMs = -1L;
        sawHealthyWorkspace = false;
        lastVisibleTasks = 0;
        recoveredIncidentKey = "";
        if (state != State.COOLDOWN) {
            state = State.IDLE;
            reason = "";
        }
    }

    void onUserOrAutoApplyModeAction(long nowMs) {
        lastModeActionAtMs = nowMs;
        brokenSinceMs = -1L;
    }

    boolean isWatching(long nowMs) {
        return !watchedIdentity.isEmpty() && watchUntilMs > nowMs;
    }

    boolean isTopologyStable(long nowMs) {
        return topologyChangedAtMs < 0 || nowMs - topologyChangedAtMs >= TOPOLOGY_SETTLE_MS;
    }

    boolean isRecentModeAction(long nowMs) {
        return lastModeActionAtMs >= 0 && nowMs - lastModeActionAtMs < MODE_ACTION_QUIET_MS;
    }

    boolean inCooldown(long nowMs) {
        return lastRecoveryAtMs >= 0 && nowMs - lastRecoveryAtMs < COOLDOWN_MS;
    }

    Decision evaluate(long nowMs, WorkspaceSnapshot snap, SafetyGates gates) {
        if (snap == null || !snap.dumpAvailable()) {
            brokenSinceMs = -1L;
            return new Decision(Action.NONE, state, "Workspace dump unavailable");
        }
        String block = gates.blockReason();
        if (!block.isEmpty()) {
            brokenSinceMs = -1L;
            state = State.SKIPPED;
            reason = block;
            return new Decision(Action.SKIP, state, block);
        }
        if (snap.stableIdentity() == null || snap.stableIdentity().isEmpty()) {
            brokenSinceMs = -1L;
            state = State.SKIPPED;
            reason = "Missing stable display identity";
            return new Decision(Action.SKIP, state, reason);
        }
        if (!snap.qualcommTimingHealthy() || !snap.sfTimingHealthy()) {
            brokenSinceMs = -1L;
            state = State.SKIPPED;
            reason = "Physical timing is not healthy";
            return new Decision(Action.SKIP, state, reason);
        }

        boolean healthyLauncher = snap.hasSecondaryLauncher() && snap.secondaryLauncherVisible();
        boolean healthyWorkspace = healthyLauncher && snap.hasDeskRootTask();
        if (healthyWorkspace) {
            sawHealthyWorkspace = true;
            lastVisibleTasks = Math.max(lastVisibleTasks, snap.visibleDesktopTasks());
            brokenSinceMs = -1L;
            if (!inCooldown(nowMs)) {
                recoveredIncidentKey = "";
            }
            if (isWatching(nowMs)) {
                state = State.WATCHING;
                reason = "Wired workspace healthy";
            } else {
                state = State.IDLE;
                reason = "";
            }
            return new Decision(Action.NONE, state, reason);
        }

        // Only evaluate workspace loss when wireless DeX recently disconnected or we previously saw a healthy wired desk.
        boolean relevantWindow = isWatching(nowMs) && snap.stableIdentity().equals(watchedIdentity);
        boolean suddenLoss = sawHealthyWorkspace && !snap.hasSecondaryLauncher();
        if (!relevantWindow && !suddenLoss) {
            brokenSinceMs = -1L;
            return new Decision(Action.NONE, state, "Outside wireless-disconnect watch window");
        }

        // Strict multi-signal fault check: never infer black screen from focus null or empty workspace alone.
        boolean launcherMissing = !snap.hasSecondaryLauncher() || !snap.secondaryLauncherVisible();
        boolean deskBroken = !snap.hasDeskRootTask() || !snap.deskVisible();
        boolean tasksEvacuated = lastVisibleTasks > 0 && snap.visibleDesktopTasks() == 0;
        boolean focusLost = !snap.hasFocusedWindowOnDisplay();
        boolean corroborated = launcherMissing && (deskBroken || tasksEvacuated || (focusLost && snap.visibleDesktopTasks() == 0));

        if (!corroborated) {
            brokenSinceMs = -1L;
            state = isWatching(nowMs) ? State.WATCHING : State.IDLE;
            reason = "Single weak signal ignored";
            return new Decision(Action.NONE, state, reason);
        }

        if (inCooldown(nowMs)) {
            brokenSinceMs = -1L;
            state = State.COOLDOWN;
            reason = "Recovery cooldown active";
            return new Decision(Action.SKIP, state, reason);
        }

        String incidentKey = snap.stableIdentity() + ":" + (lastIncidentToken.isEmpty() ? "loss" : lastIncidentToken);
        if (incidentKey.equals(recoveredIncidentKey)) {
            brokenSinceMs = -1L;
            state = State.RECOVERED;
            reason = "Already attempted recovery for this incident";
            return new Decision(Action.SKIP, state, reason);
        }

        if (brokenSinceMs < 0) {
            brokenSinceMs = nowMs;
            state = State.DEBOUNCING;
            reason = "Debouncing workspace loss (" + describeLoss(launcherMissing, deskBroken, tasksEvacuated, focusLost) + ")";
            return new Decision(Action.DEBOUNCE, state, reason);
        }
        if (nowMs - brokenSinceMs < DEBOUNCE_MS) {
            state = State.DEBOUNCING;
            return new Decision(Action.DEBOUNCE, state, reason);
        }

        // Debounce elapsed and all safety gates passed: authorize exactly one recovery attempt.
        brokenSinceMs = -1L;
        lastRecoveryAtMs = nowMs;
        recoveredIncidentKey = incidentKey;
        recoveryCount++;
        state = State.RECOVERED;
        reason = "Recovering wired DeX workspace (" + describeLoss(launcherMissing, deskBroken, tasksEvacuated, focusLost) + ")";
        return new Decision(Action.RECOVER, state, reason);
    }

    void recordRecoveryResult(long nowMs, boolean ok, String detail) {
        lastRecoveryAtMs = nowMs;
        brokenSinceMs = -1L;
        if (ok) {
            state = State.RECOVERED;
            reason = detail == null || detail.isEmpty() ? "Same-timing Qualcomm reconnect completed" : detail;
        } else {
            state = State.COOLDOWN;
            reason = detail == null || detail.isEmpty() ? "Recovery failed; cooldown active" : detail;
        }
    }

    private static String describeLoss(boolean launcherMissing, boolean deskBroken,
                                       boolean tasksEvacuated, boolean focusLost) {
        var sb = new StringBuilder();
        if (launcherMissing) sb.append("no-launcher");
        if (deskBroken) sb.append(sb.length() > 0 ? "+" : "").append("desk-broken");
        if (tasksEvacuated) sb.append(sb.length() > 0 ? "+" : "").append("tasks-evacuated");
        if (focusLost) sb.append(sb.length() > 0 ? "+" : "").append("no-focus");
        return sb.toString();
    }

    static WorkspaceSnapshot parseDumps(String activityDump, String windowDump,
                                        int displayId, String physicalId, String stableIdentity,
                                        boolean qualcommHealthy, boolean sfHealthy) {
        if (activityDump == null || activityDump.trim().isEmpty()) {
            return new WorkspaceSnapshot(false, displayId, physicalId, stableIdentity,
                    false, false, false, false, 0, false, qualcommHealthy, sfHealthy);
        }
        String section = extractDisplaySection(activityDump, displayId);
        if (section == null) {
            // Activity dump succeeded, but the target display section is absent/stripped.
            return new WorkspaceSnapshot(true, displayId, physicalId, stableIdentity,
                    false, false, false, false, 0,
                    parseFocusOnDisplay(windowDump, displayId), qualcommHealthy, sfHealthy);
        }
        boolean hasDesk = false;
        boolean deskVisible = false;
        boolean hasLauncher = false;
        boolean launcherVisible = false;
        int visibleTasks = 0;

        boolean currentIsDesk = false;
        boolean currentIsLauncher = false;
        boolean currentIsTask = false;
        boolean currentTaskCounted = false;
        boolean currentTaskVisible = false;
        for (String line : section.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (TASK_LINE.matcher(trimmed).find()) {
                currentIsTask = true;
                currentTaskCounted = false;
                currentTaskVisible = false;
                currentIsDesk = DESK_MARKER.matcher(trimmed).find();
                currentIsLauncher = SECONDARY_LAUNCHER.matcher(trimmed).find();
                if (currentIsDesk) hasDesk = true;
                if (currentIsLauncher) hasLauncher = true;
                if (VISIBLE_TRUE.matcher(trimmed).find()) {
                    currentTaskVisible = true;
                    visibleTasks++;
                    currentTaskCounted = true;
                    if (currentIsDesk) deskVisible = true;
                    if (currentIsLauncher) launcherVisible = true;
                }
                continue;
            }
            if (DESK_MARKER.matcher(trimmed).find()) {
                hasDesk = true;
                currentIsDesk = true;
                if (currentTaskVisible || VISIBLE_TRUE.matcher(trimmed).find()) deskVisible = true;
            }
            if (SECONDARY_LAUNCHER.matcher(trimmed).find()) {
                hasLauncher = true;
                currentIsLauncher = true;
                if (currentTaskVisible || VISIBLE_TRUE.matcher(trimmed).find()) launcherVisible = true;
            }
            if (VISIBLE_TRUE.matcher(trimmed).find()) {
                if (currentIsTask) currentTaskVisible = true;
                if (currentIsDesk) deskVisible = true;
                if (currentIsLauncher) launcherVisible = true;
                if (currentIsTask && !currentTaskCounted) {
                    visibleTasks++;
                    currentTaskCounted = true;
                }
            }
        }
        boolean focused = parseFocusOnDisplay(windowDump, displayId);
        return new WorkspaceSnapshot(true, displayId, physicalId, stableIdentity,
                hasDesk, deskVisible, hasLauncher, launcherVisible, visibleTasks,
                focused, qualcommHealthy, sfHealthy);
    }

    private static String extractDisplaySection(String activityDump, int displayId) {
        Matcher m = DISPLAY_SECTION.matcher(activityDump);
        int start = -1;
        int end = activityDump.length();
        while (m.find()) {
            int foundId;
            try { foundId = Integer.parseInt(m.group(1)); }
            catch (NumberFormatException ignored) { continue; }
            if (start < 0) {
                if (foundId == displayId) start = m.start();
            } else {
                end = m.start();
                break;
            }
        }
        return start < 0 ? null : activityDump.substring(start, end);
    }

    static boolean parseFocusOnDisplay(String windowDump, int displayId) {
        if (windowDump == null || windowDump.isEmpty()) return false;
        Matcher inline = FOCUS_DISPLAY.matcher(windowDump);
        while (inline.find()) {
            String idText = inline.group(1) != null ? inline.group(1) : inline.group(2);
            try {
                if (Integer.parseInt(idText) == displayId) {
                    String focus = inline.group(3);
                    return focus != null && !"null".equalsIgnoreCase(focus);
                }
            } catch (NumberFormatException ignored) { }
        }
        String section = extractDisplaySection(windowDump, displayId);
        if (section == null) return false;
        Matcher focus = FOCUS_LINE.matcher(section);
        while (focus.find()) {
            String val = focus.group(1);
            if (val != null && !"null".equalsIgnoreCase(val)) return true;
        }
        return false;
    }

    static WorkspaceSnapshot inspectLive(int displayId, String physicalId, String stableIdentity,
                                         boolean qualcommHealthy, boolean sfHealthy) {
        String activityDump = runDumpsys("activity", "activities");
        String windowDump = runDumpsys("window", "displays");
        return parseDumps(activityDump, windowDump, displayId, physicalId, stableIdentity,
                qualcommHealthy, sfHealthy);
    }

    private static String runDumpsys(String service, String subcommand) {
        try {
            Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", service, subcommand)
                    .directory(new File("/data/local/tmp")).redirectErrorStream(true).start();
            FutureTask<String> reader = new FutureTask<>(() -> {
                StringBuilder out = new StringBuilder();
                try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while (out.length() < 262_144 && (read = in.read(buf)) >= 0) {
                        out.append(buf, 0, read);
                    }
                }
                return out.toString();
            });
            Thread t = new Thread(reader, "dex-ws-dump");
            t.setDaemon(true);
            t.start();
            try {
                if (!process.waitFor(1800, TimeUnit.MILLISECONDS) || process.exitValue() != 0) return "";
                return reader.get(200, TimeUnit.MILLISECONDS);
            } finally {
                process.destroyForcibly();
            }
        } catch (Exception ignored) {
            return "";
        }
    }
}
