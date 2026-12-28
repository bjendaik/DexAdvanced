package com.nhb.sda;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/** Shizuku constructs this Binder in the shell process. No Activity owns the deadline. */
public final class DisplayUserService extends IDisplayControl.Stub {
    private static final String ANY_WIRED_DISPLAY = "wired";
    private final HandlerThread thread = new HandlerThread("display-recovery");
    private final Handler handler;
    private final Context appContext;
    private final DisplayDetectionManager displays;
    private final SurfaceFlingerController surface = new SurfaceFlingerController();
    private final ExternalDisplayModeController mode;
    private final BrightnessController light;
    private RecoveryJournal journal;
    private AppPacingController.Backup pacing;
    private boolean pacingRestore;
    private boolean phoneDisplayRestore;
    private long phoneDisplayMissingSince = -1;
    private DisplaySafetyManager.State phoneTrial;
    private AppPacingController.Backup phoneBeforeTrial;
    private ModeSpec phoneTrialExternalMode;
    private RecoveryJournal.PhoneScale phoneScaleBackup;
    private AppPacingController.Backup externalPolicy;
    private SystemRefreshPolicy.Backup systemRefresh;
    private ExternalPacesetter.Codes pacingCodes;
    private ExternalPacesetter.Backup externalPacing;
    private boolean externalPacingRestore;
    private long confirmedDisplayMissingSince = -1;
    private DisplaySafetyManager.State state;
    private String qualcommSignature = "";
    private boolean qualcommRecoveryAttempted;
    private ExternalPacesetter.Backup pacingBeforeTrial;
    private SamsungHighRefresh.Session samsung;
    private SamsungHighRefresh.Backend activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
    private SamsungHighRefresh.Inspection lastSamsungInspection;
    private boolean legacyProviderReadOnly;
    private long samsungReconnectUntil;
    private long samsungApplyGraceUntil;
    private volatile boolean internalSamsungToggle;
    private volatile boolean pendingSamsungObserver;
    private final SamsungHighRefresh.SyncState highRefreshSync = new SamsungHighRefresh.SyncState();
    private boolean samsungBinderDenied;
    private final DexWorkspaceRecovery workspaceRecovery = new DexWorkspaceRecovery();
    private final HashSet<Integer> prevWirelessIds = new HashSet<>();
    private String prevTopologySig = "";
    private volatile boolean userChangingMode;
    private volatile boolean packageChangeInProgress;
    private String keepEventId = "";
    private boolean samsungRestore;
    private boolean samsungNeedsApply;
    private final Map<String, RecoveryJournal.Light> lights = new LinkedHashMap<>();
    private final HashSet<String> restoreLights = new HashSet<>();
    private final Map<String, Integer> lightDisplayIds = new LinkedHashMap<>();
    private final Map<String, RecoveryJournal.Scale> scaledDisplays = new LinkedHashMap<>();
    private long nextRollbackWrite;
    private String message = "";
    private String modeUnavailable = "";
    private boolean samsungApiAvailable;
    private IBinder shizuku;
    private final IBinder.DeathRecipient shizukuDeath = () -> requestRestoreOnDeath();
    private android.hardware.display.DisplayManager displayManager;
    private android.hardware.display.DisplayManager.DisplayListener panelWatcher;
    private android.database.ContentObserver samsungSettingsObserver;
    private final Runnable samsungObserverTask = () -> {
        if (!internalSamsungToggle) tick();
    };

    public DisplayUserService(Context context) {
        this.appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        displays = new DisplayDetectionManager(null);
        mode = new ExternalDisplayModeController(displays, surface);
        light = new BrightnessController(new DDCController(context), displays);
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> {
            try {
                if (android.os.Process.myUid() != 2000) {
                    throw new IllegalStateException("Chỉ hỗ trợ Shizuku khởi chạy bằng ADB (UID 2000)");
                }
                journal = new RecoveryJournal(context.getPackageName());
                phoneScaleBackup = journal.phoneScale();
                scaledDisplays.putAll(journal.externalScales());
                modeUnavailable = mode.unavailableReason();
                samsungApiAvailable = SamsungHighRefresh.available();
                pacingCodes = ExternalPacesetter.discover();
                externalPacing = journal.externalPacing();

                pacing = journal.pacing();
                externalPolicy = journal.externalPolicy();
                systemRefresh = journal.systemRefresh();
                pacingRestore = pacing != null;
                phoneDisplayRestore = pacing != null && !pacing.wiredDisplay().isEmpty();
                if (pacing == null && (externalPolicy != null || systemRefresh != null)) {
                    restoreExternalAndSystemPolicy();
                }
                registerPanelWatcher(context);
                highRefreshSync.resetRuntimeCache();
                registerSamsungObserver();
                state = journal.mode();
                qualcommSignature = journal.qualcommSignature();
                keepEventId = journal.keepEventId();
                samsung = journal.samsung();
                if (samsung != null) {
                    activeSamsungBackend = samsungApiAvailable
                            ? SamsungHighRefresh.Backend.SAMSUNG_BINDER
                            : SamsungHighRefresh.Backend.LEGACY_PROVIDER;
                }
                samsungRestore = samsung != null && !journal.samsungEnabled();
                samsungNeedsApply = samsung != null && !samsungRestore;
                externalPacingRestore = externalPacing != null
                        && (state == null || state.pending() || state.rollback() || samsungRestore);
                lights.putAll(journal.brightness());
                if (state != null && state.pending()) store(DisplaySafetyManager.rollback(state, false));
                restoreLights.addAll(lights.keySet());
                tick();
            } catch (Exception error) {
                journal = null;
                message = describe(error);
            }
        });
    }

    private final Runnable watchdog = this::tick;

    private void tick() {
        try {
            var screens = displays.list();
            if (pacing == null && (externalPolicy != null || systemRefresh != null)) {
                restoreExternalAndSystemPolicy();
            }
            long now = SystemClock.elapsedRealtime();
            boolean confirmedMissing = state != null && !state.rollback() && !state.pending()
                    && state.confirmed() != null && unique(screens, state.identity()) == null;
            if (!confirmedMissing) confirmedDisplayMissingSince = -1;
            else if (confirmedDisplayMissingSince < 0) confirmedDisplayMissingSince = now;
            boolean confirmedReconnecting = confirmedMissing && now - confirmedDisplayMissingSince < 3000;
            if (externalPacing != null && (externalPacingRestore
                    || unique(screens, externalPacing.identity()) == null && !confirmedReconnecting || samsungRestore
                    || state != null && (state.rollback() || state.pending()
                            && SystemClock.elapsedRealtime() >= state.deadline()))) {
                try { resetExternalPacing(); }
                catch (Exception pacingError) { message = describe(pacingError); }
            }
            if (pacing != null) try {
                if (!pacingRestore && phoneDisplayDisconnected(screens, now)) phoneDisplayRestore = true;
                if (phoneDisplayRestore) {
                    if (releasePacing(pacing.beforeWired())) {
                        message = "Đã đọc lại cấu hình độ phân giải và Hz trước khi dùng màn hình ngoài";
                    }
                } else if (phoneTrial != null && now >= phoneTrial.deadline()) {
                    settlePhoneTrial(false);
                    message = "Đã hết hạn; đã trả panel điện thoại về chính sách trước đó";
                } else if (pacingRestore || !phonePacing() && unique(screens, pacing.externalIdentity()) == null) {
                    releasePacing();
                } else {
                    boolean panelDrifted = !AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied());
                    boolean extDrifted = externalPolicy != null
                            && !AppPacingController.read(externalPolicy.panelPhysical()).equals(externalPolicy.applied());
                    if (panelDrifted || extDrifted) {
                        handlePacingDrift(screens, panelDrifted, extDrifted);
                    }
                }
            } catch (Exception pacingError) {
                message = describe(pacingError);
            }
            if (phoneScaleBackup != null) {
                try {
                    restorePhoneScale();
                    message = "Đã khôi phục cài đặt màn hình điện thoại";
                } catch (Exception error) {
                    message = describe(error);
                }
            }
            if (samsung != null) {
                var target = unique(screens, samsung.identity());
                if (samsungRestore) {
                    disableSamsung();
                } else if (!internalSamsungToggle) {
                    var hrInspect = inspectHighRefresh(false);
                    highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
                    highRefreshSync.observeRuntime(hrInspect.runtimeState());
                    boolean externalOff = (highRefreshSync.lastActionSource == SamsungHighRefresh.ActionSource.MULTISTAR
                            && highRefreshSync.multiStarConfigured == SamsungHighRefresh.SystemState.OFF)
                            || (highRefreshSync.lastActionSource != SamsungHighRefresh.ActionSource.DEX_ADVANCED
                                    && hrInspect.runtimeState() == SamsungHighRefresh.SystemState.OFF
                                    && now >= samsungApplyGraceUntil);
                    if (externalOff && now >= samsungApplyGraceUntil) {
                        clearStaleManagedSamsungSession();
                    } else if (target == null && !confirmedReconnecting && now >= samsungReconnectUntil) {
                        samsungNeedsApply = true;
                    } else if (target != null && samsungNeedsApply && !confirmedReconnecting
                            && screens.stream().filter(DisplayDetectionManager.Screen::external).count() == 1) {
                        if (!verifiedSamsung(target)) {
                            var backend = activeSamsungBackend != SamsungHighRefresh.Backend.UNKNOWN
                                    ? activeSamsungBackend : hrInspect.backend();
                            internalSamsungToggle = true;
                            try {
                                SamsungHighRefresh.setWithBackend(appContext, backend, true);
                            } finally {
                                internalSamsungToggle = false;
                                flushPendingSamsungObserver();
                            }
                        }
                        samsungNeedsApply = false;
                        samsungReconnectUntil = now + 15_000;
                    }
                }
            }
            if (state != null) {
                var screen = unique(screens, state.identity());
                boolean waitingForQualcomm = state.pending() && !qualcommSignature.isEmpty()
                        && SystemClock.elapsedRealtime() < state.deadline();
                if (!state.rollback() && (screen == null && !waitingForQualcomm && !confirmedReconnecting || samsungRestore
                        || state.pending() && !ownsSamsungDisplay(state.identity()) && !WiredDexController.desktopActive())) {
                    store(DisplaySafetyManager.rollback(state, true));
                } else if (state.pending() && SystemClock.elapsedRealtime() >= state.deadline()) {
                    store(DisplaySafetyManager.rollback(state, false));
                }
                if (state.rollback() && screen != null) restoreMode(screen);
                else if (state.rollback() && screen == null) {
                    mode.clear();
                    store(null);
                    message = "Màn hình đã ngắt; đã gỡ yêu cầu mode tạm thời";
                }
            }
            if (state == null || !state.pending()) {
                for (var lightBackup : new ArrayList<>(lights.values())) {
                    var screen = unique(screens, lightBackup.identity());
                    if (screen == null || changedLightConnection(screen)) restoreLights.add(lightBackup.identity());
                    if (screen != null && restoreLights.contains(lightBackup.identity())) {
                        try { restoreBrightness(screen, lightBackup); }
                        catch (Exception e) { message = describe(e); }
                    }
                }
            }
            var wiredScreens = new ArrayList<DisplayDetectionManager.Screen>();
            var currentWirelessIds = new HashSet<Integer>();
            int totalExternal = 0;
            var sigParts = new ArrayList<String>();
            for (var screen : screens) {
                if (!screen.external()) continue;
                totalExternal++;
                if (screen.wired()) wiredScreens.add(screen);
                if (screen.wireless()) currentWirelessIds.add(screen.id);
                sigParts.add(screen.id + ":" + screen.type + ":" + screen.identity);
            }
            java.util.Collections.sort(sigParts);
            String topologySig = String.join(",", sigParts);
            boolean topologyChanged = false;
            boolean wirelessDisconnected = false;
            if (!workspaceRecovery.isTopologySuppressed(now)) {
                if (prevTopologySig.isEmpty() && prevWirelessIds.isEmpty()) {
                    prevTopologySig = topologySig;
                    prevWirelessIds.addAll(currentWirelessIds);
                    topologyChanged = !wiredScreens.isEmpty();
                } else if (!prevTopologySig.equals(topologySig)) {
                    topologyChanged = true;
                    for (int prevId : prevWirelessIds) {
                        if (!currentWirelessIds.contains(prevId)) {
                            wirelessDisconnected = true;
                            break;
                        }
                    }
                    prevTopologySig = topologySig;
                    prevWirelessIds.clear();
                    prevWirelessIds.addAll(currentWirelessIds);
                    if (wiredScreens.isEmpty()) {
                        workspaceRecovery.onWiredDisconnected();
                    } else if (wiredScreens.size() == 1 && wiredScreens.get(0).identityVerified) {
                        workspaceRecovery.onTopologyChanged(now, wiredScreens.get(0).identity, wirelessDisconnected);
                    }
                }
            }
            maybeRecoverWiredWorkspace(screens, totalExternal, wiredScreens, topologyChanged, wirelessDisconnected, now);
        } catch (Exception error) {
            message = describe(error);
        } finally {
            schedule();
        }
    }

    private void refreshTopologyBaseline(java.util.List<DisplayDetectionManager.Screen> screens) {
        var currentWirelessIds = new HashSet<Integer>();
        var sigParts = new ArrayList<String>();
        for (var screen : screens) {
            if (!screen.external()) continue;
            if (screen.wireless()) currentWirelessIds.add(screen.id);
            sigParts.add(screen.id + ":" + screen.type + ":" + screen.identity);
        }
        java.util.Collections.sort(sigParts);
        prevTopologySig = String.join(",", sigParts);
        prevWirelessIds.clear();
        prevWirelessIds.addAll(currentWirelessIds);
    }

    private void maybeRecoverWiredWorkspace(java.util.List<DisplayDetectionManager.Screen> screens,
                                            int totalExternal,
                                            java.util.List<DisplayDetectionManager.Screen> wiredScreens,
                                            boolean topologyChanged,
                                            boolean wirelessDisconnected,
                                            long now) {
        if (internalSamsungToggle || workspaceRecovery.isRecoveryActive()
                || workspaceRecovery.isTopologySuppressed(now)) return;
        boolean hasSingleWired = wiredScreens.size() == 1 && totalExternal == 1;
        boolean shouldInspect = hasSingleWired && (workspaceRecovery.isWatching(now)
                || wirelessDisconnected
                || (topologyChanged && !workspaceRecovery.sawHealthyWorkspace));
        if (!shouldInspect) return;

        var wired = wiredScreens.get(0);
        boolean qualcommApi = QualcommModeController.available();
        boolean trialPending = (state != null && state.pending()) || phoneTrial != null;
        boolean rollbackOrRecovering = (state != null && state.rollback()) || samsungRestore
                || externalPacingRestore || pacingRestore || phoneDisplayRestore
                || phoneScaleBackup != null;
        boolean topologyStable = workspaceRecovery.isTopologyStable(now);
        boolean recentModeAction = workspaceRecovery.isRecentModeAction(now);

        if (!qualcommApi) {
            workspaceRecovery.evaluate(now,
                    new DexWorkspaceRecovery.WorkspaceSnapshot(true, false, wired.id, wired.physical, wired.identity,
                            false, false, false, false, false, false, 0, 0, false, false, false),
                    new DexWorkspaceRecovery.SafetyGates(false, true, wiredScreens.size(), totalExternal,
                            wired.identityVerified, topologyStable, trialPending, rollbackOrRecovering,
                            packageChangeInProgress, userChangingMode, recentModeAction, false, false, false));
            return;
        }
        if (workspaceRecovery.inCooldown(now)) {
            return;
        }
        if (trialPending || rollbackOrRecovering || packageChangeInProgress || userChangingMode || recentModeAction
                || !wired.identityVerified || !topologyStable) {
            if (!workspaceRecovery.isWatching(now) && !wirelessDisconnected) return;
            workspaceRecovery.evaluate(now,
                    new DexWorkspaceRecovery.WorkspaceSnapshot(true, false, wired.id, wired.physical, wired.identity,
                            false, false, false, false, false, false, 0, 0, false, false, false),
                    new DexWorkspaceRecovery.SafetyGates(true, true, wiredScreens.size(), totalExternal,
                            wired.identityVerified, topologyStable, trialPending, rollbackOrRecovering,
                            packageChangeInProgress, userChangingMode, recentModeAction, true, false, false));
            return;
        }

        // Check Samsung Resolution Unlock state without modifying MultiStar or auto-enabling if user turned it off.
        boolean samsungSession = samsung != null && !samsungRestore;
        var hrInspect = inspectHighRefresh(false);
        highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
        highRefreshSync.observeRuntime(hrInspect.runtimeState());
        SamsungHighRefresh.SystemState sysState = highRefreshSync.effectiveState(samsungSession);
        boolean samsungUnlockActive = sysState == SamsungHighRefresh.SystemState.ON || samsungSession;

        QualcommModeController composer;
        ModeSpec originalTiming = null;
        java.util.List<QualcommModeController.Timing> timings = java.util.List.of();
        String signature = "";
        boolean qualcommHealthy = false;
        try {
            composer = QualcommModeController.open();
            if (composer.connected()) {
                originalTiming = composer.currentTiming();
                timings = composer.timings();
                signature = QualcommModeController.signature(timings);
                qualcommHealthy = originalTiming != null && !signature.isEmpty();
            }
        } catch (Exception ignored) {
            composer = null;
        }
        ModeSpec sfTiming = wired.physical.isEmpty() ? null : surface.activeMode(wired.physical);
        boolean sfHealthy = sfTiming != null && (originalTiming == null || sfTiming.near(originalTiming));

        var sfPolicy = ExternalPacesetter.state(surface.scheduler());
        String ownForced = externalPacing != null && !externalPacingRestore ? externalPacing.physical() : "";
        boolean foreignPacesetter = sfPolicy != null && !sfPolicy.forced().isEmpty()
                && !sfPolicy.forced().equals(ownForced);

        var gates = new DexWorkspaceRecovery.SafetyGates(
                true, true, wiredScreens.size(), totalExternal,
                wired.identityVerified, topologyStable, trialPending, rollbackOrRecovering,
                packageChangeInProgress, userChangingMode, recentModeAction, samsungUnlockActive,
                foreignPacesetter, qualcommHealthy && composer != null);
        var snap = DexWorkspaceRecovery.inspectLive(
                wired.id, wired.physical, wired.identity, qualcommHealthy, sfHealthy);
        var decision = workspaceRecovery.evaluate(now, snap, gates);
        if (decision.action() != DexWorkspaceRecovery.Action.RECOVER || originalTiming == null || composer == null) {
            return;
        }

        executeTwoStageWorkspaceRecovery(wired.identity, composer, originalTiming, timings, signature);
    }

    private void executeTwoStageWorkspaceRecovery(String stableIdentity,
                                                  QualcommModeController composer,
                                                  ModeSpec originalTiming,
                                                  java.util.List<QualcommModeController.Timing> timings,
                                                  String signature) {
        var modeSpecs = new ArrayList<ModeSpec>(timings.size());
        for (var timing : timings) modeSpecs.add(timing.mode());
        ModeSpec intermediate = DexWorkspaceRecovery.selectIntermediateMode(originalTiming, modeSpecs);
        if (intermediate == null
                || QualcommModeController.resolveMatchingTiming(timings, intermediate, signature) == null) {
            String skipReason = "Không có mode trung gian cùng độ phân giải hợp lệ cho "
                    + originalTiming.width() + " × " + originalTiming.height()
                    + " · " + RefreshRateMonitor.hz(originalTiming.hz()) + " Hz";
            workspaceRecovery.skipBeforeSwitch(SystemClock.elapsedRealtime(), skipReason);
            message = skipReason;
            return;
        }

        var prevPacing = (externalPacing != null && !externalPacingRestore
                && stableIdentity.equals(externalPacing.identity())) ? externalPacing : null;
        long graceEnd = SystemClock.elapsedRealtime() + 25_000L;
        samsungReconnectUntil = Math.max(samsungReconnectUntil, graceEnd);
        samsungApplyGraceUntil = Math.max(samsungApplyGraceUntil, graceEnd);
        internalSamsungToggle = true;
        workspaceRecovery.beginTwoStage(originalTiming, intermediate);

        boolean wsRecovered = false;
        boolean appsRecovered = false;
        boolean origRestored = false;
        boolean pacingRestored = prevPacing == null;
        boolean mayHaveChangedHardware = false;
        boolean rollbackAttempted = false;
        ModeSpec observed = originalTiming;
        String detail = "";
        String failure = "";
        DexWorkspaceRecovery.Stage finalStage = DexWorkspaceRecovery.Stage.FAILED;
        DexWorkspaceRecovery.AppRecoveryStatus appStatus = DexWorkspaceRecovery.AppRecoveryStatus.UNVERIFIED;

        try {
            // Stage 5-6: Switch to intermediate physical mode and verify Qualcomm + SF actually moved.
            mayHaveChangedHardware = true;
            composer.reconnectTo(intermediate, signature);
            workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.VERIFYING_INTERMEDIATE,
                    "Verifying intermediate timing " + intermediate.encode(), null);
            ModeSpec verifiedInter = waitForWorkspaceRecoveryTiming(stableIdentity, intermediate, 4_500L);
            if (verifiedInter == null) {
                observed = readCurrentQualcommTimingSafe(composer);
                origRestored = observed != null && observed.near(originalTiming);
                if (!origRestored) {
                    rollbackAttempted = true;
                    workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.RESTORING_ORIGINAL,
                            "Intermediate timing unverified; attempting bounded rollback to original timing", observed);
                    ModeSpec cleanupTiming = restoreOriginalTimingSafe(composer, stableIdentity, originalTiming, signature);
                    if (cleanupTiming != null) {
                        observed = cleanupTiming;
                        origRestored = true;
                    } else {
                        observed = readCurrentQualcommTimingSafe(composer);
                    }
                }
                if (origRestored && prevPacing != null) {
                    pacingRestored = restorePacingAfterRecovery(stableIdentity, prevPacing);
                }
                failure = "Chưa xác minh được tín hiệu trung gian " + formatMode(intermediate);
                detail = origRestored
                        ? failure + "; đã khôi phục timing gốc " + formatMode(originalTiming)
                        : failure + "; chưa xác minh lại timing gốc";
                workspaceRecovery.finishTwoStage(SystemClock.elapsedRealtime(), DexWorkspaceRecovery.Stage.FAILED,
                        false, false, origRestored, pacingRestored, observed, detail, failure);
                message = detail;
                return;
            }
            observed = verifiedInter;

            // Stage 7: Wait for Desk root task and SecondaryLauncher to recover at intermediate timing.
            workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.VERIFYING_INTERMEDIATE_WORKSPACE,
                    "Verifying DeX workspace at intermediate timing " + intermediate.encode(), verifiedInter);
            DexWorkspaceRecovery.WorkspaceSnapshot interSnap =
                    waitForWorkspaceHealthy(stableIdentity, intermediate, 5_000L);
            boolean interWsOk = interSnap != null && interSnap.isWorkspaceHealthy();
            appStatus = workspaceRecovery.evaluateAppRecovery(interSnap);
            appsRecovered = appStatus == DexWorkspaceRecovery.AppRecoveryStatus.ALL
                    || appStatus == DexWorkspaceRecovery.AppRecoveryStatus.EMPTY_BASELINE;
            if (!interWsOk) {
                // Bounded cleanup back to original timing; never pretend workspace recovered.
                rollbackAttempted = true;
                workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.RESTORING_ORIGINAL,
                        "Intermediate workspace unhealthy; restoring original timing", verifiedInter);
                ModeSpec cleanupTiming = restoreOriginalTimingSafe(composer, stableIdentity, originalTiming, signature);
                observed = cleanupTiming != null ? cleanupTiming : readCurrentQualcommTimingSafe(composer);
                origRestored = cleanupTiming != null;
                if (origRestored && prevPacing != null) {
                    pacingRestored = restorePacingAfterRecovery(stableIdentity, prevPacing);
                }
                failure = "Workspace chưa phục hồi ở mode trung gian " + formatMode(intermediate);
                detail = origRestored
                        ? failure + "; đã khôi phục timing gốc " + formatMode(originalTiming)
                        : failure + "; chưa xác minh lại timing gốc";
                workspaceRecovery.finishTwoStage(SystemClock.elapsedRealtime(), DexWorkspaceRecovery.Stage.FAILED,
                        false, false, origRestored, pacingRestored, observed, detail, failure);
                message = detail;
                return;
            }
            wsRecovered = true;

            // Stage 8-9: Restore original physical timing and verify both timing and workspace.
            rollbackAttempted = true;
            workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.RESTORING_ORIGINAL,
                    "Restoring original timing " + originalTiming.encode(), verifiedInter);
            ModeSpec verifiedOrig = restoreOriginalTimingSafe(composer, stableIdentity, originalTiming, signature);
            if (verifiedOrig == null) {
                observed = readCurrentQualcommTimingSafe(composer);
                failure = "Workspace đã phục hồi ở " + formatMode(intermediate)
                        + " nhưng chưa khôi phục được timing gốc " + formatMode(originalTiming);
                detail = failure;
                workspaceRecovery.finishTwoStage(SystemClock.elapsedRealtime(), DexWorkspaceRecovery.Stage.PARTIAL,
                        true, appsRecovered, false, false, observed, detail, failure);
                message = detail;
                return;
            }
            origRestored = true;
            observed = verifiedOrig;

            workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.VERIFYING_ORIGINAL,
                    "Verifying DeX workspace at original timing " + originalTiming.encode(), verifiedOrig);
            DexWorkspaceRecovery.WorkspaceSnapshot finalSnap =
                    waitForWorkspaceHealthy(stableIdentity, originalTiming, 4_000L);
            wsRecovered = finalSnap != null && finalSnap.isWorkspaceHealthy();
            appStatus = workspaceRecovery.evaluateAppRecovery(finalSnap);
            appsRecovered = appStatus == DexWorkspaceRecovery.AppRecoveryStatus.ALL
                    || appStatus == DexWorkspaceRecovery.AppRecoveryStatus.EMPTY_BASELINE;

            // Stage 10: Restore External Pacesetter ownership only if previously managed by DexAdvanced.
            if (prevPacing != null) {
                workspaceRecovery.updateStage(DexWorkspaceRecovery.Stage.RESTORING_PACING,
                        "Restoring External Pacesetter ownership", verifiedOrig);
                pacingRestored = restorePacingAfterRecovery(stableIdentity, prevPacing);
            }

            if (wsRecovered && origRestored && pacingRestored && appsRecovered) {
                finalStage = DexWorkspaceRecovery.Stage.COMPLETED;
                detail = "Đã tự động phục hồi phiên DeX có dây (" + formatMode(originalTiming)
                        + " → " + formatMode(intermediate) + " → " + formatMode(originalTiming) + ")";
            } else if (!wsRecovered) {
                finalStage = DexWorkspaceRecovery.Stage.FAILED;
                failure = "Đã khôi phục timing gốc nhưng workspace DeX vẫn chưa ổn định";
                detail = failure;
            } else if (!appsRecovered) {
                finalStage = DexWorkspaceRecovery.Stage.PARTIAL;
                failure = "Đã phục hồi workspace và timing gốc nhưng ứng dụng chỉ khôi phục "
                        + workspaceRecovery.recoveredAppCount + "/" + workspaceRecovery.baselineAppCount
                        + " (" + appStatus.name() + ")";
                detail = failure;
            } else {
                finalStage = DexWorkspaceRecovery.Stage.PARTIAL;
                failure = "Đã phục hồi workspace và timing gốc nhưng chưa khôi phục nguồn nhịp ngoài";
                detail = failure;
            }
        } catch (Exception error) {
            observed = readCurrentQualcommTimingSafe(composer);
            origRestored = observed != null && observed.near(originalTiming);
            if (mayHaveChangedHardware && !origRestored && !rollbackAttempted) {
                ModeSpec cleanupTiming = restoreOriginalTimingSafe(composer, stableIdentity, originalTiming, signature);
                if (cleanupTiming != null) {
                    observed = cleanupTiming;
                    origRestored = true;
                } else {
                    observed = readCurrentQualcommTimingSafe(composer);
                }
            }
            if (origRestored && prevPacing != null && !pacingRestored) {
                pacingRestored = restorePacingAfterRecovery(stableIdentity, prevPacing);
            }
            failure = describe(error);
            detail = "Không thể tự động phục hồi phiên DeX · " + failure
                    + (origRestored ? " (đã khôi phục timing gốc)" : "");
            finalStage = (wsRecovered && !origRestored)
                    ? DexWorkspaceRecovery.Stage.PARTIAL
                    : DexWorkspaceRecovery.Stage.FAILED;
        } finally {
            if (workspaceRecovery.isRecoveryActive()) {
                workspaceRecovery.finishTwoStage(SystemClock.elapsedRealtime(), finalStage,
                        wsRecovered, appsRecovered, origRestored, pacingRestored, observed, detail, failure);
            }
            try { refreshTopologyBaseline(displays.list()); } catch (Exception ignored) { }
            workspaceRecovery.suppressInternalTopology(
                    SystemClock.elapsedRealtime() + DexWorkspaceRecovery.INTERNAL_EVENT_GRACE_MS);
            internalSamsungToggle = false;
            flushPendingSamsungObserver();
        }
        message = detail;
    }

    private ModeSpec restoreOriginalTimingSafe(QualcommModeController composer,
                                               String stableIdentity,
                                               ModeSpec originalTiming,
                                               String signature) {
        try {
            if (composer == null || !composer.connected()) return null;
            var screens = displays.list();
            var target = unique(screens, stableIdentity);
            if (target == null || !target.wired() || !target.identityVerified) return null;
            var currentTimings = composer.timings();
            if (QualcommModeController.resolveMatchingTiming(currentTimings, originalTiming, signature) == null) {
                return null;
            }
            composer.reconnectTo(originalTiming, signature);
            return waitForWorkspaceRecoveryTiming(stableIdentity, originalTiming, 4_500L);
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean restorePacingAfterRecovery(String stableIdentity, ExternalPacesetter.Backup prevPacing) {
        try {
            var reconnected = unique(displays.list(), stableIdentity);
            if (reconnected == null || reconnected.physical.isEmpty()) return false;
            var afterPolicy = ExternalPacesetter.state(surface.scheduler());
            if (afterPolicy != null && reconnected.physical.equals(afterPolicy.forced())) return true;
            forceExternalPacing(reconnected, prevPacing.rate());
            var verified = ExternalPacesetter.state(surface.scheduler());
            return verified != null && reconnected.physical.equals(verified.forced());
        } catch (Exception ignored) {
            return false;
        }
    }

    private ModeSpec readCurrentQualcommTimingSafe(QualcommModeController composer) {
        try {
            return composer.connected() ? composer.currentTiming() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String formatMode(ModeSpec mode) {
        return mode == null ? "—" : mode.width() + " × " + mode.height() + " · " + RefreshRateMonitor.hz(mode.hz()) + " Hz";
    }

    private ModeSpec waitForWorkspaceRecoveryTiming(String identity, ModeSpec expected, long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            var target = unique(displays.list(), identity);
            if (target != null && !target.physical.isEmpty()) {
                try {
                    ModeSpec qTiming = QualcommModeController.open().currentTiming();
                    ModeSpec sfTiming = surface.activeMode(target.physical);
                    if (qTiming != null && sfTiming != null && qTiming.near(expected) && sfTiming.near(expected)) {
                        return qTiming;
                    }
                } catch (Exception ignored) { }
            }
            SystemClock.sleep(150);
        } while (SystemClock.elapsedRealtime() < end);
        return null;
    }

    private DexWorkspaceRecovery.WorkspaceSnapshot waitForWorkspaceHealthy(String identity,
                                                                           ModeSpec expectedTiming,
                                                                           long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        DexWorkspaceRecovery.WorkspaceSnapshot latest = null;
        do {
            var target = unique(displays.list(), identity);
            if (target != null && !target.physical.isEmpty()) {
                boolean qOk = false;
                boolean sfOk = false;
                try {
                    ModeSpec qTiming = QualcommModeController.open().currentTiming();
                    ModeSpec sfTiming = surface.activeMode(target.physical);
                    qOk = qTiming != null && qTiming.near(expectedTiming);
                    sfOk = sfTiming != null && sfTiming.near(expectedTiming);
                } catch (Exception ignored) { }
                latest = DexWorkspaceRecovery.inspectLive(target.id, target.physical, identity, qOk, sfOk);
                if (latest.isWorkspaceHealthy() && qOk && sfOk) return latest;
            }
            SystemClock.sleep(500);
        } while (SystemClock.elapsedRealtime() < end);
        return latest;
    }

    private void schedule() {
        handler.removeCallbacks(watchdog);
        if (journal == null) return;
        long now = SystemClock.elapsedRealtime();
        boolean owned = hasOwnedChanges();
        boolean watchWorkspace = workspaceRecovery.isWatching(now);
        if (owned || watchWorkspace) {
            long delay = 2000;
            if (owned) {
                delay = state != null && state.pending()
                        ? Math.max(0, Math.min(500, state.deadline() - now)) : 2000;
                if (pacing != null && !phonePacing() && !pacingRestore) delay = Math.min(delay, 700);
                if (phoneTrial != null) delay = Math.min(delay, Math.max(0,
                        Math.min(500, phoneTrial.deadline() - now)));
            }
            if (watchWorkspace) {
                long watchDelay = workspaceRecovery.stage == DexWorkspaceRecovery.Stage.DEBOUNCING ? 500 : 1000;
                delay = owned ? Math.min(delay, watchDelay) : watchDelay;
            }
            handler.postDelayed(watchdog, delay);
        }
    }

    private static DisplayDetectionManager.Screen unique(
            java.util.List<DisplayDetectionManager.Screen> screens, String identity) {
        DisplayDetectionManager.Screen match = null;
        for (var screen : screens) {
            if (screen.external() && identity.equals(screen.identity)) {
                if (match != null) return null;
                match = screen;
            }
        }
        return match;
    }

    private void restoreMode(DisplayDetectionManager.Screen screen) throws Exception {
        if (!qualcommSignature.isEmpty()) {
            restoreQualcomm(screen);
            return;
        }
        ModeSpec destination = DisplaySafetyManager.rollbackPreference(state);
        if (mode.preferred(screen.id) != null && destination != null) {
            mode.clear();
            store(DisplaySafetyManager.rollback(state, true));
            message = "Bên khác đổi mode; đã gỡ yêu cầu tạm của ứng dụng";
            return;
        }
        if (SystemClock.elapsedRealtime() >= nextRollbackWrite) {
            nextRollbackWrite = SystemClock.elapsedRealtime() + 1500;
            mode.set(screen.id, screen.identity, destination);
        }
        if (mode.verified(screen, DisplaySafetyManager.rollbackActive(state))) {
            store(DisplaySafetyManager.settled(state));
            message = "Đã xác minh mode sau khi khôi phục";
        } else {
            message = "Đã gửi yêu cầu khôi phục; đang chờ Android xác minh mode";
        }
    }

    private void restoreQualcomm(DisplayDetectionManager.Screen screen) throws Exception {
        ModeSpec target = DisplaySafetyManager.rollbackActive(state);
        if (verifiedManual(screen, target)) {
            restoreQualcommSettled(screen);
            return;
        }
        if (qualcommRecoveryAttempted) {
            store(null);
            message = "Chưa xác minh được mode cũ; High Refresh vẫn bật";
            return;
        }
        qualcommRecoveryAttempted = true;
        QualcommModeController.open().reconnectTo(target, qualcommSignature);
        message = "Đã yêu cầu khôi phục mode Qualcomm; đang chờ xác minh";
    }

    private void restoreQualcommSettled(DisplayDetectionManager.Screen screen) throws Exception {
        var previousPacing = pacingBeforeTrial;
        var settled = DisplaySafetyManager.settled(state);
        store(settled);
        pacingBeforeTrial = null;
        if (settled != null && previousPacing != null && previousPacing.identity().equals(screen.identity)) {
            forceExternalPacing(screen, previousPacing.rate());
        }
        qualcommRecoveryAttempted = false;
        message = "Đã xác minh mode Qualcomm sau khi khôi phục";
    }

    private ExternalDisplayModeController.ModeVerification verifyBackend(
            DisplayDetectionManager.Screen screen, ModeSpec expected, boolean useQualcomm,
            boolean requireExternalPacing) {
        if (screen == null || expected == null) {
            return new ExternalDisplayModeController.ModeVerification(
                    ExternalDisplayModeController.VerifyStatus.UNREADABLE, false, false, false, false,
                    "Missing screen or expected mode");
        }
        if (useQualcomm) {
            try {
                var composer = QualcommModeController.open();
                boolean connected = composer.connected();
                ModeSpec qTiming = connected ? composer.currentTiming() : null;
                ModeSpec sfTiming = surface.activeMode(screen.physical);
                ModeSpec androidTiming = ModeSpec.of(screen.active);
                String pacingSource = "";
                String pacingForced = "";
                if (requireExternalPacing) {
                    var sched = ExternalPacesetter.state(surface.scheduler());
                    if (sched != null) {
                        pacingSource = sched.source();
                        pacingForced = sched.forced();
                    }
                }
                return ExternalDisplayModeController.verifyQualcomm(
                        expected, screen.wired(), screen.physical,
                        connected, qTiming, sfTiming, androidTiming,
                        requireExternalPacing, pacingSource, pacingForced);
            } catch (Exception ignored) {
                return new ExternalDisplayModeController.ModeVerification(
                        ExternalDisplayModeController.VerifyStatus.UNREADABLE, false, false, false, false,
                        "Qualcomm read error");
            }
        }
        boolean dmOk = mode.verified(screen, expected);
        ModeSpec sfTiming = screen.wired() ? surface.activeMode(screen.physical) : ModeSpec.of(screen.active);
        boolean sfMatch = expected.near(sfTiming);
        boolean androidMatch = expected.near(ModeSpec.of(screen.active));
        return new ExternalDisplayModeController.ModeVerification(
                dmOk ? ExternalDisplayModeController.VerifyStatus.VERIFIED
                        : ExternalDisplayModeController.VerifyStatus.MISMATCH,
                dmOk, sfMatch, androidMatch, !requireExternalPacing,
                dmOk ? "" : "DisplayManager verification failed");
    }

    private boolean verifiedManual(DisplayDetectionManager.Screen screen, ModeSpec expected) {
        return verifyBackend(screen, expected, !qualcommSignature.isEmpty(), false).ok();
    }

    private boolean changedLightConnection(DisplayDetectionManager.Screen screen) {
        return lightDisplayIds.getOrDefault(screen.identity, screen.id) != screen.id;
    }

    private void restoreBrightness(DisplayDetectionManager.Screen screen, RecoveryJournal.Light lightBackup) throws Exception {
        var reading = light.read(screen);
        if (!reading.source().equals(lightBackup.source())) {
            throw new IllegalStateException("Chưa khôi phục độ sáng do đường điều khiển đã thay đổi");
        }
        if (!RecoveryJournal.Light.same(reading.value(), lightBackup.value())) {
            if (lightBackup.applied() == null) {
                throw new IllegalStateException("Legacy brightness ownership is unknown. Restore the original brightness on the monitor.");
            }
            if (lightBackup.owns(reading.value())) light.write(screen, reading, lightBackup.value());
        }
        var updated = new LinkedHashMap<>(lights);
        updated.remove(lightBackup.identity());
        journal.saveBrightness(updated);
        lights.remove(lightBackup.identity());
        lightDisplayIds.remove(lightBackup.identity());
        restoreLights.remove(lightBackup.identity());
        if (state == null || !state.rollback()) message = "Đã xác minh độ sáng sau khi khôi phục";
    }

    private void store(DisplaySafetyManager.State value) throws Exception {
        store(value, "");
    }

    private void store(DisplaySafetyManager.State value, String newKeepEventId) throws Exception {
        requireJournal();
        String eventId = value == null || value.pending() || value.rollback() ? ""
                : (newKeepEventId != null ? newKeepEventId : "");
        journal.save(value, value == null ? "" : qualcommSignature, eventId);
        state = value;
        keepEventId = eventId;
        if (value == null) {
            qualcommSignature = "";
            pacingBeforeTrial = null;
            qualcommRecoveryAttempted = false;
        }
    }

    private void requireJournal() {
        if (journal == null) throw new IllegalStateException("Không có nhật ký phục hồi khả dụng");
    }

    private Bundle work(Callable<Bundle> callable) {
        FutureTask<Bundle> task = new FutureTask<>(() -> {
            Bundle result;
            try {
                result = callable.call();
            } catch (Exception error) {
                message = describe(error);
                result = response(false, message);
            } finally {
                schedule();
            }
            result.putBoolean("ownedChanges", hasOwnedChanges());
            return result;
        });
        handler.post(task);
        try {
            return task.get();
        } catch (Exception error) {
            return response(false, describe(error));
        }
    }

    @Override public Bundle status(boolean diagnostics) {
        return work(() -> {
            Bundle out = response(true, message);
            out.putInt("uid", android.os.Process.myUid());
            out.putAll(DeviceMetrics.read());
            out.putBoolean("journal", journal != null);
            out.putString("modeUnavailable", modeUnavailable);
            var screens = displays.list();
            var panel = phonePanel(screens);
            var external = screens.stream().filter(DisplayDetectionManager.Screen::external)
                    .collect(java.util.stream.Collectors.toList());
            String extPhysical = external.size() == 1 ? external.get(0).physical : "";
            String phonePhysical = panel != null ? panel.physical : "";
            String ownForcedPhysical = externalPacing != null && !externalPacingRestore ? externalPacing.physical() : "";
            boolean qualcommApi = QualcommModeController.available();
            boolean phonePanelOk = canUsePhonePanel(panel);
            boolean pendingModeSwitch = state != null && state.pending();
            var sfStatus = pendingModeSwitch
                    ? new SurfaceFlingerController.PacesetterStatus(
                            SurfaceFlingerController.PacesetterOwnership.UNKNOWN, "", "",
                            DisplayCapability.PacingSource.NONE)
                    : surface.inspect(surface.scheduler(), ownForcedPhysical, extPhysical, phonePhysical);
            var sfOwnership = sfStatus.ownership();
            var capability = DisplayCapability.classify(modeUnavailable.isEmpty(), samsungApiAvailable,
                    qualcommApi, pacingCodes != null, phonePanelOk, sfOwnership);
            boolean legacyPacingSupported = DisplayCapability.shouldUseLegacyPhonePacing(
                    pacingCodes != null, modeUnavailable.isEmpty(), samsungApiAvailable, qualcommApi, phonePanelOk);
            boolean legacyExternalActive = pacing != null && !pacingRestore && !phonePacing()
                    && verifiedExternalPhonePacing(panel);
            boolean legacyHighRefresh = legacyExternalActive;
            DisplayCapability.PacingSource pacingSource = DisplayCapability.PacingSource.NONE;
            String pacingOwnership = "NONE";
            boolean pacingExternal = false;
            int syncedPacingRate = 0;
            if (externalPacing != null && !externalPacingRestore) {
                pacingSource = DisplayCapability.PacingSource.EXTERNAL_MONITOR;
                pacingOwnership = "MANAGED";
                syncedPacingRate = externalPacing.rate();
            } else if (pacing != null && !pacingRestore) {
                pacingSource = DisplayCapability.PacingSource.PHONE_PANEL;
                pacingOwnership = "MANAGED";
                syncedPacingRate = legacyExternalActive ? pacing.appHz() : 0;
            } else if (sfOwnership == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
                pacingOwnership = "EXTERNAL";
                pacingExternal = true;
                pacingSource = sfStatus.foreignSource();
                if (pacingSource == DisplayCapability.PacingSource.EXTERNAL_MONITOR && external.size() == 1) {
                    ModeSpec extMode = surface.activeMode(external.get(0).physical);
                    if (extMode == null) extMode = ModeSpec.of(external.get(0).active);
                    if (extMode != null && extMode.hz() > 0) syncedPacingRate = Math.round(extMode.hz());
                } else if (pacingSource == DisplayCapability.PacingSource.PHONE_PANEL && panel != null) {
                    ModeSpec phMode = surface.activeMode(panel.physical);
                    if (phMode == null) phMode = ModeSpec.of(panel.active);
                    if (phMode != null && phMode.hz() > 0) syncedPacingRate = Math.round(phMode.hz());
                }
            }
            boolean samsungSession = samsung != null && !samsungRestore;
            var hrInspect = inspectHighRefresh(diagnostics);
            highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
            highRefreshSync.observeRuntime(hrInspect.runtimeState());
            boolean externalOff = (highRefreshSync.lastActionSource == SamsungHighRefresh.ActionSource.MULTISTAR
                    && highRefreshSync.multiStarConfigured == SamsungHighRefresh.SystemState.OFF)
                    || (highRefreshSync.lastActionSource != SamsungHighRefresh.ActionSource.DEX_ADVANCED
                            && hrInspect.runtimeState() == SamsungHighRefresh.SystemState.OFF
                            && SystemClock.elapsedRealtime() >= samsungApplyGraceUntil);
            if (samsungSession && !internalSamsungToggle
                    && SystemClock.elapsedRealtime() >= samsungApplyGraceUntil
                    && externalOff) {
                clearStaleManagedSamsungSession();
                samsungSession = false;
            }
            SamsungHighRefresh.SystemState runtimeForView = highRefreshSync.runtimeState;
            SamsungHighRefresh.SystemState sysState = highRefreshSync.effectiveState(samsungSession);
            var hrOwnership = SamsungHighRefresh.resolveOwnership(sysState, samsungSession);
            boolean externalHighRefresh = hrOwnership == SamsungHighRefresh.Ownership.EXTERNAL
                    && sysState == SamsungHighRefresh.SystemState.ON;
            boolean highRefreshActive = sysState == SamsungHighRefresh.SystemState.ON || samsungSession;
            var unlockCap = DisplayCapability.classifyUnlock(hrInspect.backend(), hrInspect.capability());

            out.putInt("pacingRate", syncedPacingRate);
            out.putBoolean("externalPacing", pacingCodes != null);
            out.putBoolean("pacingExternal", pacingExternal);
            out.putString("pacingOwnership", pacingOwnership);
            out.putString("pacingForcedId", sfStatus.forcedDisplayId());
            out.putString("pacingActiveSourceId", sfStatus.sourceDisplayId());
            out.putBoolean("samsungApiSupported", samsungApiAvailable);
            out.putBoolean("qualcommApiSupported", qualcommApi);
            out.putBoolean("dmsApiSupported", modeUnavailable.isEmpty());
            out.putBoolean("legacyPacingSupported", legacyPacingSupported);
            out.putBoolean("legacyHighRefresh", legacyHighRefresh);
            out.putBoolean("highRefreshExternal", externalHighRefresh);
            out.putBoolean("highRefreshActive", highRefreshActive);
            out.putString("highRefreshSystemState", sysState.name());
            out.putString("multiStarState", highRefreshSync.multiStarConfigured.name());
            out.putString("multiStarMasterState", highRefreshSync.multiStarMaster.name());
            out.putBoolean("multiStarChangedExternally",
                    highRefreshSync.lastActionSource == SamsungHighRefresh.ActionSource.MULTISTAR);
            out.putString("multiStarActionSource", highRefreshSync.lastActionSource.name());
            out.putLong("multiStarEventSeq", highRefreshSync.multiStarEventSeq);
            out.putBoolean("highRefreshNeedsVerification", highRefreshSync.needsVerification);
            out.putString("samsungRequestedState", highRefreshSync.dexRequestedState.name());
            out.putString("highRefreshRuntimeState", runtimeForView.name());
            out.putString("samsungUnlockCapability", unlockCap.name());
            out.putString("highRefreshOwnership", hrOwnership.name());
            out.putString("highRefreshBackend", hrInspect.backend().name());
            out.putString("highRefreshCapability", hrInspect.capability().name());
            out.putString("highResForExternalValue", hrInspect.providerValue());
            out.putString("samsungGetterResult", hrInspect.getterResult());
            out.putString("displayPortState", hrInspect.displayPortState());
            out.putString("highRefreshUnverifiedReason", hrInspect.unverifiableReason());
            out.putString("samsungSessionSummary", samsung == null
                    ? "Không có" : samsung.identity() + " (" + samsung.baseline().encode() + ")");
            out.putString("capability", capability.name());
            out.putString("sfOwnership", sfOwnership.name());
            out.putString("pacingSource", pacingSource.name());

            var desktop = WiredDexController.status();
            out.putBoolean("dex", desktop.dual());
            out.putString("dexStatus", desktop.label());
            boolean lightRecovery = screens.stream().anyMatch(screen -> restoreLights.contains(screen.identity));
            out.putInt("scaledDisplayCount", scaledDisplays.size());
            out.putBoolean("recovering", (state != null && state.rollback()) || samsungRestore
                    || externalPacingRestore || pacingRestore || phoneDisplayRestore || lightRecovery
                    || phoneScaleBackup != null);
            out.putBoolean("samsungSession", samsungSession);
            if (panel != null) {
                ModeSpec phoneActiveMode = surface.activeMode(panel.physical);
                if (phoneActiveMode == null) phoneActiveMode = ModeSpec.of(panel.active);
                float phoneHz = phoneActiveMode != null ? phoneActiveMode.hz() : panel.reported;
                out.putFloat("phoneReportedHz", phoneHz);
                if (phoneActiveMode != null) out.putString("activePhoneTiming", phoneActiveMode.encode());
                boolean phoneOff = panel.displayState != Display.STATE_ON;
                out.putBoolean("phonePanelOff", phoneOff);
                out.putInt("phoneDisplayState", panel.displayState);
                boolean dropped = legacyExternalActive && pacing.appHz() > 60
                        && (phoneOff || (phoneActiveMode != null && phoneActiveMode.hz() + 0.5f < pacing.appHz()));
                out.putBoolean("phonePanelPacingDropped", dropped);
            }
            if (samsung != null && !samsungRestore) out.putString("standbyTarget", samsung.identity());
            if (samsung != null && !samsungRestore && !samsungNeedsApply) {
                out.putString("samsungTarget", samsung.identity());
                try {
                    out.putBoolean("qualcommMode", QualcommModeController.open().connected());
                } catch (Exception ignored) { }
                var target = unique(screens, samsung.identity());
                if (verifiedSamsung(target)) {
                    ModeSpec active = ModeSpec.of(target.active);
                    out.putString("samsungMode", active.width() + " × " + active.height()
                            + " · " + RefreshRateMonitor.hz(active.hz()) + " Hz");
                }
            }
            if (state != null) {
                out.putString("target", state.identity());
                out.putString("token", state.token());
                out.putLong("deadline", state.deadline());
                out.putString("requested", state.requested().encode());
            }
            ModeSpec composerTiming = null;
            var wired = external.stream().filter(DisplayDetectionManager.Screen::wired)
                    .collect(java.util.stream.Collectors.toList());
            var singleWired = wired.size() == 1 ? wired.get(0) : null;
            if (singleWired != null && !singleWired.physical.isEmpty()) {
                try {
                    composerTiming = QualcommModeController.open().currentTiming();
                    if (composerTiming != null
                            && displays.external(singleWired.id, singleWired.identity) == null) {
                        composerTiming = null;
                    }
                } catch (Exception ignored) {
                    // The framework remains an independent source when the composer cannot be read.
                }
            }
            ArrayList<Bundle> inventory = new ArrayList<>();
            for (var screen : screens) {
                Bundle data = screen.toBundle();
                if (screen.id == Display.DEFAULT_DISPLAY || screen.wired()) {
                    ModeSpec timing = surface.activeMode(screen.physical);
                    if (timing != null) data.putString("pacingTiming", timing.encode());
                }
                if (screen.external()) {
                    DexScaleController.writeToBundle(data, DexScaleController.readForScreen(screen));
                }
                if (composerTiming != null && screen.id == singleWired.id) {
                    data.putString("composerTiming", composerTiming.encode());
                }
                if (state != null && state.pending() && state.identity().equals(screen.identity)) {
                    ModeSpec requested = state.requested();
                    var verification = verifyBackend(screen, requested, !qualcommSignature.isEmpty(), false);
                    boolean verified = verification.ok();
                    out.putBoolean("verified", verified);
                    out.putString("verifiedStatus", verification.status().name());
                    out.putBoolean("androidMetadataMismatch",
                            verification.status() == ExternalDisplayModeController.VerifyStatus.VERIFIED_WITH_METADATA_MISMATCH);
                    if (verified) out.putString("verifiedMode", requested.width() + " × " + requested.height()
                            + " · " + RefreshRateMonitor.hz(requested.hz()) + " Hz");
                }
                if (state != null && !state.pending() && !state.rollback() && state.identity().equals(screen.identity)) {
                    var verification = verifyBackend(screen, state.confirmed(), !qualcommSignature.isEmpty(), false);
                    out.putBoolean("managed", verification.ok());
                    out.putString("verifiedStatus", verification.status().name());
                    out.putBoolean("androidMetadataMismatch",
                            verification.status() == ExternalDisplayModeController.VerifyStatus.VERIFIED_WITH_METADATA_MISMATCH);
                    out.putString("confirmed", state.confirmed().encode());
                    out.putString("name", screen.name);
                    if (!keepEventId.isEmpty() && verification.ok() && state.confirmed() != null) {
                        out.putString("keepEventId", keepEventId);
                        out.putString("keepIdentity", state.identity());
                        out.putString("keepMode", state.confirmed().encode());
                        out.putString("keepName", screen.name);
                    }
                }
                if (legacyExternalActive && phoneTrial == null && pacing.externalIdentity().equals(screen.identity)) {
                    ModeSpec link = !screen.physical.isEmpty() ? surface.activeMode(screen.physical) : null;
                    if (link == null) link = ModeSpec.of(screen.active);
                    if (link != null) {
                        out.putBoolean("managed", true);
                        out.putString("target", screen.identity);
                        out.putString("name", screen.name);
                    }
                }
                if (diagnostics) {
                    data.putString("sfMode", surface.active(screen.physical));
                    if (screen.external()) {
                        try {
                            ModeSpec saved = mode.preferred(screen.id);
                            data.putString("preference", saved == null ? "Mặc định" : saved.encode());
                        } catch (Exception ignored) { data.putString("preference", "Không đọc được"); }
                        if (state == null || !state.pending()) {
                            try { data.putString("ddc", light.read(screen).source()); }
                            catch (Exception e) { data.putString("ddc", describe(e)); }
                        }
                    }
                }
                inventory.add(data);
            }
            out.putParcelableArrayList("displays", inventory);
            long recoveryNow = SystemClock.elapsedRealtime();
            out.putString("workspaceRecoveryIncidentId", workspaceRecovery.incidentId);
            out.putString("workspaceRecoveryState", workspaceRecovery.stage.name());
            out.putString("workspaceRecoveryReason", workspaceRecovery.reason);
            out.putString("workspaceRecoveryFaultReason", workspaceRecovery.faultReason);
            out.putString("workspaceRecoveryFailureReason", workspaceRecovery.failureReason);
            out.putString("workspaceRecoveryOriginalMode", workspaceRecovery.originalMode);
            out.putString("workspaceRecoveryIntermediateMode", workspaceRecovery.intermediateMode);
            out.putString("workspaceRecoveryCurrentMode", workspaceRecovery.currentMode);
            out.putInt("workspaceRecoveryCount", workspaceRecovery.recoveryCount);
            out.putLong("workspaceRecoveryLastAtMs", workspaceRecovery.lastRecoveryAtMs);
            out.putLong("workspaceRecoveryCooldownRemainingMs", workspaceRecovery.cooldownRemainingMs(recoveryNow));
            out.putBoolean("workspaceRecoveryWorkspaceRecovered", workspaceRecovery.workspaceRecovered);
            out.putBoolean("workspaceRecoveryAppTasksRecovered", workspaceRecovery.appTasksRecovered);
            out.putString("workspaceRecoveryAppStatus", workspaceRecovery.appRecoveryStatus.name());
            out.putInt("workspaceRecoveryRecoveredApps", workspaceRecovery.recoveredAppCount);
            out.putInt("workspaceRecoveryBaselineApps", workspaceRecovery.baselineAppCount);
            out.putBoolean("workspaceRecoveryOriginalRestored", workspaceRecovery.originalModeRestored);
            out.putBoolean("workspaceRecoveryPacesetterRestored", workspaceRecovery.pacesetterRestored);
            out.putBoolean("workspaceRecovering", workspaceRecovery.isBusy());
            if (phoneTrial != null) {
                out.remove("confirmed");
                out.putString("target", phoneTrial.identity());
                out.putString("token", phoneTrial.token());
                out.putLong("deadline", phoneTrial.deadline());
                ModeSpec requested = phoneTrial.requested();
                boolean verified = verifiedPhone(requested);
                out.putBoolean("verified", verified);
                if (verified) {
                    ModeSpec displayMode = phoneTrialExternalMode != null && !phoneTrial.identity().startsWith("phone:")
                            ? phoneTrialExternalMode : requested;
                    String prefix = phoneTrial.identity().startsWith("phone:") ? "Điện thoại · " : "Panel ĐT · ";
                    out.putString("verifiedMode", prefix + displayMode.width() + " × "
                            + displayMode.height() + " · " + RefreshRateMonitor.hz(requested.hz()) + " Hz");
                }
            }
            if (diagnostics) {
                out.putString("phoneConfiguredShell", PhoneRefreshController.readWithShell());
                out.putString("scheduler", state != null && state.pending()
                        ? "Tạm hoãn truy vấn scheduler trong phiên thử mode" : surface.scheduler());
                out.putString("paceApi", pacingCodes == null ? surface.apiStatus() : "Có API nguồn nhịp màn hình ngoài qua libgui");
                out.putString("samsungApi", SamsungHighRefresh.probe());
            }
            return out;
        });
    }

    @Override public Bundle tryMode(int id, String identity, int modeId) {
        return work(() -> tryModeInternal(id, identity, modeId));
    }

    private Bundle tryModeInternal(int id, String identity, int modeId) throws Exception {
            requireJournal();
            workspaceRecovery.onUserOrAutoApplyModeAction(SystemClock.elapsedRealtime());
            userChangingMode = true;
            try {
            if (samsung != null && !ownsSamsungDisplay(identity)) {
                return response(false, "High Refresh đang khôi phục hoặc thuộc màn hình khác");
            }
            var screen = displays.external(id, identity);
            if (screen == null) return response(false, "Không xác minh được màn hình ngoài");
            Display.Mode desired = screen.find(modeId);
            if (desired == null) return response(false, "Mode không được màn hình công bố");
            if (state != null && (state.pending() || state.rollback() || !state.identity().equals(identity))) {
                return response(false, "Đang chờ xác nhận hoặc khôi phục màn hình trước");
            }
            if (DisplayDetectionManager.same(screen.active, desired)) return response(true, "Mode đã hoạt động");
            if (phoneTrial != null) return response(false, "Đang chờ xác nhận mode điện thoại");
            if (!phonePacing()) releasePacing();
            if (!modeUnavailable.isEmpty()) {
                var modeBackend = DisplayCapability.selectModeBackend(
                        false, QualcommModeController.available(), ownsSamsungDisplay(identity));
                if (modeBackend == DisplayCapability.ModeControlBackend.QUALCOMM && screen.wired()) {
                    return beginQualcommTrial(screen, ModeSpec.of(desired));
                }
                if (!QualcommModeController.available()) {
                    return response(false, "Thiết bị không có Qualcomm HAL và firmware chưa cấp quyền DMS đổi mode");
                }
            }
            resetExternalPacing();
            if (state == null) mode.preflight(screen, ownsSamsungDisplay(identity));
            else if (mode.preferred(id) != null || !surface.idleForModeChange()
                    || !verifiedManual(screen, state.confirmed())) {
                return response(false, "Không xác minh được quyền quản lý mode hiện tại");
            }
            var previous = state;
            ModeSpec baseline = ModeSpec.of(screen.active);
            ModeSpec requested = ModeSpec.of(desired);
            store(DisplaySafetyManager.begin(previous, identity, baseline, requested, SystemClock.elapsedRealtime()));
            try {
                mode.set(id, identity, requested);
                if (!waitForManualMode(identity, requested)) {
                    throw new IllegalStateException("Android chưa xác nhận mode đã chọn");
                }
                store(DisplaySafetyManager.begin(previous, identity, baseline, requested, SystemClock.elapsedRealtime()));
            } catch (Exception error) {
                store(DisplaySafetyManager.rollback(state, false));
                tick();
                throw error;
            }
            message = "Đã xác minh mode. Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
            Bundle out = response(true, message);
            out.putString("token", state.token());
            out.putLong("deadline", state.deadline());
            return out;
            } finally {
                userChangingMode = false;
            }
    }

    private Bundle beginQualcommTrial(DisplayDetectionManager.Screen screen, ModeSpec requested) throws Exception {
        var source = ExternalPacesetter.state(surface.scheduler());
        boolean ownPacing = source != null && externalPacing != null
                && screen.identity.equals(externalPacing.identity()) && screen.physical.equals(source.forced());
        if (screen.physical.isEmpty() || !(ownPacing || surface.idleForModeChange())
                || displays.list().stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
            return response(false, "Cần đúng một màn hình ngoài có dây và SurfaceFlinger không bị ghi đè");
        }
        var composer = QualcommModeController.open();
        var timings = composer.timings();
        ModeSpec androidMode = ModeSpec.of(screen.active);
        int activeIndex = composer.active();
        var original = timings.stream().filter(candidate -> candidate.index() == activeIndex).findFirst().orElse(null);
        var desired = QualcommModeController.uniqueMatch(timings, requested);
        if (desired == null || original == null || !composer.connected() || androidMode == null
                || original.mode().width() != androidMode.width() || original.mode().height() != androidMode.height()) {
            return response(false, "Không đối chiếu được mode đích và mode khôi phục với Qualcomm");
        }
        ModeSpec baseline = original.mode();
        String signature = QualcommModeController.signature(timings);
        var previous = state;
        qualcommSignature = signature;
        qualcommRecoveryAttempted = false;
        // Persist the original mode before touching the driver, including if this process dies during reconnect.
        store(DisplaySafetyManager.begin(previous, screen.identity, baseline, requested, SystemClock.elapsedRealtime()));
        pacingBeforeTrial = externalPacing;
        try {
            resetExternalPacing();
            samsungReconnectUntil = SystemClock.elapsedRealtime() + 30_000;
            Exception reconnectFailure = null;
            internalSamsungToggle = true;
            try { composer.reconnectTo(requested, signature); }
            catch (Exception error) { reconnectFailure = error; }
            finally { internalSamsungToggle = false; flushPendingSamsungObserver(); }
            if (waitForManualMode(screen.identity, requested, 4000)) {
                store(DisplaySafetyManager.begin(previous, screen.identity, baseline, requested, SystemClock.elapsedRealtime()));
                message = "Đã xác minh mode Qualcomm. Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
                return response(true, message);
            }
            throw new IllegalStateException("Samsung chưa áp dụng mode sau khi chuyển đổi", reconnectFailure);
        } catch (Exception error) {
            store(DisplaySafetyManager.rollback(state, false));
            throw error;
        }
    }

    private boolean waitForManualMode(String identity, ModeSpec requested) {
        return waitForManualMode(identity, requested, 3000);
    }

    private boolean waitForManualMode(String identity, ModeSpec requested, long timeoutMs) {
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        do {
            var target = unique(displays.list(), identity);
            if (target != null && verifiedManual(target, requested)) return true;
            SystemClock.sleep(100);
        } while (SystemClock.elapsedRealtime() < end);
        return false;
    }

    @Override public Bundle enableSamsungHighRefresh(int id, String identity) {
        return work(() -> {
            requireJournal();
            if (state != null || samsungRestore || !restoreLights.isEmpty() || phoneTrial != null) {
                return response(false, "Đang có thay đổi màn hình hoặc quá trình khôi phục");
            }
            var screens = displays.list();
            var target = unique(screens, identity);
            if (target == null || target.id != id || !target.wired()
                    || screens.stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            if (samsung != null) {
                if (samsung.identity().equals(identity)) {
                    return response(true, "High Refresh đang được DexAdvanced quản lý");
                }
                return response(false, "High Refresh đang được quản lý cho màn hình khác");
            }
            var hrInspect = inspectHighRefresh(true);
            if (hrInspect.runtimeState() == SamsungHighRefresh.SystemState.ON) {
                highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
                highRefreshSync.recordDexAction(SamsungHighRefresh.SystemState.ON, SamsungHighRefresh.SystemState.ON);
                String note = "Samsung Resolution Unlock đang bật sẵn. Bạn có thể chọn trực tiếp độ phân giải và tần số bên dưới.";
                message = note;
                var out = response(true, note);
                out.putBoolean("externalUnlocked", true);
                return out;
            }
            if (hrInspect.backend() == SamsungHighRefresh.Backend.UNKNOWN
                    || hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY
                    || hrInspect.capability() == SamsungHighRefresh.Capability.DENIED
                    || hrInspect.capability() == SamsungHighRefresh.Capability.UNSUPPORTED) {
                if (hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY) {
                    return response(false, "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000; hãy bật trực tiếp trong Good Lock MultiStar");
                }
                if (hrInspect.capability() == SamsungHighRefresh.Capability.DENIED) {
                    return response(false, "Samsung Resolution Unlock API bị từ chối quyền trên firmware này; hãy bật trực tiếp trong Good Lock MultiStar");
                }
                return response(false, "Firmware không có backend Samsung Resolution Unlock khả dụng");
            }
            if (target.physical.isEmpty()) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            ModeSpec baseline = ModeSpec.of(target.active);
            if (baseline == null) {
                return response(false, "Chưa đọc được mode DeX hiện tại để đảm bảo an toàn khôi phục");
            }
            if (surface.ownership(externalPacing != null ? externalPacing.physical() : "")
                    == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
                return response(false, "SurfaceFlinger đang bị phiên hoặc ứng dụng khác điều khiển nguồn nhịp");
            }
            var session = new SamsungHighRefresh.Session(identity, baseline);
            activeSamsungBackend = hrInspect.backend();
            journal.saveSamsung(session, true);
            samsung = session;
            samsungReconnectUntil = SystemClock.elapsedRealtime() + 15_000;
            samsungApplyGraceUntil = SystemClock.elapsedRealtime() + 5_000;
            SamsungHighRefresh.SyncResult sync;
            internalSamsungToggle = true;
            try {
                sync = SamsungHighRefresh.setAndSync(appContext, activeSamsungBackend, true);
            } finally {
                internalSamsungToggle = false;
                flushPendingSamsungObserver();
            }
            if (!sync.ok()) {
                samsung = null;
                activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
                samsungApplyGraceUntil = 0;
                journal.saveSamsung(null, false);
                if (sync.capability() == SamsungHighRefresh.Capability.READ_ONLY) {
                    legacyProviderReadOnly = true;
                } else if (sync.capability() == SamsungHighRefresh.Capability.DENIED) {
                    samsungBinderDenied = true;
                }
                message = sync.message();
                Bundle fail = response(false, message);
                fail.putString("runtimeState", sync.runtimeState().name());
                fail.putString("unlockCapability", DisplayCapability.classifyUnlock(sync.usedBackend(), sync.capability()).name());
                return fail;
            }
            if (sync.usedBackend() != SamsungHighRefresh.Backend.UNKNOWN) {
                activeSamsungBackend = sync.usedBackend();
            }
            // Keep MultiStar configured state independent: do NOT write back and do NOT let stale OFF undo this action.
            highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
            highRefreshSync.recordDexAction(SamsungHighRefresh.SystemState.ON, sync.runtimeState());
            message = sync.message();
            Bundle ok = response(true, message);
            ok.putString("runtimeState", sync.runtimeState().name());
            ok.putString("unlockBackend", activeSamsungBackend.name());
            ok.putString("unlockCapability", DisplayCapability.classifyUnlock(activeSamsungBackend, sync.capability()).name());
            return ok;
        });
    }

    private Bundle enableLegacyHighRefresh(java.util.List<DisplayDetectionManager.Screen> screens,
                                           DisplayDetectionManager.Screen target, String identity) throws Exception {
        var resolved = resolveLegacyContext(screens, target);
        if (resolved.error != null) return resolved.error;
        AppPacingController.PanelMode highest = null;
        for (var candidate : resolved.compatible) {
            if (candidate.timing().hz() > 60.5f && (highest == null || candidate.timing().hz() > highest.timing().hz())) {
                highest = candidate;
            }
        }
        if (highest == null) {
            return response(false, "Tín hiệu màn hình ngoài (" + RefreshRateMonitor.hz(resolved.link.hz())
                    + " Hz) hoặc panel điện thoại không có mức Hz cao hơn 60 Hz");
        }
        return applyLegacyContext(resolved, identity,
                new ModeSpec(resolved.link.width(), resolved.link.height(), highest.timing().hz()), false);
    }

    private boolean verifiedSamsung(DisplayDetectionManager.Screen target) {
        if (target == null || !target.wired() || samsung == null) return false;
        boolean useQualcomm = !modeUnavailable.isEmpty() && QualcommModeController.available()
                && !target.physical.isEmpty();
        ModeSpec active = useQualcomm
                ? surface.activeMode(target.physical) : ModeSpec.of(target.active);
        if (active == null) active = ModeSpec.of(target.active);
        if (!samsung.improved(active)) return false;
        return useQualcomm
                ? verifyBackend(target, active, true, false).ok()
                : mode.verified(target, active);
    }

    @Override public Bundle disableSamsungHighRefresh() {
        return work(() -> {
            requireJournal();
            if (samsung == null) {
                var hrInspect = inspectHighRefresh(true);
                highRefreshSync.observeMultiStar(hrInspect.multiStarState(), hrInspect.multiStarMasterState());
                highRefreshSync.observeRuntime(hrInspect.runtimeState());
                boolean unlockMightBeOn = hrInspect.runtimeState() == SamsungHighRefresh.SystemState.ON
                        || hrInspect.multiStarState() == SamsungHighRefresh.SystemState.ON
                        || highRefreshSync.dexRequestedState == SamsungHighRefresh.SystemState.ON;
                if (!unlockMightBeOn) {
                    return response(true, "Samsung Resolution Unlock đã tắt");
                }
                if (hrInspect.backend() == SamsungHighRefresh.Backend.UNKNOWN
                        || hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY
                        || hrInspect.capability() == SamsungHighRefresh.Capability.DENIED
                        || hrInspect.capability() == SamsungHighRefresh.Capability.UNSUPPORTED) {
                    return response(false, "Không thể tắt High Refresh được bật từ bên ngoài: backend chỉ đọc hoặc bị từ chối quyền dưới Shizuku UID 2000");
                }
                resetExternalPacing();
                mode.clear();
                store(null);
                SamsungHighRefresh.SyncResult sync;
                internalSamsungToggle = true;
                try {
                    sync = SamsungHighRefresh.setAndSync(appContext, hrInspect.backend(), false);
                } finally {
                    internalSamsungToggle = false;
                    flushPendingSamsungObserver();
                }
                if (!sync.ok()) {
                    if (sync.capability() == SamsungHighRefresh.Capability.READ_ONLY) {
                        legacyProviderReadOnly = true;
                    } else if (sync.capability() == SamsungHighRefresh.Capability.DENIED) {
                        samsungBinderDenied = true;
                    }
                    message = sync.message();
                    Bundle fail = response(false, message);
                    fail.putString("runtimeState", sync.runtimeState().name());
                    return fail;
                }
                highRefreshSync.recordDexAction(SamsungHighRefresh.SystemState.OFF, sync.runtimeState());
                message = sync.message();
                Bundle ok = response(true, message);
                ok.putString("runtimeState", sync.runtimeState().name());
                return ok;
            }
            journal.saveSamsung(samsung, false);
            samsungRestore = true;
            disableSamsung();
            if (samsung != null) {
                samsungRestore = false;
                journal.saveSamsung(samsung, true);
                return response(false, message);
            }
            return response(true, message);
        });
    }

    private void disableSamsung() throws Exception {
        resetExternalPacing();
        if (!phonePacing()) releasePacing();
        mode.clear();
        var backend = activeSamsungBackend != SamsungHighRefresh.Backend.UNKNOWN
                ? activeSamsungBackend
                : (samsungApiAvailable ? SamsungHighRefresh.Backend.SAMSUNG_BINDER : SamsungHighRefresh.Backend.LEGACY_PROVIDER);
        var beforeInspect = inspectHighRefresh(false);
        SamsungHighRefresh.SyncResult sync;
        internalSamsungToggle = true;
        try {
            sync = SamsungHighRefresh.setAndSync(appContext, backend, false);
        } finally {
            internalSamsungToggle = false;
            flushPendingSamsungObserver();
        }
        if (!sync.ok()) {
            message = sync.message();
            return;
        }
        store(null);
        journal.saveSamsung(null, false);
        samsung = null;
        activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
        samsungRestore = false;
        samsungNeedsApply = false;
        samsungApplyGraceUntil = 0;
        highRefreshSync.observeMultiStar(beforeInspect.multiStarState(), beforeInspect.multiStarMasterState());
        highRefreshSync.recordDexAction(SamsungHighRefresh.SystemState.OFF, sync.runtimeState());
        message = sync.message();
    }

    private void clearStaleManagedSamsungSession() {
        try { resetExternalPacing(); } catch (Exception ignored) { }
        try { mode.clear(); store(null); } catch (Exception ignored) { }
        try { if (journal != null) journal.saveSamsung(null, false); } catch (Exception ignored) { }
        samsung = null;
        activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
        samsungRestore = false;
        samsungNeedsApply = false;
        samsungApplyGraceUntil = 0;
        if (highRefreshSync.lastActionSource != SamsungHighRefresh.ActionSource.MULTISTAR) {
            highRefreshSync.recordDexAction(SamsungHighRefresh.SystemState.OFF, highRefreshSync.runtimeState);
        }
        message = "High Refresh đã được tắt từ bên ngoài";
    }

    private SamsungHighRefresh.Inspection inspectHighRefresh(boolean includeDumps) {
        var ins = SamsungHighRefresh.inspect(appContext, includeDumps);
        if (legacyProviderReadOnly && ins.backend() == SamsungHighRefresh.Backend.LEGACY_PROVIDER) {
            ins = new SamsungHighRefresh.Inspection(
                    ins.systemState(), ins.backend(), SamsungHighRefresh.Capability.READ_ONLY,
                    ins.getterResult(), ins.providerValue(), ins.dumpsysValue(),
                    ins.displayPortState(), ins.multiWindowValue(), ins.unverifiableReason(),
                    ins.multiStarState(), ins.multiStarDetail(), ins.runtimeState(),
                    ins.multiStarMasterState());
        } else if (samsungBinderDenied && ins.backend() == SamsungHighRefresh.Backend.SAMSUNG_BINDER) {
            ins = new SamsungHighRefresh.Inspection(
                    ins.systemState(), ins.backend(), SamsungHighRefresh.Capability.DENIED,
                    ins.getterResult(), ins.providerValue(), ins.dumpsysValue(),
                    ins.displayPortState(), ins.multiWindowValue(), ins.unverifiableReason(),
                    ins.multiStarState(), ins.multiStarDetail(), ins.runtimeState(),
                    ins.multiStarMasterState());
        }
        lastSamsungInspection = ins;
        return ins;
    }

    private void registerSamsungObserver() {
        if (samsungSettingsObserver != null) {
            try {
                SamsungHighRefresh.resolveShellContext(appContext)
                        .getContentResolver().unregisterContentObserver(samsungSettingsObserver);
            } catch (Exception ignored) { }
        }
        Context shellCtx = SamsungHighRefresh.resolveShellContext(appContext);
        var resolver = shellCtx.getContentResolver();
        samsungSettingsObserver = new android.database.ContentObserver(handler) {
            @Override public void onChange(boolean selfChange) {
                if (internalSamsungToggle) {
                    pendingSamsungObserver = true;
                    return;
                }
                handler.removeCallbacks(samsungObserverTask);
                handler.postDelayed(samsungObserverTask, 150);
            }
        };
        try {
            resolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SamsungHighRefresh.MULTISTAR_JSON_REPO),
                    false, samsungSettingsObserver);
            resolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SamsungHighRefresh.MULTISTAR_ALL_REPO),
                    false, samsungSettingsObserver);
            resolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SamsungHighRefresh.MULTISTAR_MASTER_SETTING),
                    false, samsungSettingsObserver);
        } catch (Exception ignored) { }
        try {
            resolver.registerContentObserver(
                    android.provider.Settings.Global.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
            resolver.registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
            resolver.registerContentObserver(
                    android.provider.Settings.System.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
        } catch (Exception ignored) { }
        try {
            resolver.registerContentObserver(
                    SamsungHighRefresh.settingsUri(), true, samsungSettingsObserver);
        } catch (Exception ignored) {
            // Legacy SettingsProvider does not exist on One UI 9; Settings.Secure observers stay registered.
        }
    }

    private void flushPendingSamsungObserver() {
        if (!internalSamsungToggle && pendingSamsungObserver) {
            pendingSamsungObserver = false;
            handler.removeCallbacks(samsungObserverTask);
            handler.postDelayed(samsungObserverTask, 200);
        }
    }

    private boolean ownsSamsungDisplay(String identity) {
        return samsung != null && !samsungRestore && samsung.identity().equals(identity);
    }

    static ModeSpec resolvePhoneTrialSaveMode(boolean isPhoneIdentity, ModeSpec externalMode, ModeSpec requested) {
        return !isPhoneIdentity && externalMode != null && externalMode.isValid() ? externalMode : requested;
    }

    @Override public Bundle finishTrial(String token, boolean keep) {
        return work(() -> {
            if (phoneTrial != null && phoneTrial.token().equals(token)) {
                var trial = phoneTrial;
                ModeSpec externalMode = phoneTrialExternalMode;
                boolean isPhone = trial.identity().startsWith("phone:");
                boolean accepted = keep && SystemClock.elapsedRealtime() < trial.deadline();
                settlePhoneTrial(accepted);
                if (!accepted) return response(!keep, keep
                        ? "Phiên xác nhận đã hết hạn"
                        : "Đã yêu cầu về mode điện thoại trước đó");
                Bundle saved = response(true, isPhone
                        ? "Đã lưu cấu hình màn hình điện thoại"
                        : "Đã lưu cấu hình Phone Panel Pacing");
                ModeSpec savedMode = resolvePhoneTrialSaveMode(isPhone, externalMode, trial.requested());
                if (savedMode == null || !savedMode.isValid()) {
                    return response(false, "Mode xác nhận không hợp lệ");
                }
                saved.putString("saved", savedMode.encode());
                saved.putString("keepEventId", java.util.UUID.randomUUID().toString());
                if (isPhone) {
                    saved.putString("name", "Màn hình điện thoại");
                } else {
                    var screen = unique(displays.list(), trial.identity());
                    saved.putString("name", screen == null ? "Màn hình ngoài" : screen.name);
                }
                saved.putString("identity", trial.identity());
                return saved;
            }
            if (state == null || !state.pending() || !state.token().equals(token)) {
                return response(false, "Phiên xác nhận đã kết thúc");
            }
            var decision = DisplaySafetyManager.decide(state, token, keep, SystemClock.elapsedRealtime());
            if (decision.rollback()) {
                store(decision);
                if (qualcommSignature.isEmpty()) tick();
                return response(!keep, keep ? "Phiên xác nhận đã hết hạn" : "Đã yêu cầu khôi phục mode");
            }
            String eventId = java.util.UUID.randomUUID().toString();
            store(decision, eventId);
            pacingBeforeTrial = null;
            message = "Đã lưu cấu hình màn hình ngoài";
            Bundle result = response(true, message);
            result.putString("saved", state.confirmed().encode());
            result.putString("keepEventId", eventId);
            result.putString("identity", state.identity());
            var screen = unique(displays.list(), state.identity());
            result.putString("name", screen == null ? "Màn hình ngoài" : screen.name);
            return result;
        });
    }

    private void storePacing(AppPacingController.Backup value) throws Exception {
        journal.savePacing(value);
        if (pacing == null || value == null || !value.wiredDisplay().equals(pacing.wiredDisplay())) {
            phoneDisplayMissingSince = -1;
        }
        pacing = value;
        if (value == null) {
            pacingRestore = false;
            phoneDisplayRestore = false;
        }
    }

    private boolean phoneDisplayDisconnected(java.util.List<DisplayDetectionManager.Screen> screens, long now) {
        String scope = pacing.wiredDisplay();
        boolean connected = ANY_WIRED_DISPLAY.equals(scope)
                ? screens.stream().anyMatch(screen -> screen.external() && screen.wired()) : unique(screens, scope) != null;
        if (scope.isEmpty() || connected) {
            phoneDisplayMissingSince = -1;
            return false;
        }
        if (screens.stream().noneMatch(screen -> screen.id == Display.DEFAULT_DISPLAY)) return false;
        if (phoneDisplayMissingSince < 0) phoneDisplayMissingSince = now;
        return now - phoneDisplayMissingSince >= 3000;
    }

    private void releasePacing() throws Exception {
        releasePacing(null);
    }

    private boolean releasePacing(AppPacingController.Backup previous) throws Exception {
        if (pacing == null) {
            restoreExternalAndSystemPolicy();
            return false;
        }
        pacingRestore = true;
        if (previous == null) restoreExternalAndSystemPolicy();
        var current = AppPacingController.read(pacing.panelPhysical());
        var target = previous == null ? pacing.original() : previous.applied();
        boolean restored = current.equals(pacing.applied());
        if (restored) {
            AppPacingController.write(pacing.panelPhysical(), target);
            if (!AppPacingController.read(pacing.panelPhysical()).equals(target)) {
                throw new IllegalStateException("SurfaceFlinger chưa xác nhận khôi phục nhịp vẽ");
            }
        }
        storePacing(restored || current.equals(target) ? previous : null);
        pacingRestore = false;
        phoneDisplayRestore = false;
        phoneTrial = null;
        phoneBeforeTrial = null;
        phoneTrialExternalMode = null;
        return restored || current.equals(target);
    }

    private void registerPanelWatcher(Context context) {
        try {
            displayManager = context.getSystemService(android.hardware.display.DisplayManager.class);
            if (displayManager == null) return;
            panelWatcher = new android.hardware.display.DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {
                    handler.post(watchdog);
                }
                @Override public void onDisplayRemoved(int displayId) {
                    handler.post(watchdog);
                }
                @Override public void onDisplayChanged(int displayId) {
                    handler.post(watchdog);
                }
            };
            displayManager.registerDisplayListener(panelWatcher, handler);
        } catch (Exception ignored) {
            // Fall back to watchdog polling when shell context cannot register a DisplayListener.
        }
    }

    private void handlePacingDrift(java.util.List<DisplayDetectionManager.Screen> screens,
                                   boolean panelDrifted, boolean extDrifted) throws Exception {
        if (phonePacing()) {
            storePacing(null);
            phoneTrial = null;
            phoneBeforeTrial = null;
            phoneTrialExternalMode = null;
            message = "Android đã thay đổi chính sách nhịp vẽ";
            return;
        }
        var panel = phonePanel(screens);
        if (SystemRefreshPolicy.changedExternally(systemRefresh)) {
            // User or another app altered system refresh settings; clear backup before releasing so we don't overwrite them.
            systemRefresh = null;
            if (journal != null) journal.saveSystemRefresh(null);
            releasePacing();
            message = "Hệ thống hoặc ứng dụng khác đã đổi cấu hình tần số";
            return;
        }
        if (panel != null && panel.displayState != Display.STATE_ON) {
            if (pacing.appHz() > 60) {
                message = "Cảnh báo: Màn hình điện thoại đang tắt khiến Phone Panel Pacing tạm hạ nhịp.";
            }
            return;
        }
        if (panelDrifted) {
            AppPacingController.write(pacing.panelPhysical(), pacing.applied());
        }
        if (extDrifted && externalPolicy != null) {
            AppPacingController.write(externalPolicy.panelPhysical(), externalPolicy.applied());
        }
    }

    private void restoreExternalAndSystemPolicy() {
        if (externalPolicy != null) {
            try {
                AppPacingController.write(externalPolicy.panelPhysical(), externalPolicy.original());
            } catch (Exception ignored) {
                // External monitor may already be disconnected.
            }
            externalPolicy = null;
            try { if (journal != null) journal.saveExternalPolicy(null); } catch (Exception ignored) {}
        }
        if (systemRefresh != null) {
            try { SystemRefreshPolicy.restore(systemRefresh); } catch (Exception ignored) {}
            systemRefresh = null;
            try { if (journal != null) journal.saveSystemRefresh(null); } catch (Exception ignored) {}
        }
    }

    private boolean verifiedPhone(ModeSpec requested) {
        try {
            return pacing != null && !pacingRestore && requested.near(surface.activeMode(pacing.panelPhysical()))
                    && AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean verifiedExternalPhonePacing(DisplayDetectionManager.Screen panel) {
        try {
            return pacing != null && !pacingRestore && !phonePacing() && panel != null
                    && AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied());
        } catch (Exception ignored) {
            return false;
        }
    }

    private static DisplayDetectionManager.Screen phonePanel(java.util.List<DisplayDetectionManager.Screen> screens) {
        return screens.stream().filter(screen -> screen.id == Display.DEFAULT_DISPLAY
                && screen.type == DisplayDetectionManager.INTERNAL && !screen.physical.isEmpty()).findFirst().orElse(null);
    }

    private boolean canUsePhonePanel(DisplayDetectionManager.Screen panel) {
        if (panel == null) return false;
        try {
            return !AppPacingController.panelModes(panel.physical).isEmpty()
                    && AppPacingController.read(panel.physical) != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean phonePacing() {
        return pacing != null && pacing.externalIdentity().startsWith("phone:");
    }

    private void settlePhoneTrial(boolean keep) throws Exception {
        phoneTrial = null;
        phoneTrialExternalMode = null;
        var previous = phoneBeforeTrial;
        phoneBeforeTrial = null;
        if (keep) return;
        pacingRestore = pacing != null;
        if (previous != null && pacing != null
                && AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied())) {
            AppPacingController.write(pacing.panelPhysical(), previous.applied());
            if (AppPacingController.read(pacing.panelPhysical()).equals(previous.applied())) {
                storePacing(previous);
                pacingRestore = false;
                return;
            }
        }
        releasePacing();
    }

    private Bundle phonePacing(String identity, String timing) throws Exception {
        requireJournal();
        if ("".equals(timing)) {
            phoneTrial = null;
            phoneBeforeTrial = null;
            if (phonePacing()) releasePacing();
            return response(true, "Đã trả mode điện thoại về Android");
        }
        var screens = displays.list();
        var panel = screens.stream().filter(screen -> screen.id == Display.DEFAULT_DISPLAY
                && screen.type == DisplayDetectionManager.INTERNAL && !screen.physical.isEmpty()
                && identity.equals("phone:" + screen.physical)).findFirst().orElse(null);
        if (panel == null) return response(false, "Chưa xác minh được panel điện thoại");
        ModeSpec active = surface.activeMode(panel.physical);
        if (active == null) return response(false, "Chưa đọc được mode vật lý của điện thoại");
        var modes = AppPacingController.panelModes(panel.physical);
        var current = AppPacingController.read(panel.physical);
        var out = response(true, "Mode điện thoại đang chạy · " + active.width() + " × " + active.height()
                + " · " + RefreshRateMonitor.hz(active.hz()) + " Hz");
        out.putString("activeTiming", active.encode());
        out.putStringArrayList("choices", ExternalPacesetter.modeChoices(modes.stream()
                .map(AppPacingController.PanelMode::timing).collect(java.util.stream.Collectors.toList()))
                .stream().map(ModeSpec::encode).collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
        if (timing == null) return out;
        if (phoneTrial != null || pacingRestore || state != null && (state.pending() || state.rollback())) {
            return response(false, "Đang có thay đổi màn hình chưa kết thúc");
        }
        ModeSpec requested = ModeSpec.parse(timing);
        var selected = modes.stream().filter(mode -> requested.near(mode.timing())).findFirst().orElse(null);
        if (selected == null) return response(false, "Panel không công bố mode này");
        if (pacing != null && (!pacing.externalIdentity().equals(identity) || !current.equals(pacing.applied()))) {
            return response(false, "Chính sách panel đã thay đổi");
        }
        String wiredDisplay = screens.stream().filter(screen -> screen.external() && screen.wired())
                .map(screen -> screen.identity.isEmpty() ? ANY_WIRED_DISPLAY : screen.identity).findFirst().orElse("");
        applyPhonePolicy(panel, identity, requested, selected, current, wiredDisplay);
        phoneTrial = DisplaySafetyManager.begin(null, identity, active, requested, SystemClock.elapsedRealtime());
        return response(true, "Panel đã đổi mode. Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.");
    }

    private void applyPhonePolicy(DisplayDetectionManager.Screen panel, String identity, ModeSpec requested,
                                  AppPacingController.PanelMode selected, AppPacingController.Policy current,
                                  String wiredDisplay) throws Exception {
        var previous = pacing;
        var applied = AppPacingController.forPanelMode(selected, current.legacy());
        storePacing(AppPacingController.phoneChange(previous, identity, panel.physical, current,
                applied, Math.round(requested.hz()), wiredDisplay));
        phoneBeforeTrial = previous;
        try {
            AppPacingController.write(panel.physical, applied);
            long until = SystemClock.elapsedRealtime() + 2500;
            while (!requested.near(surface.activeMode(panel.physical)) && SystemClock.elapsedRealtime() < until) {
                SystemClock.sleep(100);
            }
            if (!requested.near(surface.activeMode(panel.physical))
                    || !AppPacingController.read(panel.physical).equals(applied)) {
                throw new IllegalStateException("Firmware chưa áp dụng mode điện thoại");
            }
        } catch (Exception error) {
            if (previous != null && AppPacingController.read(panel.physical).equals(previous.applied())) {
                storePacing(previous);
                phoneBeforeTrial = null;
            } else settlePhoneTrial(false);
            throw error;
        }
    }

    private String reapplyPhone(String savedTiming, String wiredDisplay) {
        if (savedTiming == null || savedTiming.isEmpty()) return "";
        try {
            var panel = displays.list().stream().filter(screen -> screen.id == Display.DEFAULT_DISPLAY
                    && screen.type == DisplayDetectionManager.INTERNAL && !screen.physical.isEmpty()).findFirst().orElse(null);
            if (panel == null || phoneTrial != null || pacingRestore) {
                return "\nChưa áp lại được mode điện thoại";
            }
            ModeSpec requested = ModeSpec.parse(savedTiming);
            var selected = AppPacingController.panelModes(panel.physical).stream()
                    .filter(item -> requested.near(item.timing())).findFirst().orElse(null);
            if (selected == null) return "\nFirmware không còn công bố mode điện thoại đã lưu";
            String identity = "phone:" + panel.physical;
            var current = AppPacingController.read(panel.physical);
            if (pacing != null && (!identity.equals(pacing.externalIdentity()) || !current.equals(pacing.applied()))) {
                storePacing(null);
            }
            var requestedPolicy = AppPacingController.forPanelMode(selected, current.legacy());
            if (pacing == null || !current.equals(requestedPolicy) || !requested.near(surface.activeMode(panel.physical))) {
                applyPhonePolicy(panel, identity, requested, selected, current, wiredDisplay);
                phoneBeforeTrial = null;
            }
            return "\nĐiện thoại · " + requested.width() + " × " + requested.height()
                    + " · " + RefreshRateMonitor.hz(requested.hz()) + " Hz";
        } catch (Exception error) {
            return "\nKhông áp lại được mode điện thoại · " + describe(error);
        }
    }

    private void resetExternalPacing() throws Exception {
        if (externalPacing == null) return;
        externalPacingRestore = true;
        var current = ExternalPacesetter.state(surface.scheduler());
        if (current == null) throw new IllegalStateException("Chưa đọc được nguồn nhịp để khôi phục");
        if (current.forced().equals(externalPacing.physical())) {
            ExternalPacesetter.send(pacingCodes, null);
            var restored = ExternalPacesetter.state(surface.scheduler());
            if (restored == null || restored.forced().equals(externalPacing.physical())) {
                throw new IllegalStateException("SurfaceFlinger chưa xác nhận gỡ nguồn nhịp ngoài");
            }
        }
        journal.saveExternalPacing(null);
        externalPacing = null;
        externalPacingRestore = false;
    }

    private void forceExternalPacing(DisplayDetectionManager.Screen screen, int rate) throws Exception {
        var policy = ExternalPacesetter.state(surface.scheduler());
        if (policy == null || !policy.forced().isEmpty()
                && (externalPacing == null || !policy.forced().equals(externalPacing.physical()))) {
            throw new IllegalStateException("Nguồn nhịp do bên khác điều khiển hoặc chưa xác minh được");
        }
        var recovery = new ExternalPacesetter.Backup(screen.identity, screen.physical, rate);
        journal.saveExternalPacing(recovery);
        externalPacing = recovery;
        try {
            ExternalPacesetter.send(pacingCodes, screen.physical);
            var verified = ExternalPacesetter.state(surface.scheduler());
            if (verified == null || !screen.physical.equals(verified.forced())
                    || !screen.physical.equals(verified.source())) {
                throw new IllegalStateException("SurfaceFlinger chưa nhận màn hình ngoài làm nguồn nhịp");
            }
        } catch (Exception error) {
            externalPacingRestore = true;
            throw error;
        }
    }

    @Override public Bundle appPacing(String identity, String timing, boolean savedProfile, String savedPhoneTiming) {
        return work(() -> {
            if (timing != null) {
                workspaceRecovery.onUserOrAutoApplyModeAction(SystemClock.elapsedRealtime());
                userChangingMode = true;
            }
            try {
                return appPacingBody(identity, timing, savedProfile, savedPhoneTiming);
            } finally {
                if (timing != null) userChangingMode = false;
            }
        });
    }

    private Bundle appPacingBody(String identity, String timing, boolean savedProfile, String savedPhoneTiming) throws Exception {
            if (timing != null && phoneScaleBackup != null) {
                return response(false, "Đang có thay đổi màn hình chưa kết thúc");
            }
            if (identity.startsWith("phone:")) return phonePacing(identity, timing);
            if ("".equals(timing)) {
                resetExternalPacing();
                if (!phonePacing()) releasePacing();
                return response(true, "Đã trả quyền điều chỉnh nhịp vẽ về Android");
            }
            requireJournal();
            var screens = displays.list();
            var target = unique(screens, identity);
            if (target == null || !target.wired()
                    || screens.stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            if (pacingCodes == null) {
                if (timing == null) {
                    return readLegacyExternalPhonePacing(screens, target);
                }
                ModeSpec requested = ModeSpec.parse(timing);
                if (requested == null) return response(false, "Thông số tần số không hợp lệ");
                return applyLegacyExternalPhonePacing(screens, target, identity, requested, savedProfile);
            }
            if (target.physical.isEmpty()) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            ModeSpec link = surface.activeMode(target.physical);
            if (link == null) return response(false, "Chưa đọc được timing màn hình ngoài");
            var candidates = new ArrayList<ModeSpec>();
            candidates.add(link);
            var appHrInspect = inspectHighRefresh(false);
            highRefreshSync.observeMultiStar(appHrInspect.multiStarState(), appHrInspect.multiStarMasterState());
            highRefreshSync.observeRuntime(appHrInspect.runtimeState());
            var effectiveHrState = highRefreshSync.effectiveState(ownsSamsungDisplay(identity));
            boolean externalUnlocked = effectiveHrState == SamsungHighRefresh.SystemState.ON;
            boolean qualcommApi = QualcommModeController.available();
            boolean useQualcomm = DisplayCapability.selectModeBackend(
                    modeUnavailable.isEmpty(), qualcommApi, ownsSamsungDisplay(identity) || externalUnlocked)
                    == DisplayCapability.ModeControlBackend.QUALCOMM;
            if (useQualcomm) {
                try {
                    for (var candidate : QualcommModeController.open().timings()) candidates.add(candidate.mode());
                } catch (Exception ignored) { }
            } else if (modeUnavailable.isEmpty()) {
                for (var item : target.modes) candidates.add(ModeSpec.of(item));
            }
            var choices = ExternalPacesetter.cleanDesktopChoices(candidates, link);
            boolean canPhoneFallback = !useQualcomm && (!modeUnavailable.isEmpty() || choices.stream().noneMatch(m -> m.hz() > 60.5f))
                    && link.hz() <= 60.5f && canUsePhonePanel(phonePanel(screens));
            if (canPhoneFallback) {
                if (timing == null) {
                    return readLegacyExternalPhonePacing(screens, target);
                }
                ModeSpec requested = ModeSpec.tryParse(timing);
                if (requested != null && !requested.near(link)) {
                    return applyLegacyExternalPhonePacing(screens, target, identity, requested, savedProfile);
                }
            }
            var out = response(true, "Mode đang chạy · " + link.width() + " × " + link.height()
                    + " · " + RefreshRateMonitor.hz(link.hz()) + " Hz");
            out.putStringArrayList("choices", choices.stream().map(ModeSpec::encode)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
            out.putString("activeTiming", link.encode());
            out.putString("pacingSource", DisplayCapability.PacingSource.EXTERNAL_MONITOR.name());
            if (timing == null) return out;
            if ((!ownsSamsungDisplay(identity) && !externalUnlocked && !WiredDexController.desktopActive()) || externalPacingRestore
                    || samsungRestore || state != null && (state.pending() || state.rollback())) {
                return response(false, "Chưa xác minh phiên DeX hoặc đang đổi mode");
            }
            ModeSpec parsedChoice = ModeSpec.tryParse(timing);
            if (parsedChoice == null) return response(false, "Thông số tần số không hợp lệ");
            ModeSpec choice = choices.stream().filter(parsedChoice::near).findFirst().orElse(null);
            if (choice == null) return response(false, "Màn hình ngoài không còn hỗ trợ mode đã chọn");
            int rate = Math.round(choice.hz());
            if (phoneTrial != null) return response(false, "Đang chờ xác nhận mode điện thoại");
            if (!phonePacing()) releasePacing();
            if (!link.near(choice)) {
                if (useQualcomm) {
                    Bundle trial = beginQualcommTrial(target, choice);
                    if (!trial.getBoolean("ok")) return trial;
                } else {
                    Display.Mode selected = target.match(choice);
                    if (selected == null) return response(false, "Mode không còn khả dụng");
                    Bundle trial = tryModeInternal(target.id, identity, selected.getModeId());
                    if (!trial.getBoolean("ok")) return trial;
                }
                target = unique(displays.list(), identity);
                if (target == null || !verifyBackend(target, choice, useQualcomm, false).ok()) {
                    if (state != null && state.pending()) store(DisplaySafetyManager.rollback(state, false));
                    return response(false, "Không xác minh được mode màn hình ngoài");
                }
            } else {
                var check = verifyBackend(target, choice, useQualcomm, false);
                if (!check.ok()) {
                    return response(false, useQualcomm
                            ? "Timing Qualcomm và SurfaceFlinger chưa khớp"
                            : "Không xác minh được mode màn hình ngoài");
                }
                if (externalPacing != null && target.physical.equals(externalPacing.physical())) {
                    var source = ExternalPacesetter.state(surface.scheduler());
                    if (source != null && target.physical.equals(source.forced())
                            && target.physical.equals(source.source())) {
                        return response(true, "Mode và nguồn nhịp đã được áp dụng" + reapplyPhone(savedPhoneTiming, identity));
                    }
                }
                store(DisplaySafetyManager.begin(state, identity, link, choice, SystemClock.elapsedRealtime()));
            }
            try {
                forceExternalPacing(target, rate);
            } catch (Exception error) {
                if (state != null && state.pending()) store(DisplaySafetyManager.rollback(state, false));
                throw error;
            }
            out.putString("activeTiming", choice.encode());
            if (savedProfile && state != null && state.pending()) {
                var decision = DisplaySafetyManager.decide(state, state.token(), true, SystemClock.elapsedRealtime());
                store(decision);
                if (decision.rollback()) return response(false, "Áp lại cấu hình đã quá hạn. Đã yêu cầu khôi phục.");
                out.putString("message", "Đã áp lại cấu hình đã lưu");
            } else if (state != null && state.pending()) {
                out.putString("message", "Đã đổi mode và nguồn nhịp. Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.");
            } else out.putString("message", "SurfaceFlinger lấy nhịp từ màn hình ngoài · " + rate + " Hz");
            out.putString("message", out.getString("message", "") + reapplyPhone(savedPhoneTiming, identity));
            return out;
    }

    private record LegacyContext(DisplayDetectionManager.Screen target, DisplayDetectionManager.Screen panel,
                                 ModeSpec link, ModeSpec panelActive,
                                 java.util.List<AppPacingController.PanelMode> compatible, Bundle error) {}

    private LegacyContext resolveLegacyContext(java.util.List<DisplayDetectionManager.Screen> screens,
                                               DisplayDetectionManager.Screen target) throws Exception {
        var panel = phonePanel(screens);
        if (panel == null) {
            return new LegacyContext(target, null, null, null, java.util.List.of(),
                    response(false, "Chưa xác minh được panel điện thoại để tạo nhịp"));
        }
        ModeSpec link = !target.physical.isEmpty() ? surface.activeMode(target.physical) : null;
        if (link == null) link = ModeSpec.of(target.active);
        if (link == null) {
            return new LegacyContext(target, null, null, null, java.util.List.of(),
                    response(false, "Chưa đọc được tín hiệu màn hình ngoài"));
        }
        ModeSpec panelActive = surface.activeMode(panel.physical);
        if (panelActive == null) panelActive = ModeSpec.of(panel.active);
        if (panelActive == null) {
            return new LegacyContext(target, null, null, null, java.util.List.of(),
                    response(false, "Chưa đọc được mode hiện tại của panel điện thoại"));
        }
        var compatible = DisplayOptions.compatiblePanelModesForExternal(
                AppPacingController.panelModes(panel.physical), panelActive, link);
        if (compatible.isEmpty()) {
            return new LegacyContext(target, null, null, null, java.util.List.of(),
                    response(false, "Panel điện thoại chưa công bố mức Hz phù hợp"));
        }
        return new LegacyContext(target, panel, link, panelActive, compatible, null);
    }

    private Bundle readLegacyExternalPhonePacing(java.util.List<DisplayDetectionManager.Screen> screens,
                                                 DisplayDetectionManager.Screen target) throws Exception {
        var ctx = resolveLegacyContext(screens, target);
        if (ctx.error != null) return ctx.error;
        var choices = new ArrayList<String>(ctx.compatible.size());
        for (var pm : ctx.compatible) {
            choices.add(new ModeSpec(ctx.link.width(), ctx.link.height(), pm.timing().hz()).encode());
        }
        ModeSpec activeChoice = new ModeSpec(ctx.link.width(), ctx.link.height(), ctx.panelActive.hz());
        String msg = "Tín hiệu màn hình · " + ctx.link.width() + " × " + ctx.link.height()
                + " · " + RefreshRateMonitor.hz(ctx.link.hz()) + " Hz · Panel ĐT · "
                + RefreshRateMonitor.hz(ctx.panelActive.hz()) + " Hz";
        if (ctx.panel.displayState != Display.STATE_ON) {
            msg += "\nCảnh báo: Màn hình điện thoại đang tắt; Phone Panel Pacing có thể giảm về 60 Hz.";
        }
        var out = response(true, msg);
        out.putStringArrayList("choices", choices);
        out.putString("activeTiming", activeChoice.encode());
        out.putString("pacingSource", DisplayCapability.PacingSource.PHONE_PANEL.name());
        out.putString("externalSignalTiming", ctx.link.encode());
        out.putString("activePhoneTiming", ctx.panelActive.encode());
        return out;
    }

    private Bundle applyLegacyExternalPhonePacing(java.util.List<DisplayDetectionManager.Screen> screens,
                                                  DisplayDetectionManager.Screen target, String identity,
                                                  ModeSpec requestedExternal, boolean savedProfile) throws Exception {
        var ctx = resolveLegacyContext(screens, target);
        if (ctx.error != null) return ctx.error;
        return applyLegacyContext(ctx, identity, requestedExternal, savedProfile);
    }

    private Bundle applyLegacyContext(LegacyContext ctx, String identity, ModeSpec requestedExternal,
                                      boolean savedProfile) throws Exception {
        if (pacingRestore || samsungRestore || phoneTrial != null
                || state != null && (state.pending() || state.rollback())) {
            return response(false, "Đang có thay đổi màn hình chưa kết thúc");
        }
        if (surface.ownership("") == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
            return response(false, "SurfaceFlinger đang bị ứng dụng khác điều khiển nguồn nhịp");
        }
        AppPacingController.PanelMode selected = null;
        for (var pm : ctx.compatible) {
            if (Math.abs(pm.timing().hz() - requestedExternal.hz()) < 0.5f) {
                selected = pm;
                break;
            }
        }
        if (selected == null) {
            return response(false, "Panel điện thoại không hỗ trợ mức Hz này ở độ phân giải hiện tại hoặc vượt quá tín hiệu màn hình ngoài");
        }
        var current = AppPacingController.read(ctx.panel.physical);
        if (pacing != null && !phonePacing() && (!pacing.externalIdentity().equals(identity) || !current.equals(pacing.applied()))) {
            return response(false, "Chính sách panel đã bị hệ thống hoặc ứng dụng khác thay đổi");
        }
        ModeSpec appliedExternalMode = new ModeSpec(ctx.link.width(), ctx.link.height(), selected.timing().hz());
        boolean alreadySysAligned = systemRefresh == null || !SystemRefreshPolicy.changedExternally(systemRefresh);
        if (pacing != null && pacing.externalIdentity().equals(identity) && current.equals(pacing.applied())
                && selected.timing().near(ctx.panelActive) && alreadySysAligned) {
            var already = response(true, "Phone Panel Pacing đã hoạt động · "
                    + RefreshRateMonitor.hz(selected.timing().hz()) + " Hz (tín hiệu màn hình ngoài giữ nguyên)");
            already.putString("activeTiming", appliedExternalMode.encode());
            already.putString("pacingSource", DisplayCapability.PacingSource.PHONE_PANEL.name());
            return already;
        }
        int targetHz = Math.round(selected.timing().hz());
        var sysBase = systemRefresh != null ? systemRefresh : SystemRefreshPolicy.capture(targetHz);
        var appliedSys = SystemRefreshPolicy.apply(sysBase, targetHz, true);
        journal.saveSystemRefresh(appliedSys);
        systemRefresh = appliedSys;
        try {
            applyPhonePolicy(ctx.panel, identity, selected.timing(), selected, current, identity);
        } catch (Exception firstError) {
            if ("1".equals(appliedSys.appliedSamsungMode())) {
                var revertedSys = SystemRefreshPolicy.revertSamsungModeOnly(appliedSys);
                journal.saveSystemRefresh(revertedSys);
                systemRefresh = revertedSys;
                try {
                    applyPhonePolicy(ctx.panel, identity, selected.timing(), selected, current, identity);
                } catch (Exception retryError) {
                    restoreExternalAndSystemPolicy();
                    throw retryError;
                }
            } else {
                restoreExternalAndSystemPolicy();
                throw firstError;
            }
        }
        pinExternalLegacySpecs(ctx.target, ctx.link, selected.timing().hz(), identity);
        if (savedProfile) {
            phoneTrial = null;
            phoneBeforeTrial = null;
            phoneTrialExternalMode = null;
            message = "Đã tự áp dụng Phone Panel Pacing · " + RefreshRateMonitor.hz(selected.timing().hz()) + " Hz";
        } else {
            phoneTrialExternalMode = appliedExternalMode;
            phoneTrial = DisplaySafetyManager.begin(null, identity, ctx.panelActive, selected.timing(), SystemClock.elapsedRealtime());
            message = "Đã xác minh Phone Panel Pacing (" + RefreshRateMonitor.hz(selected.timing().hz())
                    + " Hz · tín hiệu màn hình ngoài giữ nguyên). Chọn Giữ thay đổi trong "
                    + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
        }
        if (ctx.panel.displayState != Display.STATE_ON) {
            message += "\nCảnh báo: Màn hình điện thoại đang tắt; nhịp DeX có thể giảm khi panel tắt.";
        }
        var out = response(true, message);
        out.putString("activeTiming", appliedExternalMode.encode());
        out.putString("pacingSource", DisplayCapability.PacingSource.PHONE_PANEL.name());
        return out;
    }

    private void pinExternalLegacySpecs(DisplayDetectionManager.Screen target, ModeSpec link, float targetHz, String identity) {
        if (target == null || target.physical.isEmpty() || link == null) return;
        try {
            var extModes = AppPacingController.panelModes(target.physical);
            AppPacingController.PanelMode chosen = null;
            for (var pm : extModes) {
                if (pm.timing().width() == link.width() && pm.timing().height() == link.height()
                        && Math.abs(pm.timing().hz() - targetHz) < 0.5f) {
                    chosen = pm;
                    break;
                }
            }
            if (chosen == null) return;
            var extCurrent = AppPacingController.read(target.physical);
            var extOriginal = externalPolicy != null && target.physical.equals(externalPolicy.panelPhysical())
                    ? externalPolicy.original() : extCurrent;
            var extApplied = AppPacingController.forPanelMode(chosen, extOriginal.legacy());
            AppPacingController.write(target.physical, extApplied);
            if (AppPacingController.read(target.physical).equals(extApplied)) {
                var backup = new AppPacingController.Backup(
                        identity, target.physical, extOriginal, extApplied, Math.round(chosen.timing().hz()), identity, null);
                journal.saveExternalPolicy(backup);
                externalPolicy = backup;
            }
        } catch (Exception ignored) {
            // Optional external display DesiredDisplayModeSpecs pin; phone panel + system settings carry pacing if unsupported.
        }
    }

    @Override public Bundle brightness(int id, String identity, int percent, boolean probe) {
        return work(() -> {
            var screen = displays.external(id, identity);
            if (screen == null) return response(false, "Chưa xác minh được màn hình ngoài");
            var reading = light.read(screen);
            if (probe) return reading.bundle();
            requireJournal();
            if (percent < 0 || percent > 100) return response(false, "Độ sáng ngoài khoảng 0–100%");
            if (restoreLights.contains(identity) || changedLightConnection(screen)) {
                return response(false, "Đang chờ khôi phục độ sáng của màn hình");
            }
            if (state != null && (state.pending() || state.rollback()) || samsungRestore) {
                return response(false, "Đang xử lý một thay đổi mode");
            }
            var previous = lights.get(identity);
            if (previous != null && (previous.applied() == null || !previous.source().equals(reading.source()))) {
                throw new IllegalStateException("Restore the pending brightness setting before making another change.");
            }
            float baseline = previous != null && previous.owns(reading.value()) ? previous.value() : reading.value();
            float requested = reading.raw(percent);
            if (reading.node() != null) requested = Math.round(requested);
            storeLight(new RecoveryJournal.Light(identity, baseline, reading.source(), requested, reading.value()));
            lightDisplayIds.put(identity, id);
            try {
                var applied = light.write(screen, reading, requested);
                storeLight(new RecoveryJournal.Light(identity, baseline, reading.source(), applied.value(), null));
                return applied.bundle();
            } catch (Exception error) {
                restoreLights.add(identity);
                tick();
                throw error;
            }
        });
    }

    private void storeLight(RecoveryJournal.Light backup) throws Exception {
        var updated = new LinkedHashMap<>(lights);
        updated.put(backup.identity(), backup);
        journal.saveBrightness(updated);
        lights.put(backup.identity(), backup);
    }

    // Recover an unfinished phone scale change left by versions 0.4.78 and 0.4.79.
    private void restorePhoneScale() throws Exception {
        var backup = phoneScaleBackup;
        var panel = phonePanel(displays.list());
        if (panel == null || !("phone:" + panel.physical).equals(backup.identity())) {
            throw new IllegalStateException("Chưa xác minh được panel điện thoại");
        }
        PhoneScaleController.apply(backup.original(), backup.userId());
        journal.clearPhoneScale();
        phoneScaleBackup = null;
    }

    @Override public Bundle scaleDisplay(int displayId, String identity, int width, int height, int density) {
        return work(() -> {
            var screen = displayId > Display.DEFAULT_DISPLAY ? displays.external(displayId, identity) : null;
            if (screen == null && identity != null && !identity.isEmpty()) {
                screen = unique(displays.list(), identity);
            }
            if (screen == null) return response(false, "Chưa xác minh được màn hình ngoài");
            requireJournal();
            var before = DexScaleController.read(screen.id);
            if (before == null || !before.valid()) return response(false, "Chưa đọc được Scale hiện tại để phục hồi");
            int user = DexScaleController.currentUserId();
            var backup = scaledDisplays.get(screen.identity);
            if (backup != null && backup.user() != user) throw new IllegalStateException("Scale belongs to a different Android user");
            var previous = backup == null ? before : backup.original();
            boolean sizeOwned = backup != null && before.sameSize(backup.applied());
            boolean dpiOwned = backup != null && before.baseDpi() == backup.applied().baseDpi();
            var original = new DexScaleController.Info(before.initWidth(), before.initHeight(),
                    sizeOwned ? previous.baseWidth() : before.baseWidth(),
                    sizeOwned ? previous.baseHeight() : before.baseHeight(), before.initDpi(),
                    dpiOwned ? previous.baseDpi() : before.baseDpi());
            var expected = DexScaleController.target(before, width, height, density);
            storeScale(screen.identity, new RecoveryJournal.Scale(user, original, expected, before));
            DexScaleController.Info applied = null;
            Exception applyError = null;
            try {
                applied = DexScaleController.apply(screen.id, width, height, density);
            } catch (Exception error) {
                applyError = error;
                applied = DexScaleController.read(screen.id);
            }
            boolean sizeOk = applied != null && applied.sameSize(expected);
            boolean dpiOk = applied != null && applied.baseDpi() == expected.baseDpi();
            if (applyError != null || !sizeOk || !dpiOk) {
                String failureReason;
                if (applyError != null) {
                    failureReason = "Firmware từ chối cấu hình Scale (" + describe(applyError) + ")";
                } else if (!dpiOk) {
                    failureReason = "Firmware không chấp nhận " + expected.baseDpi()
                            + " DPI (thực tế: " + applied.baseDpi() + " DPI)";
                } else {
                    failureReason = "Firmware không chấp nhận kích thước " + expected.baseWidth() + " × "
                            + expected.baseHeight() + " (thực tế: " + applied.baseWidth() + " × " + applied.baseHeight() + ")";
                }
                int revertW = before.customSize() ? before.baseWidth() : 0;
                int revertH = before.customSize() ? before.baseHeight() : 0;
                int revertDpi = before.customDpi() ? before.baseDpi() : 0;
                try {
                    var reverted = DexScaleController.apply(screen.id, revertW, revertH, revertDpi);
                    if (reverted != null && reverted.sameSize(before) && reverted.baseDpi() == before.baseDpi()) {
                        storeScale(screen.identity,
                                reverted.sameSize(original) && reverted.baseDpi() == original.baseDpi()
                                        ? null : new RecoveryJournal.Scale(user, original, reverted, reverted));
                        message = failureReason + "; đã khôi phục cấu hình trước đó";
                        Bundle fail = response(false, message);
                        DexScaleController.writeToBundle(fail, reverted);
                        return fail;
                    }
                    if (reverted != null) {
                        storeScale(screen.identity, new RecoveryJournal.Scale(user, original, reverted, reverted));
                    }
                } catch (Exception ignored) {
                    // Keep existing RecoveryJournal entry so recovery can finish later.
                }
                message = failureReason + "; chưa xác minh được khôi phục";
                Bundle fail = response(false, message);
                if (applied != null) DexScaleController.writeToBundle(fail, applied);
                return fail;
            }
            storeScale(screen.identity, applied.sameSize(original) && applied.baseDpi() == original.baseDpi()
                    ? null : new RecoveryJournal.Scale(user, original, applied, applied));
            if (width <= 0 && height <= 0 && density <= 0) {
                message = "Đã khôi phục Scale mặc định cho màn hình ngoài";
            } else {
                String sizePart = applied.baseWidth() + " × " + applied.baseHeight();
                String dpiPart = applied.baseDpi() + " DPI";
                message = "Đã áp dụng Scale DeX · " + sizePart + " · " + dpiPart;
            }
            Bundle out = response(true, message);
            DexScaleController.writeToBundle(out, applied);
            return out;
        });
    }

    private void storeScale(String identity, RecoveryJournal.Scale value) throws Exception {
        var updated = new LinkedHashMap<>(scaledDisplays);
        if (value == null) updated.remove(identity);
        else updated.put(identity, value);
        journal.saveExternalScales(updated);
        scaledDisplays.clear();
        scaledDisplays.putAll(updated);
    }

    @Override public Bundle restore() { return work(() -> beginRestore(false)); }

    private boolean hasOwnedChanges() {
        return state != null || samsung != null || pacing != null || externalPacing != null
                || externalPolicy != null || systemRefresh != null || phoneScaleBackup != null
                || phoneTrial != null || !lights.isEmpty() || !scaledDisplays.isEmpty();
    }

    private boolean hasPendingPackageCleanup(java.util.List<DisplayDetectionManager.Screen> screens) {
        boolean connectedLights = lights.keySet().stream().anyMatch(id -> unique(screens, id) != null);
        boolean connectedScaled = scaledDisplays.keySet().stream().anyMatch(id -> unique(screens, id) != null);
        return state != null || samsung != null || pacing != null || externalPacing != null
                || externalPolicy != null || systemRefresh != null || phoneScaleBackup != null
                || phoneTrial != null || connectedLights || connectedScaled;
    }

    private void requestSamsungRestore() throws Exception {
        journal.saveSamsung(samsung, false);
        samsungRestore = true;
    }

    @Override public Bundle prepareForPackageChange() {
        return work(() -> {
            requireJournal();
            packageChangeInProgress = true;
            workspaceRecovery.releaseForPackageChange(SystemClock.elapsedRealtime());
            if (samsung != null && !samsungRestore) requestSamsungRestore();
            if (phoneTrial != null) settlePhoneTrial(false);
            if (externalPolicy != null) {
                var current = AppPacingController.read(externalPolicy.panelPhysical());
                if (current.equals(externalPolicy.applied())) {
                    AppPacingController.write(externalPolicy.panelPhysical(), externalPolicy.original());
                    if (!AppPacingController.read(externalPolicy.panelPhysical()).equals(externalPolicy.original())) {
                        throw new IllegalStateException("External pacing was not restored");
                    }
                }
                journal.saveExternalPolicy(null);
                externalPolicy = null;
            }
            if (systemRefresh != null) {
                SystemRefreshPolicy.restoreOwnedSettings(systemRefresh);
                journal.saveSystemRefresh(null);
                systemRefresh = null;
            }
            Bundle out = beginRestore(true);
            boolean pendingCleanup = hasPendingPackageCleanup(displays.list());
            out.putBoolean("pendingCleanup", pendingCleanup);
            out.putBoolean("deferredRecovery", hasOwnedChanges() && !pendingCleanup);
            return out;
        });
    }

    private Bundle beginRestore(boolean allowDeferredDisconnected) throws Exception {
        var screens = displays.list();
        for (var entry : new ArrayList<>(scaledDisplays.entrySet())) {
            var backup = entry.getValue();
            var screen = unique(screens, entry.getKey());
            if (screen == null) {
                if (allowDeferredDisconnected) continue;
                throw new IllegalStateException("Reconnect the display to restore its Scale.");
            }
            if (DexScaleController.currentUserId() != backup.user()) throw new IllegalStateException("Wrong user for display Scale");
            var current = DexScaleController.read(screen.id);
            if (current == null || !current.valid()) throw new IllegalStateException("Could not read the current display Scale");
            var original = backup.original();
            boolean sizeOwned = current.sameSize(backup.applied()) || current.sameSize(backup.prior());
            boolean dpiOwned = current.baseDpi() == backup.applied().baseDpi() || current.baseDpi() == backup.prior().baseDpi();
            var restored = DexScaleController.apply(screen.id,
                     original.customSize() ? original.baseWidth() : 0,
                     original.customSize() ? original.baseHeight() : 0,
                     original.customDpi() ? original.baseDpi() : 0, sizeOwned, dpiOwned);
            if (restored == null || sizeOwned && !restored.sameSize(original)
                    || dpiOwned && restored.baseDpi() != original.baseDpi()) {
                throw new IllegalStateException("Could not verify the original display Scale.");
            }
            storeScale(entry.getKey(), null);
        }
        pacingRestore = pacing != null;
        phoneDisplayRestore = false;
        externalPacingRestore = externalPacing != null;
        if (state != null) store(DisplaySafetyManager.rollback(state, true));
        restoreLights.addAll(lights.keySet());
        tick();
        return response(true, state != null || samsungRestore || pacing != null || externalPacing != null || !lights.isEmpty() ? "Đang chờ xác minh khôi phục"
                : "Không còn thay đổi chờ khôi phục");
    }

    @Override public void watchShizuku(IBinder binder) {
        handler.post(() -> {
            if (shizuku != null) shizuku.unlinkToDeath(shizukuDeath, 0);
            shizuku = binder;
            try { shizuku.linkToDeath(shizukuDeath, 0); }
            catch (Exception ignored) { requestRestoreOnDeath(); }
        });
    }

    private void requestRestoreOnDeath() {
        handler.post(() -> {
            try {
                if (phoneTrial != null) settlePhoneTrial(false);
                if (state != null && state.pending()) {
                    store(DisplaySafetyManager.rollback(state, false));
                }
                tick();
            }
            catch (Exception e) { message = describe(e); }
        });
    }

    @Override public void destroy() {
        handler.removeCallbacks(samsungObserverTask);
        if (samsungSettingsObserver != null) {
            try { SamsungHighRefresh.resolveShellContext(appContext).getContentResolver().unregisterContentObserver(samsungSettingsObserver); }
            catch (Exception ignored) {}
            samsungSettingsObserver = null;
        }
        if (displayManager != null && panelWatcher != null) {
            try { displayManager.unregisterDisplayListener(panelWatcher); } catch (Exception ignored) {}
        }
        prepareForPackageChange();
        System.exit(0);
    }

    static Bundle response(boolean ok, String message) {
        Bundle b = new Bundle();
        b.putBoolean("ok", ok);
        b.putString("message", message);
        return b;
    }

    private static String describe(Exception e) {
        String detail = e.getMessage();
        return e.getClass().getSimpleName() + (detail == null ? "" : " · " + detail);
    }
}
