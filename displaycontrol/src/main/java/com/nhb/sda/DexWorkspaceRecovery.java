package com.nhb.sda;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Automatic DeX Session Recovery monitor (DEV 4 two-stage experimental).
 *
 * Detects the Samsung One UI 9 wired-DeX black-screen workspace loss that can occur after
 * disconnecting a concurrent wireless DeX display, then orchestrates a two-stage physical
 * refresh transition via QualcommModeController.reconnectTo():
 *   original timing -> intermediate same-resolution timing -> verify workspace -> restore original timing.
 *
 * Uses only read-only dumpsys inspection and never calls cmd display disable/enable,
 * screenshots, force-stop, task deletion, root, or MultiStar writes.
 */
final class DexWorkspaceRecovery {
    static final long DEBOUNCE_MS = 2_500L;
    static final long COOLDOWN_MS = 30_000L;
    static final long TOPOLOGY_SETTLE_MS = 2_000L;
    static final long WATCH_WINDOW_MS = 60_000L;
    static final long MODE_ACTION_QUIET_MS = 10_000L;
    static final long INTERNAL_EVENT_GRACE_MS = 4_000L;
    private static final int MAX_DUMP_CHARS = 262_144;
    private static final float STANDARD_60_HZ = 60.0f;
    private static final float STANDARD_60_TOLERANCE = 0.1f;

    private static final Pattern ACTIVITY_DISPLAY_SECTION = Pattern.compile("(?m)^\\s*Display\\s+#(\\d+)\\b");
    private static final Pattern WINDOW_DISPLAY_SECTION = Pattern.compile(
            "(?m)^\\s*(?:Display\\s+#(\\d+)\\b|Display:\\s*mDisplayId=(\\d+)\\b)");
    private static final Pattern FOCUS_DISPLAY_INLINE = Pattern.compile(
            "(?i)(?:Display\\s+#(\\d+)|mDisplayId=(\\d+)).*?(?:mCurrentFocus|mFocusedWindow|mFocusedApp)\\s*=\\s*(\\S+)");
    private static final Pattern FOCUS_LINE = Pattern.compile(
            "(?i)\\b(?:mCurrentFocus|mFocusedWindow|mFocusedApp)\\s*=\\s*(\\S+)");

    // One UI 9 distinguishes Desk root containers from MinimizedDesk_<id> and ordinary freeform app tasks.
    // Some One UI dumps prefix task lines with "* Task{...}".
    private static final Pattern MINIMIZED_DESK = Pattern.compile("(?i)\\bname=MinimizedDesk(?:_\\d+|\\b)");
    private static final Pattern DESK_ROOT = Pattern.compile(
            "(?i)(?:\\bname=Desk(?=[\\s},]|$)|\\bDeskRootTask\\b|\\bDesktopRootTask\\b|\\bisDesk\\s*=\\s*true|\\btype\\s*=\\s*desk\\b)");
    private static final Pattern SECONDARY_LAUNCHER = Pattern.compile(
            "(?i)(?:SecondaryLauncher|com\\.sec\\.android\\.app\\.desktoplauncher|DesktopLauncher)");
    private static final Pattern TASK_LINE = Pattern.compile(
            "(?i)^(\\s*)(?:\\*\\s+)?(?:Task|TaskRecord)\\s*\\{");
    private static final Pattern TASK_ID = Pattern.compile("#(\\d+)\\b");
    private static final Pattern TRAILING_DUMP_HEADER = Pattern.compile(
            "(?m)^(?:ACTIVITY MANAGER\\b|Last anr\\b|Recent tasks\\b|Visible recent tasks\\b|Sticky broadcasts\\b|mGlobalConfiguration\\b)");
    private static final Pattern VISIBLE_TRUE = Pattern.compile(
            "(?i)\\b(?:mVisible|isVisible|visible|visibleRequested)\\s*=\\s*true\\b");
    private static final Pattern VISIBLE_FALSE = Pattern.compile(
            "(?i)\\b(?:mVisible|isVisible|visible|visibleRequested)\\s*=\\s*false\\b");
    private static final Pattern HOME_TASK = Pattern.compile(
            "(?i)(?:type=home\\b|com\\.sec\\.android\\.app\\.launcher|LauncherActivity|SecondaryLauncher|com\\.sec\\.android\\.app\\.desktoplauncher)");

    enum AppRecoveryStatus {
        ALL,
        PARTIAL,
        NONE,
        UNVERIFIED,
        EMPTY_BASELINE
    }

    enum Stage {
        IDLE,
        WATCHING,
        DEBOUNCING,
        SELECTING_INTERMEDIATE,
        SWITCHING_INTERMEDIATE,
        VERIFYING_INTERMEDIATE,
        VERIFYING_INTERMEDIATE_WORKSPACE,
        RESTORING_ORIGINAL,
        VERIFYING_ORIGINAL,
        RESTORING_PACING,
        COMPLETED,
        PARTIAL,
        FAILED,
        COOLDOWN,
        SKIPPED
    }

    enum Action {
        NONE,
        DEBOUNCE,
        RECOVER,
        SKIP
    }

    private enum TaskKind {
        NONE,
        DESK_ROOT,
        MINIMIZED_DESK,
        LAUNCHER,
        HOME,
        APP
    }

    record WorkspaceSnapshot(
            boolean dumpAvailable,
            boolean dumpTruncated,
            int displayId,
            String physicalId,
            String stableIdentity,
            boolean hasDeskRootTask,
            boolean deskVisible,
            boolean hasMinimizedDesk,
            boolean minimizedDeskVisible,
            boolean hasSecondaryLauncher,
            boolean secondaryLauncherVisible,
            int visibleAppTasks,
            int display0VisibleAppTasks,
            boolean hasFocusedWindowOnDisplay,
            boolean qualcommTimingHealthy,
            boolean sfTimingHealthy,
            java.util.Set<Integer> visibleAppTaskIds
    ) {
        WorkspaceSnapshot(
                boolean dumpAvailable, boolean dumpTruncated, int displayId, String physicalId,
                String stableIdentity, boolean hasDeskRootTask, boolean deskVisible,
                boolean hasMinimizedDesk, boolean minimizedDeskVisible,
                boolean hasSecondaryLauncher, boolean secondaryLauncherVisible,
                int visibleAppTasks, int display0VisibleAppTasks,
                boolean hasFocusedWindowOnDisplay, boolean qualcommTimingHealthy, boolean sfTimingHealthy) {
            this(dumpAvailable, dumpTruncated, displayId, physicalId, stableIdentity,
                    hasDeskRootTask, deskVisible, hasMinimizedDesk, minimizedDeskVisible,
                    hasSecondaryLauncher, secondaryLauncherVisible, visibleAppTasks, display0VisibleAppTasks,
                    hasFocusedWindowOnDisplay, qualcommTimingHealthy, sfTimingHealthy, java.util.Set.of());
        }

        boolean isWorkspaceHealthy() {
            return dumpAvailable && !dumpTruncated
                    && hasSecondaryLauncher && secondaryLauncherVisible
                    && hasDeskRootTask;
        }
    }

    record SafetyGates(
            boolean qualcommAvailable,
            boolean wiredConnected,
            int wiredExternalCount,
            int totalExternalCount,
            boolean identityVerified,
            boolean topologyStable,
            boolean trialPending,
            boolean rollbackOrRecovering,
            boolean packageChangePending,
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
            if (packageChangePending) return "Module or OTA update in progress";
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

    record Decision(Action action, Stage stage, String reason) {}

    record DumpOutput(String text, boolean complete) {}

    Stage stage = Stage.IDLE;
    String reason = "";
    String faultReason = "";
    String failureReason = "";
    String incidentId = "";
    String watchedIdentity = "";
    String originalMode = "";
    String intermediateMode = "";
    String currentMode = "";
    boolean workspaceRecovered;
    boolean appTasksRecovered;
    boolean originalModeRestored;
    boolean pacesetterRestored;

    long watchUntilMs = -1L;
    long topologyChangedAtMs = -1L;
    long suppressTopologyUntilMs = -1L;
    long lastModeActionAtMs = -1L;
    long brokenSinceMs = -1L;
    long lastRecoveryAtMs = -1L;
    boolean sawHealthyWorkspace;
    boolean healthySinceLastAttempt;
    int lastVisibleAppTasks;
    int lastDisplay0VisibleAppTasks;
    final java.util.Set<Integer> baselineAppTaskIds = new java.util.LinkedHashSet<>();
    AppRecoveryStatus appRecoveryStatus = AppRecoveryStatus.UNVERIFIED;
    int recoveredAppCount;
    int baselineAppCount;
    int recoveryCount;
    private int incidentSeq;
    private String activeIncidentId = "";
    private String attemptedIncidentId = "";
    private boolean recoveryActive;

    AppRecoveryStatus evaluateAppRecovery(WorkspaceSnapshot snap) {
        if (snap == null || !snap.dumpAvailable() || snap.dumpTruncated()) {
            appRecoveryStatus = AppRecoveryStatus.UNVERIFIED;
            recoveredAppCount = 0;
            baselineAppCount = baselineAppTaskIds.size();
            return appRecoveryStatus;
        }
        if (baselineAppTaskIds.isEmpty()) {
            if (lastVisibleAppTasks == 0) {
                appRecoveryStatus = AppRecoveryStatus.EMPTY_BASELINE;
                recoveredAppCount = snap.visibleAppTasks();
                baselineAppCount = 0;
            } else {
                // No task IDs were parsed; compare against last healthy count.
                baselineAppCount = lastVisibleAppTasks;
                recoveredAppCount = snap.visibleAppTasks();
                appRecoveryStatus = snap.visibleAppTasks() >= lastVisibleAppTasks
                        ? AppRecoveryStatus.ALL
                        : (snap.visibleAppTasks() > 0 ? AppRecoveryStatus.PARTIAL : AppRecoveryStatus.NONE);
            }
            return appRecoveryStatus;
        }
        int matched = 0;
        for (Integer id : baselineAppTaskIds) {
            if (snap.visibleAppTaskIds().contains(id)) matched++;
        }
        baselineAppCount = baselineAppTaskIds.size();
        recoveredAppCount = matched;
        if (matched >= baselineAppTaskIds.size()) {
            appRecoveryStatus = AppRecoveryStatus.ALL;
        } else if (matched > 0) {
            appRecoveryStatus = AppRecoveryStatus.PARTIAL;
        } else {
            appRecoveryStatus = AppRecoveryStatus.NONE;
        }
        return appRecoveryStatus;
    }

    /**
     * Selects a same-resolution intermediate physical mode using ModeSpec tolerance.
     * Case A (> 60 Hz): prefer ~60 Hz (handles 59.94 / 60.000004 Hz); fall back to highest mode < 59.9 Hz.
     * Case B (~60 Hz): pick the highest distinct mode strictly below the 60 Hz class (e.g. 50, 48, 30 Hz).
     */
    static ModeSpec selectIntermediateMode(ModeSpec original, List<ModeSpec> available) {
        if (original == null || !original.isValid() || available == null || available.isEmpty()) {
            return null;
        }
        boolean originalAbove60 = original.hz() > STANDARD_60_HZ + STANDARD_60_TOLERANCE;
        boolean originalIs60 = Math.abs(original.hz() - STANDARD_60_HZ) <= STANDARD_60_TOLERANCE;
        if (!originalAbove60 && !originalIs60) {
            return null;
        }

        ModeSpec bestNear60 = null;
        float bestNear60Delta = Float.MAX_VALUE;
        ModeSpec bestBelow60 = null;

        for (ModeSpec candidate : available) {
            if (candidate == null || !candidate.isValid()) continue;
            if (candidate.width() != original.width() || candidate.height() != original.height()) continue;
            if (original.near(candidate)) continue;

            float hz = candidate.hz();
            if (originalAbove60 && Math.abs(hz - STANDARD_60_HZ) <= STANDARD_60_TOLERANCE) {
                float delta = Math.abs(hz - STANDARD_60_HZ);
                if (bestNear60 == null
                        || delta < bestNear60Delta - 1e-5f
                        || (Math.abs(delta - bestNear60Delta) <= 1e-5f && hz > bestNear60.hz())) {
                    bestNear60 = candidate;
                    bestNear60Delta = delta;
                }
            } else if (hz < STANDARD_60_HZ - STANDARD_60_TOLERANCE) {
                if (bestBelow60 == null || hz > bestBelow60.hz()) {
                    bestBelow60 = candidate;
                }
            }
        }
        if (originalAbove60 && bestNear60 != null) return bestNear60;
        return bestBelow60;
    }

    boolean isBusy() {
        return recoveryActive || stage == Stage.DEBOUNCING;
    }

    boolean isRecoveryActive() {
        return recoveryActive;
    }

    boolean isTopologySuppressed(long nowMs) {
        return recoveryActive || (suppressTopologyUntilMs >= 0 && nowMs < suppressTopologyUntilMs);
    }

    void suppressInternalTopology(long untilMs) {
        suppressTopologyUntilMs = Math.max(suppressTopologyUntilMs, untilMs);
    }

    void onTopologyChanged(long nowMs, String stableWiredIdentity, boolean wirelessDisconnected) {
        // Ignore reconnect edges created by our own two-stage recovery so we never loop or reset incidents.
        if (isTopologySuppressed(nowMs)) {
            return;
        }
        topologyChangedAtMs = nowMs;
        brokenSinceMs = -1L;
        if (wirelessDisconnected && stableWiredIdentity != null && !stableWiredIdentity.isEmpty()) {
            watchedIdentity = stableWiredIdentity;
            watchUntilMs = nowMs + WATCH_WINDOW_MS;
            if (stage == Stage.IDLE || stage == Stage.SKIPPED || stage == Stage.COMPLETED) {
                stage = Stage.WATCHING;
                reason = "Wireless DeX disconnected; monitoring wired workspace";
            }
            if (!inCooldown(nowMs) && (activeIncidentId.isEmpty() || !activeIncidentId.equals(attemptedIncidentId)
                    || healthySinceLastAttempt)) {
                openNewIncident();
            }
        }
    }

    void onWiredDisconnected() {
        if (recoveryActive) return;
        watchedIdentity = "";
        watchUntilMs = -1L;
        brokenSinceMs = -1L;
        sawHealthyWorkspace = false;
        healthySinceLastAttempt = false;
        lastVisibleAppTasks = 0;
        lastDisplay0VisibleAppTasks = 0;
        baselineAppTaskIds.clear();
        appRecoveryStatus = AppRecoveryStatus.UNVERIFIED;
        recoveredAppCount = 0;
        baselineAppCount = 0;
        activeIncidentId = "";
        attemptedIncidentId = "";
        if (stage != Stage.COOLDOWN) {
            stage = Stage.IDLE;
            reason = "";
        }
    }

    void onUserOrAutoApplyModeAction(long nowMs) {
        if (recoveryActive) return;
        lastModeActionAtMs = nowMs;
        brokenSinceMs = -1L;
    }

    void releaseForPackageChange(long nowMs) {
        recoveryActive = false;
        watchedIdentity = "";
        watchUntilMs = -1L;
        brokenSinceMs = -1L;
        suppressTopologyUntilMs = Math.max(suppressTopologyUntilMs, nowMs + INTERNAL_EVENT_GRACE_MS);
        if (stage != Stage.COOLDOWN) {
            stage = Stage.IDLE;
            reason = "Released for module or OTA update";
        }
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

    long cooldownRemainingMs(long nowMs) {
        if (!inCooldown(nowMs)) return 0L;
        return Math.max(0L, COOLDOWN_MS - (nowMs - lastRecoveryAtMs));
    }

    private void openNewIncident() {
        incidentSeq++;
        activeIncidentId = "WS-" + incidentSeq;
        incidentId = activeIncidentId;
        healthySinceLastAttempt = false;
    }

    Decision evaluate(long nowMs, WorkspaceSnapshot snap, SafetyGates gates) {
        if (recoveryActive) {
            return new Decision(Action.NONE, stage, "Recovery cycle already running");
        }
        if (snap == null || !snap.dumpAvailable() || snap.dumpTruncated()) {
            brokenSinceMs = -1L;
            String why = (snap != null && snap.dumpTruncated())
                    ? "Workspace dump truncated or incomplete"
                    : "Workspace dump unavailable";
            if (isWatching(nowMs)) reason = why;
            return new Decision(Action.NONE, stage, why);
        }
        String block = gates.blockReason();
        if (!block.isEmpty()) {
            brokenSinceMs = -1L;
            if (!inCooldown(nowMs)) {
                stage = Stage.SKIPPED;
                reason = block;
            }
            return new Decision(Action.SKIP, stage, block);
        }
        if (snap.stableIdentity() == null || snap.stableIdentity().isEmpty()) {
            brokenSinceMs = -1L;
            stage = Stage.SKIPPED;
            reason = "Missing stable display identity";
            return new Decision(Action.SKIP, stage, reason);
        }
        if (!snap.qualcommTimingHealthy() || !snap.sfTimingHealthy()) {
            brokenSinceMs = -1L;
            stage = Stage.SKIPPED;
            reason = "Physical timing is not healthy";
            return new Decision(Action.SKIP, stage, reason);
        }

        if (snap.isWorkspaceHealthy()) {
            sawHealthyWorkspace = true;
            if (lastRecoveryAtMs >= 0 && !inCooldown(nowMs)) {
                healthySinceLastAttempt = true;
            }
            // Capture the latest healthy pre-fault baseline rather than max-ever count across the session.
            lastVisibleAppTasks = snap.visibleAppTasks();
            baselineAppTaskIds.clear();
            baselineAppTaskIds.addAll(snap.visibleAppTaskIds());
            baselineAppCount = baselineAppTaskIds.size();
            lastDisplay0VisibleAppTasks = snap.display0VisibleAppTasks();
            brokenSinceMs = -1L;
            if (isWatching(nowMs)) {
                stage = Stage.WATCHING;
                reason = "Wired workspace healthy";
            } else if (!inCooldown(nowMs)) {
                stage = Stage.IDLE;
                reason = "";
            }
            return new Decision(Action.NONE, stage, reason);
        }

        boolean relevantWindow = isWatching(nowMs) && snap.stableIdentity().equals(watchedIdentity);
        boolean suddenLoss = sawHealthyWorkspace && !snap.hasSecondaryLauncher();
        if (!relevantWindow && !suddenLoss) {
            brokenSinceMs = -1L;
            return new Decision(Action.NONE, stage, "Outside wireless-disconnect watch window");
        }

        // Strict multi-signal fault detection: never infer black screen from focus null or empty workspace alone.
        boolean launcherMissing = !snap.hasSecondaryLauncher() || !snap.secondaryLauncherVisible();
        boolean deskBroken = !snap.hasDeskRootTask() || !snap.deskVisible();
        boolean tasksEvacuated = lastVisibleAppTasks > 0 && snap.visibleAppTasks() == 0;
        boolean display0Jump = tasksEvacuated && snap.display0VisibleAppTasks() > lastDisplay0VisibleAppTasks;
        boolean focusLost = !snap.hasFocusedWindowOnDisplay();
        boolean corroborated = launcherMissing && (deskBroken || tasksEvacuated || display0Jump
                || (focusLost && snap.visibleAppTasks() == 0));

        if (!corroborated) {
            brokenSinceMs = -1L;
            stage = isWatching(nowMs) ? Stage.WATCHING : Stage.IDLE;
            reason = "Single weak signal ignored";
            return new Decision(Action.NONE, stage, reason);
        }

        if (inCooldown(nowMs)) {
            brokenSinceMs = -1L;
            stage = Stage.COOLDOWN;
            reason = "Recovery cooldown active";
            return new Decision(Action.SKIP, stage, reason);
        }

        if (activeIncidentId.isEmpty()) {
            openNewIncident();
        } else if (activeIncidentId.equals(attemptedIncidentId)) {
            if (healthySinceLastAttempt) {
                openNewIncident();
            } else {
                // Never re-trigger the same unresolved incident even after cooldown expires.
                brokenSinceMs = -1L;
                stage = Stage.FAILED;
                reason = "Already attempted recovery for incident " + activeIncidentId;
                return new Decision(Action.SKIP, stage, reason);
            }
        }

        String lossDesc = describeLoss(launcherMissing, deskBroken, tasksEvacuated, display0Jump, focusLost);
        if (brokenSinceMs < 0) {
            brokenSinceMs = nowMs;
            stage = Stage.DEBOUNCING;
            faultReason = lossDesc;
            reason = "Debouncing workspace loss (" + lossDesc + ")";
            return new Decision(Action.DEBOUNCE, stage, reason);
        }
        if (nowMs - brokenSinceMs < DEBOUNCE_MS) {
            stage = Stage.DEBOUNCING;
            return new Decision(Action.DEBOUNCE, stage, reason);
        }

        brokenSinceMs = -1L;
        faultReason = lossDesc;
        incidentId = activeIncidentId;
        attemptedIncidentId = activeIncidentId;
        healthySinceLastAttempt = false;
        recoveryActive = true;
        stage = Stage.SELECTING_INTERMEDIATE;
        reason = "Starting two-stage recovery (" + lossDesc + ")";
        return new Decision(Action.RECOVER, stage, reason);
    }

    void beginTwoStage(ModeSpec original, ModeSpec intermediate) {
        recoveryActive = true;
        recoveryCount++;
        originalMode = original == null ? "" : original.encode();
        intermediateMode = intermediate == null ? "" : intermediate.encode();
        currentMode = originalMode;
        workspaceRecovered = false;
        appTasksRecovered = false;
        originalModeRestored = false;
        pacesetterRestored = false;
        failureReason = "";
        stage = Stage.SWITCHING_INTERMEDIATE;
        reason = "Switching to intermediate mode " + intermediateMode;
    }

    void updateStage(Stage nextStage, String detail, ModeSpec observedMode) {
        stage = nextStage;
        if (detail != null) reason = detail;
        if (observedMode != null) currentMode = observedMode.encode();
    }

    void skipBeforeSwitch(long nowMs, String skipReason) {
        recoveryActive = false;
        brokenSinceMs = -1L;
        stage = Stage.SKIPPED;
        failureReason = skipReason == null ? "" : skipReason;
        reason = failureReason;
        lastRecoveryAtMs = nowMs;
    }

    void finishTwoStage(long nowMs,
                        Stage finalStage,
                        boolean wsRecovered,
                        boolean appsRecovered,
                        boolean origRestored,
                        boolean pacingRestored,
                        ModeSpec observedMode,
                        String detail,
                        String failure) {
        recoveryActive = false;
        brokenSinceMs = -1L;
        lastRecoveryAtMs = nowMs;
        suppressTopologyUntilMs = Math.max(suppressTopologyUntilMs, nowMs + INTERNAL_EVENT_GRACE_MS);
        workspaceRecovered = wsRecovered;
        appTasksRecovered = appsRecovered;
        originalModeRestored = origRestored;
        pacesetterRestored = pacingRestored;
        if (observedMode != null) currentMode = observedMode.encode();
        stage = finalStage;
        reason = detail == null ? "" : detail;
        failureReason = failure == null ? "" : failure;
        if (finalStage == Stage.COMPLETED && wsRecovered) {
            sawHealthyWorkspace = true;
            // Allow a genuinely independent future fault only after healthy state is observed again.
            healthySinceLastAttempt = false;
        }
    }

    void abortWithLockRelease(long nowMs, String failure) {
        finishTwoStage(nowMs, Stage.FAILED, workspaceRecovered, appTasksRecovered,
                originalModeRestored, pacesetterRestored, null, failure, failure);
    }

    private static String describeLoss(boolean launcherMissing, boolean deskBroken,
                                       boolean tasksEvacuated, boolean display0Jump, boolean focusLost) {
        var sb = new StringBuilder();
        if (launcherMissing) sb.append("no-launcher");
        if (deskBroken) sb.append(sb.length() > 0 ? "+" : "").append("desk-broken");
        if (tasksEvacuated) sb.append(sb.length() > 0 ? "+" : "").append("tasks-evacuated");
        if (display0Jump) sb.append(sb.length() > 0 ? "+" : "").append("tasks-moved-to-d0");
        if (focusLost) sb.append(sb.length() > 0 ? "+" : "").append("no-focus");
        return sb.toString();
    }

    static WorkspaceSnapshot parseDumps(String activityDump, String windowDump,
                                        int displayId, String physicalId, String stableIdentity,
                                        boolean qualcommHealthy, boolean sfHealthy) {
        return parseDumps(activityDump, true, windowDump, true,
                displayId, physicalId, stableIdentity, qualcommHealthy, sfHealthy);
    }

    static WorkspaceSnapshot parseDumps(String activityDump, boolean activityComplete,
                                        String windowDump, boolean windowComplete,
                                        int displayId, String physicalId, String stableIdentity,
                                        boolean qualcommHealthy, boolean sfHealthy) {
        if (!activityComplete || activityDump == null || activityDump.trim().isEmpty()) {
            return new WorkspaceSnapshot(false, !activityComplete, displayId, physicalId, stableIdentity,
                    false, false, false, false, false, false, 0, 0, false, qualcommHealthy, sfHealthy);
        }
        String section = extractActivityDisplaySection(activityDump, displayId);
        if (section == null) {
            // Missing target display section in dumpsys must never be interpreted as a black screen.
            return new WorkspaceSnapshot(false, !windowComplete, displayId, physicalId, stableIdentity,
                    false, false, false, false, false, false, 0, 0, false, qualcommHealthy, sfHealthy);
        }

        boolean hasDesk = false;
        boolean deskVisible = false;
        boolean hasMinimizedDesk = false;
        boolean minimizedDeskVisible = false;
        boolean hasLauncher = false;
        boolean launcherVisible = false;
        int visibleAppTasks = 0;
        var visibleAppTaskIds = new java.util.LinkedHashSet<Integer>();

        TaskKind currentKind = TaskKind.NONE;
        int currentTaskIndent = -1;
        Integer currentTaskId = null;
        boolean currentTaskVisible = false;
        boolean currentTaskCounted = false;

        for (String line : section.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            Matcher taskMatcher = TASK_LINE.matcher(line);
            if (taskMatcher.find()) {
                int indent = taskMatcher.group(1).length();
                boolean isMinimized = MINIMIZED_DESK.matcher(trimmed).find();
                boolean isDeskRoot = !isMinimized && DESK_ROOT.matcher(trimmed).find();
                boolean isLauncher = SECONDARY_LAUNCHER.matcher(trimmed).find();
                boolean isHome = !isLauncher && HOME_TASK.matcher(trimmed).find();
                boolean lineVisible = lineIsVisible(trimmed);
                Integer parsedId = extractTaskId(trimmed);

                currentTaskIndent = indent;
                currentTaskId = parsedId;
                currentTaskVisible = lineVisible;
                currentTaskCounted = false;

                if (isMinimized) {
                    currentKind = TaskKind.MINIMIZED_DESK;
                    hasMinimizedDesk = true;
                    if (lineVisible) minimizedDeskVisible = true;
                } else if (isDeskRoot) {
                    currentKind = TaskKind.DESK_ROOT;
                    hasDesk = true;
                    if (lineVisible) deskVisible = true;
                } else if (isLauncher) {
                    currentKind = TaskKind.LAUNCHER;
                    hasLauncher = true;
                    if (lineVisible) launcherVisible = true;
                } else if (isHome) {
                    currentKind = TaskKind.HOME;
                } else {
                    currentKind = TaskKind.APP;
                    if (lineVisible) {
                        if (parsedId == null || visibleAppTaskIds.add(parsedId)) {
                            visibleAppTasks++;
                        }
                        currentTaskCounted = true;
                    }
                }
                continue;
            }

            boolean isMinChild = MINIMIZED_DESK.matcher(trimmed).find();
            boolean isDeskChild = !isMinChild && DESK_ROOT.matcher(trimmed).find();
            boolean isLauncherChild = SECONDARY_LAUNCHER.matcher(trimmed).find();
            boolean lineVisTrue = VISIBLE_TRUE.matcher(trimmed).find();
            boolean lineVisFalse = VISIBLE_FALSE.matcher(trimmed).find();

            if (isMinChild) {
                hasMinimizedDesk = true;
                if (lineVisTrue || (!lineVisFalse && currentTaskVisible)) minimizedDeskVisible = true;
            }
            if (isDeskChild) {
                hasDesk = true;
                if (currentKind == TaskKind.NONE || currentKind == TaskKind.APP) {
                    if (currentTaskCounted && currentKind == TaskKind.APP) {
                        if (currentTaskId != null) visibleAppTaskIds.remove(currentTaskId);
                        visibleAppTasks = Math.max(0, visibleAppTasks - 1);
                        currentTaskCounted = false;
                    }
                    currentKind = TaskKind.DESK_ROOT;
                }
                if (lineVisTrue || (!lineVisFalse && currentTaskVisible)) deskVisible = true;
            }
            if (isLauncherChild) {
                hasLauncher = true;
                if (currentKind == TaskKind.APP) {
                    if (currentTaskCounted && currentTaskIndent >= 0) {
                        if (currentTaskId != null) visibleAppTaskIds.remove(currentTaskId);
                        // Launcher activity inside its own container is not a user application task.
                        visibleAppTasks = Math.max(0, visibleAppTasks - 1);
                        currentTaskCounted = false;
                    }
                    currentKind = TaskKind.LAUNCHER;
                }
                if (lineVisTrue || (!lineVisFalse && currentTaskVisible)) launcherVisible = true;
            }
            if (lineVisTrue) {
                currentTaskVisible = true;
                if (currentKind == TaskKind.DESK_ROOT) deskVisible = true;
                if (currentKind == TaskKind.MINIMIZED_DESK) minimizedDeskVisible = true;
                if (currentKind == TaskKind.LAUNCHER) launcherVisible = true;
                if (currentKind == TaskKind.APP && !currentTaskCounted) {
                    if (currentTaskId == null || visibleAppTaskIds.add(currentTaskId)) {
                        visibleAppTasks++;
                    }
                    currentTaskCounted = true;
                }
            }
        }

        int d0VisibleApps = countVisibleAppTasks(extractActivityDisplaySection(activityDump, 0));
        boolean focused = windowComplete && parseFocusOnDisplay(windowDump, displayId);
        return new WorkspaceSnapshot(true, !windowComplete, displayId, physicalId, stableIdentity,
                hasDesk, deskVisible, hasMinimizedDesk, minimizedDeskVisible,
                hasLauncher, launcherVisible, visibleAppTasks, d0VisibleApps,
                focused, qualcommHealthy, sfHealthy, java.util.Set.copyOf(visibleAppTaskIds));
    }

    private static Integer extractTaskId(String line) {
        Matcher idMatcher = TASK_ID.matcher(line);
        if (!idMatcher.find()) return null;
        try { return Integer.parseInt(idMatcher.group(1)); }
        catch (NumberFormatException ignored) { return null; }
    }

    private static boolean lineIsVisible(String trimmed) {
        return VISIBLE_TRUE.matcher(trimmed).find() && !VISIBLE_FALSE.matcher(trimmed).find();
    }

    private static int countVisibleAppTasks(String section) {
        if (section == null || section.isEmpty()) return 0;
        int count = 0;
        var seenIds = new java.util.HashSet<Integer>();
        Integer currentId = null;
        TaskKind kind = TaskKind.NONE;
        boolean counted = false;
        for (String line : section.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            Matcher taskMatcher = TASK_LINE.matcher(line);
            if (taskMatcher.find()) {
                boolean isMin = MINIMIZED_DESK.matcher(trimmed).find();
                boolean isDesk = !isMin && DESK_ROOT.matcher(trimmed).find();
                boolean isLauncher = SECONDARY_LAUNCHER.matcher(trimmed).find();
                boolean isHome = !isLauncher && HOME_TASK.matcher(trimmed).find();
                currentId = extractTaskId(trimmed);
                counted = false;
                if (isMin) kind = TaskKind.MINIMIZED_DESK;
                else if (isDesk) kind = TaskKind.DESK_ROOT;
                else if (isLauncher) kind = TaskKind.LAUNCHER;
                else if (isHome) kind = TaskKind.HOME;
                else {
                    kind = TaskKind.APP;
                    if (lineIsVisible(trimmed)) {
                        if (currentId == null || seenIds.add(currentId)) count++;
                        counted = true;
                    }
                }
                continue;
            }
            if (kind == TaskKind.APP && SECONDARY_LAUNCHER.matcher(trimmed).find() && counted) {
                if (currentId != null) seenIds.remove(currentId);
                count = Math.max(0, count - 1);
                counted = false;
                kind = TaskKind.LAUNCHER;
                continue;
            }
            if (kind == TaskKind.APP && HOME_TASK.matcher(trimmed).find() && counted) {
                if (currentId != null) seenIds.remove(currentId);
                count = Math.max(0, count - 1);
                counted = false;
                kind = TaskKind.HOME;
                continue;
            }
            if (kind == TaskKind.APP && !counted && VISIBLE_TRUE.matcher(trimmed).find()) {
                if (currentId == null || seenIds.add(currentId)) count++;
                counted = true;
            }
        }
        return count;
    }

    private static String extractActivityDisplaySection(String activityDump, int displayId) {
        Matcher m = ACTIVITY_DISPLAY_SECTION.matcher(activityDump);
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
        if (start < 0) return null;
        String section = activityDump.substring(start, end);
        Matcher trail = TRAILING_DUMP_HEADER.matcher(section);
        if (trail.find()) {
            section = section.substring(0, trail.start());
        }
        return section;
    }

    private static String extractWindowDisplaySection(String windowDump, int displayId) {
        Matcher m = WINDOW_DISPLAY_SECTION.matcher(windowDump);
        int start = -1;
        int end = windowDump.length();
        while (m.find()) {
            String rawId = m.group(1) != null ? m.group(1) : m.group(2);
            int foundId;
            try { foundId = Integer.parseInt(rawId); }
            catch (NumberFormatException ignored) { continue; }
            if (start < 0) {
                if (foundId == displayId) start = m.start();
            } else {
                end = m.start();
                break;
            }
        }
        return start < 0 ? null : windowDump.substring(start, end);
    }

    static boolean parseFocusOnDisplay(String windowDump, int displayId) {
        if (windowDump == null || windowDump.isEmpty()) return false;
        Matcher inline = FOCUS_DISPLAY_INLINE.matcher(windowDump);
        while (inline.find()) {
            String idText = inline.group(1) != null ? inline.group(1) : inline.group(2);
            try {
                if (Integer.parseInt(idText) == displayId) {
                    String focus = inline.group(3);
                    if (focus != null && !"null".equalsIgnoreCase(focus)) return true;
                }
            } catch (NumberFormatException ignored) { }
        }
        String section = extractWindowDisplaySection(windowDump, displayId);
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
        DumpOutput activity = runDumpsys("activity", "activities");
        DumpOutput window = runDumpsys("window", "displays");
        return parseDumps(activity.text(), activity.complete(), window.text(), window.complete(),
                displayId, physicalId, stableIdentity, qualcommHealthy, sfHealthy);
    }

    private static DumpOutput runDumpsys(String service, String subcommand) {
        try {
            Process process = new ProcessBuilder("/system/bin/dumpsys", "-t", "2", service, subcommand)
                    .directory(new File("/data/local/tmp")).redirectErrorStream(true).start();
            FutureTask<DumpOutput> reader = new FutureTask<>(() -> {
                StringBuilder out = new StringBuilder();
                boolean truncated = false;
                try (var in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    char[] buf = new char[4096];
                    int read;
                    while ((read = in.read(buf)) >= 0) {
                        if (out.length() + read > MAX_DUMP_CHARS) {
                            int remaining = MAX_DUMP_CHARS - out.length();
                            if (remaining > 0) out.append(buf, 0, remaining);
                            truncated = true;
                            break;
                        }
                        out.append(buf, 0, read);
                    }
                }
                return new DumpOutput(out.toString(), !truncated);
            });
            Thread t = new Thread(reader, "dex-ws-dump");
            t.setDaemon(true);
            t.start();
            try {
                if (!process.waitFor(1800, TimeUnit.MILLISECONDS) || process.exitValue() != 0) {
                    return new DumpOutput("", false);
                }
                return reader.get(200, TimeUnit.MILLISECONDS);
            } finally {
                process.destroyForcibly();
            }
        } catch (Exception ignored) {
            return new DumpOutput("", false);
        }
    }
}
