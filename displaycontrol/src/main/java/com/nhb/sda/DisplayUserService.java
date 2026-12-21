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
    private String liveForcedPhysical = "";
    private final AdaptivePacingController adaptiveController = new AdaptivePacingController();
    private final InputActivityMonitor inputMonitor;
    private RenderRateCapability.AdaptiveCapability activeAdaptiveCap;
    private boolean adaptiveEnabled;
    private String adaptiveIdentity = "";
    private int adaptiveTargetHz;
    private int adaptiveAppliedHz;
    private AppPacingController.Policy adaptivePhoneOriginal;
    private boolean adaptivePhonePinned;
    private AppPacingController.Policy adaptiveExternalOriginal;
    private String adaptiveExternalPhysical = "";
    private boolean adaptiveExternalIdlePinned;
    private boolean adaptiveExternalIdleUnsupported;
    private String adaptiveExtIdleDiag = "";
    private boolean adaptivePhoneOffPaused;
    private boolean adaptiveLastPhoneOff;
    private int adaptiveOffHighRefreshMisses;
    private String adaptiveCapReason = "";
    private String adaptiveLastIdleError = "";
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
    private boolean samsungRestore;
    private boolean samsungNeedsApply;
    private final Map<String, RecoveryJournal.Light> lights = new LinkedHashMap<>();
    private final HashSet<String> restoreLights = new HashSet<>();
    private final Map<String, Integer> lightDisplayIds = new LinkedHashMap<>();
    private final Map<String, RecoveryJournal.Scale> scaledDisplays = new LinkedHashMap<>();
    private long nextRollbackWrite;
    private String message = "";
    private String modeUnavailable = "";
    private String lastRecoveryBlocker = "";
    private boolean samsungApiAvailable;
    private IBinder shizuku;
    private final IBinder.DeathRecipient shizukuDeath = () -> requestRestoreOnDeath();
    private android.hardware.display.DisplayManager displayManager;
    private android.hardware.display.DisplayManager.DisplayListener panelWatcher;
    private android.database.ContentObserver samsungSettingsObserver;

    public DisplayUserService(Context context) {
        this.appContext = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        displays = new DisplayDetectionManager(null);
        mode = new ExternalDisplayModeController(displays, surface);
        light = new BrightnessController(new DDCController(context), displays);
        thread.start();
        handler = new Handler(thread.getLooper());
        inputMonitor = new InputActivityMonitor(appContext, handler, new InputActivityMonitor.Listener() {
            @Override public void onUserActivity(String source) {
                if (!adaptiveEnabled) return;
                var step = adaptiveController.onUserActivity(SystemClock.elapsedRealtime());
                if (step.action() == AdaptivePacingController.Action.APPLY_TARGET) {
                    applyAdaptiveStepSafe(step);
                }
                scheduleAdaptiveTick();
            }

            @Override public void onMotionChanged(boolean highMotionOrGame) {
                // Input-only mode: Adaptive boosts strictly on mouse, keyboard, or touch input.
            }
        });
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
                if (journal.adaptiveSession() != null) {
                    // Clear stale Adaptive marker across UserService restarts; saved profile / user action re-enables explicitly.
                    journal.saveAdaptiveSession(null);
                }

                pacing = journal.pacing();
                externalPolicy = journal.externalPolicy();
                systemRefresh = journal.systemRefresh();
                pacingRestore = pacing != null;
                phoneDisplayRestore = pacing != null && !pacing.wiredDisplay().isEmpty();
                if (pacing == null && (externalPolicy != null || systemRefresh != null)) {
                    restoreExternalAndSystemPolicy();
                }
                registerPanelWatcher(context);
                registerSamsungObserver();
                state = journal.mode();
                qualcommSignature = journal.qualcommSignature();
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
    private final Runnable adaptiveWatchdog = this::tickAdaptiveOnly;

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
            if (adaptiveEnabled && adaptiveController.isEnabled()) {
                tickAdaptive(screens, confirmedReconnecting, now);
            }
            boolean stateNeedsRollback = state != null && (state.rollback() || state.pending()
                    && SystemClock.elapsedRealtime() >= state.deadline());
            if (DisplayRestoreOwnership.shouldResetExternalPacing(externalPacing != null,
                    !liveForcedPhysical.isEmpty(), externalPacingRestore,
                    externalPacing != null && unique(screens, externalPacing.identity()) == null,
                    confirmedReconnecting, samsungRestore, stateNeedsRollback)) {
                try { resetExternalPacing(); }
                catch (Exception pacingError) { message = describe(pacingError); }
            }
            if (pacing != null && !adaptiveEnabled) try {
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
                    try {
                        disableSamsung();
                    } catch (Exception samsungError) {
                        if (inspectHighRefresh(true).systemState() == SamsungHighRefresh.SystemState.OFF) {
                            clearStaleManagedSamsungSession();
                        } else {
                            throw samsungError;
                        }
                    }
                } else {
                    var hrInspect = inspectHighRefresh(false);
                    if (!samsungNeedsApply && hrInspect.systemState() == SamsungHighRefresh.SystemState.OFF) {
                        clearStaleManagedSamsungSession();
                    } else if (target == null && !confirmedReconnecting && now >= samsungReconnectUntil) {
                        samsungNeedsApply = true;
                    } else if (target != null && samsungNeedsApply && !confirmedReconnecting
                            && screens.stream().filter(DisplayDetectionManager.Screen::external).count() == 1) {
                        if (!verifiedSamsung(target)) {
                            var backend = activeSamsungBackend != SamsungHighRefresh.Backend.UNKNOWN
                                    ? activeSamsungBackend : hrInspect.backend();
                            SamsungHighRefresh.setWithBackend(appContext, backend, true);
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
            lastRecoveryBlocker = "";
        } catch (Exception error) {
            message = describe(error);
            lastRecoveryBlocker = message;
        } finally {
            schedule();
        }
    }

    private void schedule() {
        handler.removeCallbacks(watchdog);
        if (journal != null && hasOwnedChanges()) {
            long delay = state != null && state.pending()
                    ? Math.max(0, Math.min(500, state.deadline() - SystemClock.elapsedRealtime())) : 2000;
            if (pacing != null && !phonePacing() && !pacingRestore) delay = Math.min(delay, 700);
            if (phoneTrial != null) delay = Math.min(delay, Math.max(0,
                    Math.min(500, phoneTrial.deadline() - SystemClock.elapsedRealtime())));
            handler.postDelayed(watchdog, delay);
        }
        scheduleAdaptiveTick();
    }

    private void scheduleAdaptiveTick() {
        handler.removeCallbacks(adaptiveWatchdog);
        if (!adaptiveEnabled || !adaptiveController.isEnabled()) return;
        long delay = adaptiveController.nextDeadlineDelayMs(SystemClock.elapsedRealtime());
        if (delay >= 0) {
            handler.postDelayed(adaptiveWatchdog, delay);
        }
    }

    private void tickAdaptiveOnly() {
        if (!adaptiveEnabled || !adaptiveController.isEnabled()) return;
        try {
            long now = SystemClock.elapsedRealtime();
            var screens = displays.list();
            boolean confirmedMissing = state != null && !state.rollback() && !state.pending()
                    && state.confirmed() != null && unique(screens, state.identity()) == null;
            boolean confirmedReconnecting = confirmedMissing && confirmedDisplayMissingSince >= 0
                    && now - confirmedDisplayMissingSince < 3000;
            tickAdaptive(screens, confirmedReconnecting, now);
        } catch (Exception error) {
            message = describe(error);
        } finally {
            scheduleAdaptiveTick();
        }
    }

    private static DisplayDetectionManager.Screen unique(
            java.util.List<DisplayDetectionManager.Screen> screens, String identity) {
        return DisplayRecoveryManager.uniqueConnectedExternal(screens, identity);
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

    private boolean verifiedManual(DisplayDetectionManager.Screen screen, ModeSpec expected) {
        if (!mode.verified(screen, expected)) return false;
        if (qualcommSignature.isEmpty()) return true;
        try {
            var composer = QualcommModeController.open();
            var timing = QualcommModeController.uniqueMatch(composer.timings(), expected);
            return timing != null && timing.index() == composer.active();
        } catch (Exception ignored) {
            return false;
        }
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
        requireJournal();
        journal.save(value, value == null ? "" : qualcommSignature);
        state = value;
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
                lastRecoveryBlocker = message;
                result = response(false, message);
            } finally {
                schedule();
            }
            var screens = displays.list();
            boolean pendingCleanup = hasPendingPackageCleanup(screens);
            boolean recoveringNow = isRecoveringNow(screens);
            DisplayRecoveryManager.inspectServiceState(
                    screens, scaledDisplays, lights, ownership(),
                    recoveringNow, pendingCleanup, lastRecoveryBlocker)
                    .writeToBundle(result);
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
            String ownForcedPhysical = !liveForcedPhysical.isEmpty()
                    ? liveForcedPhysical
                    : (externalPacing != null && !externalPacingRestore ? externalPacing.physical() : "");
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
            if (adaptiveEnabled && adaptiveController.isEnabled()) {
                pacingSource = adaptiveController.state() == AdaptivePacingController.State.POWER_SAVING
                        ? DisplayCapability.PacingSource.PHONE_PANEL
                        : (activeAdaptiveCap != null && activeAdaptiveCap.useExternalForHigh()
                                ? DisplayCapability.PacingSource.EXTERNAL_MONITOR
                                : DisplayCapability.PacingSource.PHONE_PANEL);
                pacingOwnership = "MANAGED";
                syncedPacingRate = adaptiveAppliedHz > 0 ? adaptiveAppliedHz : adaptiveController.currentTargetHz();
            } else if (externalPacing != null && !externalPacingRestore) {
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
            var hrInspect = inspectHighRefresh(diagnostics || (external.size() == 1 && !pendingModeSwitch));
            if (samsungSession && !samsungNeedsApply && hrInspect.systemState() == SamsungHighRefresh.SystemState.OFF) {
                clearStaleManagedSamsungSession();
                samsungSession = false;
            }
            SamsungHighRefresh.SystemState sysState = hrInspect.systemState();
            if (sysState == SamsungHighRefresh.SystemState.UNKNOWN
                    && ((samsungSession && !samsungNeedsApply) || legacyHighRefresh)) {
                sysState = SamsungHighRefresh.SystemState.ON;
            }
            var hrOwnership = SamsungHighRefresh.resolveOwnership(sysState, samsungSession || legacyHighRefresh);
            boolean externalHighRefresh = hrOwnership == SamsungHighRefresh.Ownership.EXTERNAL
                    && sysState == SamsungHighRefresh.SystemState.ON;

            out.putInt("pacingRate", syncedPacingRate);
            out.putBoolean("externalPacing", pacingCodes != null);
            out.putBoolean("pacingExternal", pacingExternal);
            out.putString("pacingOwnership", pacingOwnership);
            out.putString("pacingForcedId", sfStatus.forcedDisplayId());
            out.putString("pacingActiveSourceId", sfStatus.sourceDisplayId());
            out.putBoolean("samsungApiSupported", samsungApiAvailable);
            out.putBoolean("qualcommApiSupported", qualcommApi);
            out.putBoolean("legacyPacingSupported", legacyPacingSupported);
            out.putBoolean("legacyHighRefresh", legacyHighRefresh);
            out.putBoolean("highRefreshExternal", externalHighRefresh);
            out.putBoolean("highRefreshActive", samsungSession || externalHighRefresh || legacyHighRefresh);
            out.putString("highRefreshSystemState", sysState.name());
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

            boolean highRefreshActive = samsungSession || externalHighRefresh || legacyHighRefresh;
            var wiredForAdaptive = external.stream().filter(DisplayDetectionManager.Screen::wired)
                    .collect(java.util.stream.Collectors.toList());
            var singleWiredAdaptive = wiredForAdaptive.size() == 1 ? wiredForAdaptive.get(0) : null;
            ModeSpec adaptiveLink = null;
            if (singleWiredAdaptive != null) {
                adaptiveLink = !singleWiredAdaptive.physical.isEmpty()
                        ? surface.activeMode(singleWiredAdaptive.physical) : null;
                if (adaptiveLink == null) adaptiveLink = ModeSpec.of(singleWiredAdaptive.active);
            }
            boolean activeExternalPacingOver60 = externalPacing != null && !externalPacingRestore && externalPacing.rate() > 60;
            boolean verifiedHighSignalUnlocked = adaptiveLink != null && adaptiveLink.hz() > 60.5f
                    && sysState != SamsungHighRefresh.SystemState.OFF;
            boolean adaptiveHighRefreshReady = highRefreshActive || activeExternalPacingOver60
                    || verifiedHighSignalUnlocked || adaptiveEnabled;

            out.putBoolean("adaptiveHighRefreshReady", adaptiveHighRefreshReady);
            out.putBoolean("adaptiveEnabled", adaptiveEnabled);
            out.putString("adaptiveState", adaptiveController.state().name());
            out.putInt("adaptiveTargetHz", adaptiveTargetHz);
            out.putInt("adaptiveAppliedHz", adaptiveAppliedHz);
            out.putBoolean("adaptivePhoneOffPaused", adaptivePhoneOffPaused);
            out.putBoolean("adaptiveMotionLocked", false);
            out.putString("adaptiveBlockedReason", adaptiveEnabled ? adaptiveLastIdleError : "");
            out.putString("adaptiveExtIdleDiag", adaptiveEnabled ? adaptiveExtIdleDiag : "");
            out.putString("inputBackend", inputMonitor != null ? inputMonitor.backend().name() : "NONE");
            out.putInt("inputDumpBytes", inputMonitor != null ? inputMonitor.lastDumpBytes() : 0);
            out.putInt("inputSigLen", inputMonitor != null ? inputMonitor.lastSigLength() : 0);
            if (!adaptiveHighRefreshReady || singleWiredAdaptive == null || singleWiredAdaptive.physical.isEmpty()) {
                out.putBoolean("adaptiveCapable", false);
                out.putString("adaptiveReason", !adaptiveHighRefreshReady ? "HIGH_REFRESH_OFF" : "NO_EXTERNAL_SIGNAL");
            } else if (pendingModeSwitch) {
                out.putBoolean("adaptiveCapable", adaptiveEnabled);
                out.putString("adaptiveReason", adaptiveEnabled ? "OK" : "MODE_TRIAL_ACTIVE");
            } else {
                int probeTargetHz = adaptiveTargetHz > 60 ? adaptiveTargetHz
                        : (syncedPacingRate > 0 ? syncedPacingRate
                        : (adaptiveLink != null ? Math.round(adaptiveLink.hz()) : 60));
                if (probeTargetHz <= 60) {
                    out.putBoolean("adaptiveCapable", false);
                    out.putString("adaptiveReason", "RATE_60HZ_OR_LESS");
                } else {
                    ModeSpec phoneActiveForAdaptive = panel != null ? surface.activeMode(panel.physical) : null;
                    if (phoneActiveForAdaptive == null && panel != null) phoneActiveForAdaptive = ModeSpec.of(panel.active);
                    java.util.List<AppPacingController.PanelMode> phoneModesForAdaptive = phonePanelOk
                            ? safePanelModes(panel.physical) : java.util.List.of();
                    boolean phoneRenderCapsForAdaptive = phonePanelOk && AppPacingController.supportsRenderRateRanges(panel.physical);
                    boolean extReadyForAdaptive = pacingCodes != null
                            && sfOwnership != SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED
                            && sfOwnership != SurfaceFlingerController.PacesetterOwnership.UNKNOWN;
                    var assessed = RenderRateCapability.assessAdaptive(
                            probeTargetHz, adaptiveLink, extReadyForAdaptive, phonePanelOk,
                            phoneActiveForAdaptive, phoneModesForAdaptive, phoneRenderCapsForAdaptive, sfOwnership);
                    out.putBoolean("adaptiveCapable", assessed.supported());
                    out.putString("adaptiveReason", assessed.supported() ? "OK" : assessed.reasonCode());
                }
            }

            var desktop = WiredDexController.status();
            out.putBoolean("dex", desktop.dual());
            out.putString("dexStatus", desktop.label());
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
                    boolean verified = verifiedManual(screen, requested);
                    out.putBoolean("verified", verified);
                    if (verified) out.putString("verifiedMode", requested.width() + " × " + requested.height()
                            + " · " + RefreshRateMonitor.hz(requested.hz()) + " Hz");
                }
                if (state != null && !state.pending() && !state.rollback() && state.identity().equals(screen.identity)) {
                    out.putBoolean("managed", verifiedManual(screen, state.confirmed()));
                    out.putString("confirmed", state.confirmed().encode());
                    out.putString("name", screen.name);
                }
                if (legacyExternalActive && phoneTrial == null && pacing.externalIdentity().equals(screen.identity)) {
                    ModeSpec link = !screen.physical.isEmpty() ? surface.activeMode(screen.physical) : null;
                    if (link == null) link = ModeSpec.of(screen.active);
                    if (link != null) {
                        out.putBoolean("managed", true);
                        out.putString("target", screen.identity);
                        out.putString("confirmed", new ModeSpec(link.width(), link.height(), pacing.appHz()).encode());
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
            stopAdaptiveEngine(false);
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
            if (!modeUnavailable.isEmpty() && ownsSamsungDisplay(identity) && screen.wired()) {
                return beginQualcommTrial(screen, ModeSpec.of(desired));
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
            try { composer.reconnectTo(requested, signature); }
            catch (Exception error) { reconnectFailure = error; }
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
            ModeSpec activeSignal = !target.physical.isEmpty() ? surface.activeMode(target.physical) : null;
            if (activeSignal == null) activeSignal = ModeSpec.of(target.active);
            boolean externalUnlocked = hrInspect.systemState() == SamsungHighRefresh.SystemState.ON
                    || (activeSignal != null && activeSignal.hz() > 60.1f
                    && hrInspect.systemState() != SamsungHighRefresh.SystemState.OFF);
            if (externalUnlocked) {
                if (surface.ownership(externalPacing != null ? externalPacing.physical() : "")
                        == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
                    return response(false, "SurfaceFlinger đang bị phiên hoặc ứng dụng khác điều khiển nguồn nhịp");
                }
                if (pacingCodes == null) {
                    return enableLegacyHighRefresh(screens, target, identity);
                }
                String hzLabel = activeSignal == null ? "" : " (" + RefreshRateMonitor.hz(activeSignal.hz()) + " Hz)";
                String note = hrInspect.systemState() == SamsungHighRefresh.SystemState.ON
                        ? "High Refresh đã được bật từ bên ngoài" + hzLabel + ". Bạn có thể chọn trực tiếp độ phân giải và tần số bên dưới."
                        : "Màn hình ngoài đang chạy sẵn trên 60 Hz" + hzLabel + ". Có thể chọn trực tiếp tần số bên dưới mà không cần bật lại API Samsung.";
                message = note;
                var out = response(true, note);
                out.putBoolean("externalUnlocked", true);
                return out;
            }
            if (hrInspect.backend() == SamsungHighRefresh.Backend.UNKNOWN
                    || hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY
                    || hrInspect.capability() == SamsungHighRefresh.Capability.UNSUPPORTED) {
                if (hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY) {
                    return response(false, "Legacy SettingsProvider chỉ cho phép đọc dưới Shizuku UID 2000; hãy bật trực tiếp trong Good Lock MultiStar");
                }
                if (pacingCodes != null && !target.physical.isEmpty() && modeUnavailable.isEmpty()
                        && surface.idleForModeChange()) {
                    ModeSpec baseExt = activeSignal != null ? activeSignal : ModeSpec.of(target.active);
                    ModeSpec highestExt = null;
                    if (baseExt != null && target.modes != null) {
                        for (Display.Mode candidateMode : target.modes) {
                            ModeSpec spec = ModeSpec.of(candidateMode);
                            if (spec != null && spec.width() == baseExt.width() && spec.height() == baseExt.height()
                                    && spec.hz() > Math.max(60.5f, baseExt.hz() + 0.5f)
                                    && (highestExt == null || spec.hz() > highestExt.hz())) {
                                highestExt = spec;
                            }
                        }
                    }
                    if (highestExt != null) {
                        return appPacing(identity, highestExt.encode(), false, "");
                    }
                }
                return enableLegacyHighRefresh(screens, target, identity);
            }
            if (target.physical.isEmpty()) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            ModeSpec baseline = ModeSpec.of(target.active);
            if (baseline == null || !mode.verified(target, baseline) || !surface.idleForModeChange()) {
                return response(false, "Cần mode DeX chuẩn đã xác minh và SurfaceFlinger không bị ứng dụng khác điều khiển");
            }
            var session = new SamsungHighRefresh.Session(identity, baseline);
            activeSamsungBackend = hrInspect.backend();
            journal.saveSamsung(session, true);
            samsung = session;
            samsungReconnectUntil = SystemClock.elapsedRealtime() + 15_000;
            try {
                SamsungHighRefresh.setWithBackend(appContext, activeSamsungBackend, true);
            } catch (SamsungHighRefresh.ReadOnlyBackendException readOnly) {
                legacyProviderReadOnly = true;
                samsung = null;
                activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
                journal.saveSamsung(null, false);
                throw readOnly;
            } catch (Exception error) {
                samsungNeedsApply = true;
                throw error;
            }
            message = "Đã gửi lệnh bật High Refresh (" + activeSamsungBackend.name()
                    + "). Khi màn hình kết nối lại, chọn độ phân giải và Hz để thử.";
            return response(true, message);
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
        if (target == null || !target.wired()) return false;
        ModeSpec active = ModeSpec.of(target.active);
        return samsung.improved(active) && mode.verified(target, active);
    }

    @Override public Bundle disableSamsungHighRefresh() {
        return work(() -> {
            requireJournal();
            if (samsung == null) {
                if (pacing != null && !phonePacing()) {
                    phoneTrial = null;
                    phoneBeforeTrial = null;
                    phoneTrialExternalMode = null;
                    releasePacing();
                    return response(true, "Đã tắt Phone Panel Pacing và khôi phục panel điện thoại");
                }
                var hrInspect = inspectHighRefresh(true);
                if (hrInspect.systemState() != SamsungHighRefresh.SystemState.ON) {
                    return response(true, "High Refresh đã tắt");
                }
                if (hrInspect.backend() == SamsungHighRefresh.Backend.UNKNOWN
                        || hrInspect.capability() == SamsungHighRefresh.Capability.READ_ONLY
                        || hrInspect.capability() == SamsungHighRefresh.Capability.UNSUPPORTED) {
                    return response(false, "Không thể tắt High Refresh được bật từ bên ngoài: backend chỉ đọc hoặc chưa được xác minh dưới Shizuku UID 2000");
                }
                resetExternalPacing();
                mode.clear();
                store(null);
                try {
                    SamsungHighRefresh.setWithBackend(appContext, hrInspect.backend(), false);
                } catch (SamsungHighRefresh.ReadOnlyBackendException readOnly) {
                    legacyProviderReadOnly = true;
                    throw readOnly;
                }
                message = "Đã tắt High Refresh (được bật từ bên ngoài) qua " + hrInspect.backend().name();
                return response(true, message);
            }
            journal.saveSamsung(samsung, false);
            samsungRestore = true;
            disableSamsung();
            return response(true, "Đã tắt Samsung High Refresh");
        });
    }

    private void disableSamsung() throws Exception {
        stopAdaptiveEngine(false);
        resetExternalPacing();
        if (!phonePacing()) releasePacing();
        mode.clear();
        var backend = activeSamsungBackend != SamsungHighRefresh.Backend.UNKNOWN
                ? activeSamsungBackend
                : (samsungApiAvailable ? SamsungHighRefresh.Backend.SAMSUNG_BINDER : SamsungHighRefresh.Backend.LEGACY_PROVIDER);
        SamsungHighRefresh.setWithBackend(appContext, backend, false);
        store(null);
        journal.saveSamsung(null, false);
        samsung = null;
        activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
        samsungRestore = false;
        samsungNeedsApply = false;
        message = "Đã tắt Samsung High Refresh";
    }

    private void clearStaleManagedSamsungSession() {
        try { stopAdaptiveEngine(false); } catch (Exception ignored) { }
        try { resetExternalPacing(); } catch (Exception ignored) { }
        try { mode.clear(); store(null); } catch (Exception ignored) { }
        try { if (journal != null) journal.saveSamsung(null, false); } catch (Exception ignored) { }
        samsung = null;
        activeSamsungBackend = SamsungHighRefresh.Backend.UNKNOWN;
        samsungRestore = false;
        samsungNeedsApply = false;
        message = "High Refresh đã được tắt từ bên ngoài";
    }

    private SamsungHighRefresh.Inspection inspectHighRefresh(boolean includeDumps) {
        var ins = SamsungHighRefresh.inspect(appContext, includeDumps);
        if (legacyProviderReadOnly && ins.backend() == SamsungHighRefresh.Backend.LEGACY_PROVIDER) {
            ins = new SamsungHighRefresh.Inspection(
                    ins.systemState(), ins.backend(), SamsungHighRefresh.Capability.READ_ONLY,
                    ins.getterResult(), ins.providerValue(), ins.dumpsysValue(),
                    ins.displayPortState(), ins.multiWindowValue(), ins.unverifiableReason());
        }
        lastSamsungInspection = ins;
        return ins;
    }

    private void registerSamsungObserver() {
        try {
            Context shellCtx = SamsungHighRefresh.resolveShellContext(appContext);
            samsungSettingsObserver = new android.database.ContentObserver(handler) {
                @Override public void onChange(boolean selfChange) {
                    handler.post(watchdog);
                }
            };
            shellCtx.getContentResolver().registerContentObserver(
                    SamsungHighRefresh.settingsUri(), true, samsungSettingsObserver);
            shellCtx.getContentResolver().registerContentObserver(
                    android.provider.Settings.Global.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
            shellCtx.getContentResolver().registerContentObserver(
                    android.provider.Settings.Secure.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
            shellCtx.getContentResolver().registerContentObserver(
                    android.provider.Settings.System.getUriFor(SamsungHighRefresh.KEY_HIGH_RESOLUTIONS),
                    false, samsungSettingsObserver);
        } catch (Exception ignored) {
            // Provider unavailable on firmware; continue cleanly without background observer.
        }
    }

    private boolean ownsSamsungDisplay(String identity) {
        return samsung != null && !samsungRestore && samsung.identity().equals(identity);
    }

    @Override public Bundle finishTrial(String token, boolean keep) {
        return work(() -> {
            if (phoneTrial != null && phoneTrial.token().equals(token)) {
                var trial = phoneTrial;
                boolean accepted = keep && SystemClock.elapsedRealtime() < trial.deadline();
                settlePhoneTrial(accepted);
                if (!accepted) return response(!keep, keep
                        ? "Phiên xác nhận đã hết hạn"
                        : "Đã yêu cầu về mode điện thoại trước đó");
                Bundle saved = response(true, trial.identity().startsWith("phone:")
                        ? "Đã lưu cấu hình màn hình điện thoại"
                        : "Đã lưu cấu hình Phone Panel Pacing");
                ModeSpec savedMode = phoneTrialExternalMode != null && !trial.identity().startsWith("phone:")
                        ? phoneTrialExternalMode : trial.requested();
                phoneTrialExternalMode = null;
                saved.putString("saved", savedMode.encode());
                if (trial.identity().startsWith("phone:")) {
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
            store(decision);
            if (decision.rollback()) {
                if (qualcommSignature.isEmpty()) tick();
                return response(!keep, keep ? "Phiên xác nhận đã hết hạn" : "Đã yêu cầu khôi phục mode");
            }
            pacingBeforeTrial = null;
            message = "Đã lưu cấu hình màn hình ngoài";
            Bundle result = response(true, message);
            result.putString("saved", state.confirmed().encode());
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
                    if (pacing != null && !phonePacing() && !pacingRestore) handler.post(watchdog);
                }
                @Override public void onDisplayRemoved(int displayId) {
                    if (pacing != null && !phonePacing() && !pacingRestore) handler.post(watchdog);
                }
                @Override public void onDisplayChanged(int displayId) {
                    if (pacing != null && !phonePacing() && !pacingRestore) handler.post(watchdog);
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
        String ownedPhysical = !liveForcedPhysical.isEmpty()
                ? liveForcedPhysical
                : (externalPacing != null ? externalPacing.physical() : "");
        if (externalPacing == null && ownedPhysical.isEmpty()) return;
        externalPacingRestore = true;
        var current = ExternalPacesetter.state(surface.scheduler());
        if (current == null) throw new IllegalStateException("Chưa đọc được nguồn nhịp để khôi phục");
        if (!ownedPhysical.isEmpty() && current.forced().equals(ownedPhysical)) {
            ExternalPacesetter.send(pacingCodes, null);
            var restored = ExternalPacesetter.state(surface.scheduler());
            if (restored == null || restored.forced().equals(ownedPhysical)) {
                throw new IllegalStateException("SurfaceFlinger chưa xác nhận gỡ nguồn nhịp ngoài");
            }
        }
        if (journal != null) journal.saveExternalPacing(null);
        externalPacing = null;
        liveForcedPhysical = "";
        externalPacingRestore = false;
    }

    private void forceExternalPacing(DisplayDetectionManager.Screen screen, int rate) throws Exception {
        String ownForced = !liveForcedPhysical.isEmpty()
                ? liveForcedPhysical
                : (externalPacing != null ? externalPacing.physical() : "");
        var policy = ExternalPacesetter.state(surface.scheduler());
        if (policy == null || !policy.forced().isEmpty()
                && (ownForced.isEmpty() || !policy.forced().equals(ownForced))) {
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
            liveForcedPhysical = screen.physical;
        } catch (Exception error) {
            externalPacingRestore = true;
            throw error;
        }
    }

    @Override public Bundle appPacing(String identity, String timing, boolean savedProfile, String savedPhoneTiming) {
        return work(() -> {
            if (timing != null && phoneScaleBackup != null) {
                return response(false, "Đang có thay đổi màn hình chưa kết thúc");
            }
            if (identity.startsWith("phone:")) return phonePacing(identity, timing);
            if ("".equals(timing)) {
                stopAdaptiveEngine(false);
                resetExternalPacing();
                if (!phonePacing()) releasePacing();
                return response(true, "Đã trả quyền điều chỉnh nhịp vẽ về Android");
            }
            requireJournal();
            if (timing != null && adaptiveEnabled && adaptiveIdentity.equals(identity)) {
                stopAdaptiveEngine(false);
            }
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
            var appHrInspect = lastSamsungInspection != null ? lastSamsungInspection : inspectHighRefresh(false);
            boolean externalUnlocked = appHrInspect.systemState() == SamsungHighRefresh.SystemState.ON
                    || (link.hz() > 60.1f && appHrInspect.systemState() != SamsungHighRefresh.SystemState.OFF);
            boolean qualcommApi = QualcommModeController.available();
            boolean useQualcomm = !modeUnavailable.isEmpty() && qualcommApi
                    && (ownsSamsungDisplay(identity) || externalUnlocked);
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
                ModeSpec requested = ModeSpec.parse(timing);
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
            ModeSpec choice = ModeSpec.parse(timing);
            if (!choices.contains(choice)) return response(false, "Màn hình ngoài không còn hỗ trợ mode đã chọn");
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
                if (target == null || !verifiedManual(target, choice)) {
                    if (state != null && state.pending()) store(DisplaySafetyManager.rollback(state, false));
                    return response(false, "Không xác minh được mode màn hình ngoài");

                }
            } else {
                if (!verifiedManual(target, choice)) {
                    return response(false, "Timing Qualcomm và SurfaceFlinger chưa khớp");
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
        });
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
            var applied = DexScaleController.apply(screen.id, width, height, density);
            if (applied == null || !applied.sameSize(expected) || applied.baseDpi() != expected.baseDpi()) {
                throw new IllegalStateException("Could not verify the requested display size and density");
            }
            storeScale(screen.identity, applied.sameSize(original) && applied.baseDpi() == original.baseDpi()
                    ? null : new RecoveryJournal.Scale(user, original, applied, applied));
            if (width <= 0 && height <= 0 && density <= 0) {
                message = "Đã khôi phục Scale mặc định cho màn hình ngoài";
            } else {
                String sizePart = applied != null ? applied.baseWidth() + " × " + applied.baseHeight()
                        : (width > 0 && height > 0 ? width + " × " + height : "Mặc định");
                String dpiPart = applied != null ? applied.baseDpi() + " DPI"
                        : (density > 0 ? density + " DPI" : "Mặc định");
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

    @Override public void notifyUserActivity() {
        if (adaptiveEnabled) {
            inputMonitor.onExternalActivity("app");
        }
    }

    @Override public Bundle setAdaptive(String identity, boolean enabled, int targetHz) {
        return work(() -> {
            requireJournal();
            if (!enabled) {
                return disableAdaptiveInternal(identity, targetHz);
            }
            if (pacingRestore || samsungRestore || phoneTrial != null
                    || state != null && (state.pending() || state.rollback())) {
                return response(false, "Đang có thay đổi màn hình chưa kết thúc");
            }
            if (identity == null || identity.isEmpty() || identity.startsWith("phone:")) {
                return response(false, "Chế độ này chỉ áp dụng cho màn hình ngoài có dây");
            }
            var screens = displays.list();
            var target = unique(screens, identity);
            if (target == null || !target.wired()
                    || screens.stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            if (target.physical.isEmpty()) {
                return response(false, "Chưa xác minh được Physical Display ID của màn hình ngoài");
            }
            var hrInspect = inspectHighRefresh(true);
            ModeSpec link = surface.activeMode(target.physical);
            if (link == null) link = ModeSpec.of(target.active);
            boolean hrOn = (samsung != null && !samsungRestore)
                    || hrInspect.systemState() == SamsungHighRefresh.SystemState.ON
                    || (pacing != null && !pacingRestore && !phonePacing() && verifiedExternalPhonePacing(phonePanel(screens)))
                    || (externalPacing != null && !externalPacingRestore && externalPacing.rate() > 60)
                    || (link != null && link.hz() > 60.5f && hrInspect.systemState() != SamsungHighRefresh.SystemState.OFF);
            if (!hrOn) {
                return response(false, "Hãy bật High Refresh trước khi bật Adaptive");
            }
            if (link == null) return response(false, "Chưa đọc được tín hiệu màn hình ngoài");

            int effectiveTarget = targetHz > 0 ? targetHz : Math.round(link.hz());
            if (effectiveTarget <= 60) {
                return response(false, "Tần số mục tiêu đang là 60 Hz; Adaptive chỉ hoạt động trên mức > 60 Hz");
            }

            var panel = phonePanel(screens);
            boolean phonePanelOk = canUsePhonePanel(panel);
            if (!phonePanelOk) {
                return response(false, "Firmware chưa hỗ trợ Phone Panel Pacing để giảm nhịp về 60 Hz khi nghỉ");
            }
            String ownForced = !liveForcedPhysical.isEmpty()
                    ? liveForcedPhysical
                    : (externalPacing != null ? externalPacing.physical() : "");
            var sfStatus = surface.inspect(surface.scheduler(), ownForced, target.physical, panel.physical);
            if (sfStatus.ownership() == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
                return response(false, "SurfaceFlinger đang bị ứng dụng khác điều khiển nguồn nhịp");
            }
            ModeSpec phoneActive = surface.activeMode(panel.physical);
            if (phoneActive == null) phoneActive = ModeSpec.of(panel.active);
            var phoneModes = AppPacingController.panelModes(panel.physical);
            boolean phoneRenderCaps = AppPacingController.supportsRenderRateRanges(panel.physical);
            boolean extPacesetterReady = pacingCodes != null
                    && sfStatus.ownership() != SurfaceFlingerController.PacesetterOwnership.UNSUPPORTED
                    && sfStatus.ownership() != SurfaceFlingerController.PacesetterOwnership.UNKNOWN;
            var cap = RenderRateCapability.assessAdaptive(
                    effectiveTarget, link, extPacesetterReady, true,
                    phoneActive, phoneModes, phoneRenderCaps, sfStatus.ownership());
            if (!cap.supported()) {
                stopAdaptiveEngine(false);
                adaptiveCapReason = cap.reasonCode();
                return response(false, adaptiveUnavailableMessage(cap.reasonCode()));
            }

            // Capture original phone policy ONCE so idle/wake transitions never overwrite it with our 60Hz cap.
            var currentPhonePolicy = AppPacingController.read(panel.physical);
            AppPacingController.Policy originalPhone = (adaptivePhoneOriginal != null)
                    ? adaptivePhoneOriginal
                    : ((pacing != null && !phonePacing() && pacing.panelPhysical().equals(panel.physical))
                            ? pacing.original() : currentPhonePolicy);
            var idlePolicy = AppPacingController.forPanelModeAndRenderRate(
                    cap.idlePanelMode(), cap.idleHz(), originalPhone.legacy());
            storePacing(new AppPacingController.Backup(
                    identity, panel.physical, originalPhone, idlePolicy, cap.idleHz(), identity, null));
            if (cap.useExternalForHigh() && pacingCodes != null) {
                var extBackup = new ExternalPacesetter.Backup(identity, target.physical, cap.highHz());
                journal.saveExternalPacing(extBackup);
                externalPacing = extBackup;
            }

            activeAdaptiveCap = cap;
            adaptiveCapReason = "";
            adaptiveLastIdleError = "";
            adaptivePhoneOriginal = originalPhone;
            adaptivePhonePinned = false;
            adaptiveExternalOriginal = null;
            adaptiveExternalPhysical = "";
            adaptiveExternalIdlePinned = false;
            adaptiveExternalIdleUnsupported = false;
            adaptiveExtIdleDiag = "";
            adaptivePhoneOffPaused = false;
            adaptiveLastPhoneOff = panel.displayState != Display.STATE_ON;
            adaptiveOffHighRefreshMisses = 0;
            adaptiveEnabled = true;
            adaptiveIdentity = identity;
            adaptiveTargetHz = cap.highHz();
            adaptiveAppliedHz = cap.highHz();
            long now = SystemClock.elapsedRealtime();
            var initStep = adaptiveController.configure(true, true, cap.highHz(), cap.idleHz(), now);
            applyAdaptiveStep(target, panel, initStep, now);
            journal.saveAdaptiveSession(new RecoveryJournal.AdaptiveSession(identity, cap.highHz()));
            inputMonitor.start();
            message = "Adaptive đã bật · Tối đa " + cap.highHz() + " Hz (nghỉ 3 giây về 60 Hz)";
            Bundle out = response(true, message);
            out.putInt("adaptiveTargetHz", cap.highHz());
            out.putInt("adaptiveAppliedHz", adaptiveAppliedHz);
            return out;
        });
    }

    private Bundle disableAdaptiveInternal(String identity, int restoreTargetHz) throws Exception {
        stopAdaptiveEngine(true);
        var screens = displays.list();
        String targetId = (identity != null && !identity.isEmpty()) ? identity : adaptiveIdentity;
        var target = !targetId.isEmpty() ? unique(screens, targetId) : null;
        boolean restoredNormal = false;
        if (target != null && target.wired() && !target.physical.isEmpty() && restoreTargetHz > 60) {
            ModeSpec link = surface.activeMode(target.physical);
            if (link == null) link = ModeSpec.of(target.active);
            if (link != null && Math.abs(link.hz() - restoreTargetHz) <= 0.5f && pacingCodes != null) {
                forceExternalPacing(target, Math.round(link.hz()));
                restoredNormal = true;
            }
        }
        message = restoredNormal
                ? "Đã tắt Adaptive và trả App Pacing về " + restoreTargetHz + " Hz"
                : "Đã tắt Adaptive an toàn";
        return response(true, message);
    }

    private void tickAdaptive(java.util.List<DisplayDetectionManager.Screen> screens,
                              boolean confirmedReconnecting, long now) {
        var target = unique(screens, adaptiveIdentity);
        if (target == null || !target.wired()) {
            if (confirmedReconnecting) return;
            try { stopAdaptiveEngine(true); } catch (Exception ignored) {}
            message = "Màn hình ngoài đã ngắt; đã dừng Adaptive an toàn";
            return;
        }
        var hrInspect = inspectHighRefresh(false);
        if (hrInspect.systemState() == SamsungHighRefresh.SystemState.OFF && samsung == null) {
            ModeSpec activeLink = !target.physical.isEmpty() ? surface.activeMode(target.physical) : null;
            if (activeLink == null) activeLink = ModeSpec.of(target.active);
            boolean signalStillHigh = activeLink != null && activeLink.hz() > 60.5f;
            adaptiveOffHighRefreshMisses++;
            if (!signalStillHigh || adaptiveOffHighRefreshMisses >= 3) {
                try { stopAdaptiveEngine(true); } catch (Exception ignored) {}
                message = "Hệ thống hoặc ứng dụng khác đã đổi cấu hình tần số; Adaptive đã dừng";
                return;
            }
        } else {
            adaptiveOffHighRefreshMisses = 0;
        }
        var panel = phonePanel(screens);
        boolean phoneOff = panel == null || panel.displayState != Display.STATE_ON;
        if (adaptiveLastPhoneOff && !phoneOff) {
            // Phone panel just woke up: immediately clear pause & backoff without reopening the app.
            adaptivePhoneOffPaused = false;
            if ("PHONE_PANEL_OFF".equals(adaptiveLastIdleError)
                    || adaptiveLastIdleError.startsWith("EXT_")) {
                adaptiveLastIdleError = "";
            }
            adaptiveController.clearFailureBackoff();
        } else if (!adaptiveLastPhoneOff && phoneOff && adaptivePhonePinned) {
            // Phone panel turned off while pinned as pacesetter: release phone panel immediately
            // so external DeX stays live and switch to external render-rate pacing when supported.
            releasePhonePanelToExternal(target, panel);
            if (adaptiveController.state() == AdaptivePacingController.State.POWER_SAVING) {
                if (!tryApplyExternalIdle60(target, activeAdaptiveCap, now)) {
                    adaptivePhoneOffPaused = true;
                    adaptiveLastIdleError = adaptiveExtIdleDiag.isEmpty() ? "PHONE_PANEL_OFF" : adaptiveExtIdleDiag;
                    adaptiveAppliedHz = adaptiveTargetHz;
                }
            }
        }
        adaptiveLastPhoneOff = phoneOff;
        String ownForced = !liveForcedPhysical.isEmpty()
                ? liveForcedPhysical
                : (externalPacing != null ? externalPacing.physical() : "");
        var sfStatus = surface.inspect(surface.scheduler(), ownForced, target.physical,
                panel != null ? panel.physical : "");
        if (sfStatus.ownership() == SurfaceFlingerController.PacesetterOwnership.CONFLICT) {
            try { stopAdaptiveEngine(false); } catch (Exception ignored) {}
            message = "Ứng dụng khác đang điều khiển SurfaceFlinger; Adaptive nhường quyền";
            return;
        }
        var step = adaptiveController.onTick(now);
        if (step.action() == AdaptivePacingController.Action.APPLY_TARGET
                || step.action() == AdaptivePacingController.Action.APPLY_IDLE_60) {
            applyAdaptiveStep(target, panel, step, now);
        }
        inputMonitor.setPowerSavingActive(adaptiveController.state() == AdaptivePacingController.State.POWER_SAVING);
    }

    private void applyAdaptiveStepSafe(AdaptivePacingController.Step step) {
        try {
            var screens = displays.list();
            var target = unique(screens, adaptiveIdentity);
            var panel = phonePanel(screens);
            if (target == null) {
                stopAdaptiveEngine(true);
                return;
            }
            applyAdaptiveStep(target, panel, step, SystemClock.elapsedRealtime());
        } catch (Exception error) {
            message = describe(error);
            adaptiveController.onApplyResult(step.targetHz(), false, SystemClock.elapsedRealtime());
        }
    }

    private void applyAdaptiveStep(DisplayDetectionManager.Screen target,
                                   DisplayDetectionManager.Screen panel,
                                   AdaptivePacingController.Step step,
                                   long now) {
        var cap = activeAdaptiveCap;
        if (cap == null) {
            adaptiveController.onApplyResult(step.targetHz(), false, now);
            return;
        }
        if (step.action() == AdaptivePacingController.Action.APPLY_IDLE_60) {
            boolean phoneOn = panel != null && panel.displayState == Display.STATE_ON;
            if (!phoneOn) {
                if (adaptivePhonePinned) {
                    releasePhonePanelToExternal(target, panel);
                }
                if (tryApplyExternalIdle60(target, cap, now)) {
                    return;
                }
                adaptivePhoneOffPaused = true;
                adaptiveLastIdleError = adaptiveExtIdleDiag.isEmpty() ? "PHONE_PANEL_OFF" : adaptiveExtIdleDiag;
                adaptiveController.onApplyResult(60, false, now);
                return;
            }
            if (cap.idlePanelMode() == null || adaptivePhoneOriginal == null) {
                if (tryApplyExternalIdle60(target, cap, now)) {
                    return;
                }
                adaptiveLastIdleError = "NO_PHONE_PANEL_IDLE";
                adaptiveController.onApplyResult(60, false, now);
                return;
            }
            var idlePolicy = AppPacingController.forPanelModeAndRenderRate(
                    cap.idlePanelMode(), cap.idleHz(), adaptivePhoneOriginal.legacy());
            try {
                AppPacingController.write(panel.physical, idlePolicy);
                if (pacingCodes != null) {
                    ExternalPacesetter.send(pacingCodes, panel.physical);
                    var verified = ExternalPacesetter.state(surface.scheduler());
                    if (verified == null || !panel.physical.equals(verified.forced())
                            || !panel.physical.equals(verified.source())) {
                        throw new IllegalStateException("SurfaceFlinger từ chối chuyển pacesetter sang panel điện thoại");
                    }
                    liveForcedPhysical = panel.physical;
                }
                var appliedPolicy = AppPacingController.read(panel.physical);
                if (!AppPacingController.matchesPolicyOrRenderRate(appliedPolicy, idlePolicy, cap.idleHz())) {
                    throw new IllegalStateException("SurfaceFlinger không giữ nhịp 60 Hz trên panel");
                }
                restoreExternalIdlePolicyIfNeeded();
                adaptivePhonePinned = true;
                adaptivePhoneOffPaused = false;
                adaptiveLastIdleError = "";
                adaptiveAppliedHz = cap.idleHz();
                adaptiveController.onApplyResult(cap.idleHz(), true, now);
            } catch (Exception error) {
                try { AppPacingController.write(panel.physical, adaptivePhoneOriginal); } catch (Exception ignored) {}
                if (cap.useExternalForHigh() && pacingCodes != null) {
                    try {
                        ExternalPacesetter.send(pacingCodes, target.physical);
                        liveForcedPhysical = target.physical;
                    } catch (Exception ignored) {}
                }
                adaptivePhonePinned = false;
                if (panel.displayState != Display.STATE_ON) {
                    if (tryApplyExternalIdle60(target, cap, now)) {
                        return;
                    }
                    adaptivePhoneOffPaused = true;
                    adaptiveLastIdleError = adaptiveExtIdleDiag.isEmpty() ? "PHONE_PANEL_OFF" : adaptiveExtIdleDiag;
                } else {
                    adaptiveLastIdleError = describe(error);
                }
                adaptiveController.onApplyResult(cap.idleHz(), false, now);
            }
            return;
        }

        if (step.action() == AdaptivePacingController.Action.APPLY_TARGET) {
            try {
                restoreExternalIdlePolicyIfNeeded();
                if (cap.useExternalForHigh()) {
                    if (pacingCodes != null) {
                        ExternalPacesetter.send(pacingCodes, target.physical);
                        var verified = ExternalPacesetter.state(surface.scheduler());
                        if (verified == null || !target.physical.equals(verified.forced())
                                || !target.physical.equals(verified.source())) {
                            adaptiveController.onApplyResult(cap.highHz(), false, now);
                            return;
                        }
                        liveForcedPhysical = target.physical;
                    }
                    if (adaptivePhonePinned && panel != null && adaptivePhoneOriginal != null) {
                        try { AppPacingController.write(panel.physical, adaptivePhoneOriginal); } catch (Exception ignored) {}
                        adaptivePhonePinned = false;
                    }
                    adaptiveAppliedHz = cap.highHz();
                    adaptivePhoneOffPaused = false;
                    adaptiveLastIdleError = "";
                    adaptiveController.onApplyResult(cap.highHz(), true, now);
                } else if (panel != null && cap.highPanelMode() != null && adaptivePhoneOriginal != null) {
                    var highPolicy = AppPacingController.forPanelModeAndRenderRate(
                            cap.highPanelMode(), cap.highHz(), adaptivePhoneOriginal.legacy());
                    AppPacingController.write(panel.physical, highPolicy);
                    if (pacingCodes != null) {
                        ExternalPacesetter.send(pacingCodes, panel.physical);
                        liveForcedPhysical = panel.physical;
                    }
                    var appliedHigh = AppPacingController.read(panel.physical);
                    if (!AppPacingController.matchesPolicyOrRenderRate(appliedHigh, highPolicy, cap.highHz())) {
                        adaptiveController.onApplyResult(cap.highHz(), false, now);
                        return;
                    }
                    adaptivePhonePinned = true;
                    adaptiveAppliedHz = cap.highHz();
                    adaptivePhoneOffPaused = false;
                    adaptiveLastIdleError = "";
                    adaptiveController.onApplyResult(cap.highHz(), true, now);
                } else {
                    adaptiveController.onApplyResult(cap.highHz(), false, now);
                }
            } catch (Exception error) {
                adaptiveController.onApplyResult(cap.highHz(), false, now);
            }
        }
    }

    private void releasePhonePanelToExternal(DisplayDetectionManager.Screen target,
                                             DisplayDetectionManager.Screen panel) {
        if (panel != null && adaptivePhoneOriginal != null) {
            try { AppPacingController.write(panel.physical, adaptivePhoneOriginal); } catch (Exception ignored) {}
        }
        adaptivePhonePinned = false;
        if (target != null && !target.physical.isEmpty()
                && activeAdaptiveCap != null && activeAdaptiveCap.useExternalForHigh() && pacingCodes != null) {
            try {
                ExternalPacesetter.send(pacingCodes, target.physical);
                liveForcedPhysical = target.physical;
            } catch (Exception ignored) {}
        }
    }

    private boolean tryApplyExternalIdle60(DisplayDetectionManager.Screen target,
                                           RenderRateCapability.AdaptiveCapability cap,
                                           long now) {
        if (adaptiveExternalIdleUnsupported || cap == null || target == null || target.physical.isEmpty()) {
            return false;
        }
        AppPacingController.Policy original = null;
        try {
            var currentExt = AppPacingController.read(target.physical);
            if (currentExt.legacy()) {
                adaptiveExternalIdleUnsupported = true;
                adaptiveExtIdleDiag = "EXT_LEGACY: " + AppPacingController.formatSummary(currentExt);
                return false;
            }
            if (adaptiveExternalOriginal == null || !target.physical.equals(adaptiveExternalPhysical)) {
                adaptiveExternalOriginal = currentExt;
                adaptiveExternalPhysical = target.physical;
            }
            original = adaptiveExternalOriginal;
            var extModes = AppPacingController.panelModes(target.physical);
            AppPacingController.PanelMode extMode = null;
            for (var pm : extModes) {
                if (pm.id() == original.mode()) {
                    extMode = pm;
                    break;
                }
            }
            if (extMode == null) {
                ModeSpec link = surface.activeMode(target.physical);
                if (link == null) link = ModeSpec.of(target.active);
                if (link != null) {
                    for (var pm : extModes) {
                        if (pm.timing().near(link)) {
                            extMode = pm;
                            break;
                        }
                    }
                }
            }
            if (extMode == null || extMode.timing().hz() <= cap.idleHz() + 0.5f) {
                adaptiveExternalIdleUnsupported = true;
                adaptiveExtIdleDiag = "EXT_NO_MODE: " + AppPacingController.formatSummary(original);
                return false;
            }
            // Try fixed render band first, then AOSP upper-bounded range [0, 60] (for non-divisors like 100 Hz).
            AppPacingController.Policy[] candidates = {
                    AppPacingController.forPanelModeAndRenderRate(extMode, cap.idleHz(), false),
                    AppPacingController.forPanelModeAndRenderRange(extMode, 0f, cap.idleHz(), false)
            };
            String lastMismatch = "";
            for (var candidate : candidates) {
                var backup = new AppPacingController.Backup(
                        adaptiveIdentity, target.physical, original, candidate, cap.idleHz(), adaptiveIdentity, null);
                if (journal != null) {
                    journal.saveExternalPolicy(backup);
                    externalPolicy = backup;
                }
                try {
                    AppPacingController.write(target.physical, candidate);
                } catch (Exception writeError) {
                    lastMismatch = "EXT_WRITE_ERR: " + describe(writeError);
                    continue;
                }
                if (pacingCodes != null) {
                    ExternalPacesetter.send(pacingCodes, target.physical);
                    liveForcedPhysical = target.physical;
                }
                var appliedExt = AppPacingController.read(target.physical);
                if (AppPacingController.matchesPhysicalRange(appliedExt, extMode.timing().hz())
                        && AppPacingController.matchesPolicyOrRenderRate(appliedExt, candidate, cap.idleHz())) {
                    adaptiveExternalIdlePinned = true;
                    adaptivePhoneOffPaused = false;
                    adaptiveLastIdleError = "";
                    adaptiveExtIdleDiag = "EXT_OK: " + AppPacingController.formatSummary(appliedExt);
                    adaptiveAppliedHz = cap.idleHz();
                    adaptiveController.onApplyResult(cap.idleHz(), true, now);
                    return true;
                }
                lastMismatch = "EXT_REJECTED: " + AppPacingController.formatSummary(appliedExt);
            }
            throw new IllegalStateException(lastMismatch.isEmpty() ? "EXT_REJECTED" : lastMismatch);
        } catch (Exception error) {
            if (original != null) {
                try { AppPacingController.write(target.physical, original); } catch (Exception ignoredRevert) {}
            }
            externalPolicy = null;
            try { if (journal != null) journal.saveExternalPolicy(null); } catch (Exception ignoredJournal) {}
            adaptiveExternalIdlePinned = false;
            adaptiveExternalIdleUnsupported = true;
            adaptiveExtIdleDiag = error.getMessage() != null && !error.getMessage().isEmpty()
                    ? error.getMessage() : "EXT_ERR: " + error.getClass().getSimpleName();
            return false;
        }
    }

    private void restoreExternalIdlePolicyIfNeeded() {
        if (!adaptiveExternalIdlePinned) return;
        if (adaptiveExternalOriginal != null && !adaptiveExternalPhysical.isEmpty()) {
            try { AppPacingController.write(adaptiveExternalPhysical, adaptiveExternalOriginal); } catch (Exception ignored) {}
        }
        adaptiveExternalIdlePinned = false;
        externalPolicy = null;
        try { if (journal != null) journal.saveExternalPolicy(null); } catch (Exception ignored) {}
    }

    private void stopAdaptiveEngine(boolean resetPacesetter) {
        handler.removeCallbacks(adaptiveWatchdog);
        inputMonitor.stop();
        adaptiveController.stop();
        restoreExternalIdlePolicyIfNeeded();
        if (adaptivePhonePinned && adaptivePhoneOriginal != null) {
            try {
                var panel = phonePanel(displays.list());
                if (panel != null) {
                    AppPacingController.write(panel.physical, adaptivePhoneOriginal);
                }
            } catch (Exception ignored) {}
        }
        if (pacing != null && !phonePacing() && adaptiveEnabled) {
            try { storePacing(null); } catch (Exception ignored) {}
        }
        if (resetPacesetter) {
            try { resetExternalPacing(); } catch (Exception ignored) {}
        }
        adaptiveEnabled = false;
        adaptiveIdentity = "";
        adaptiveTargetHz = 0;
        adaptiveAppliedHz = 0;
        adaptivePhonePinned = false;
        adaptivePhoneOriginal = null;
        adaptiveExternalOriginal = null;
        adaptiveExternalPhysical = "";
        adaptiveExternalIdlePinned = false;
        adaptiveExternalIdleUnsupported = false;
        adaptiveExtIdleDiag = "";
        adaptivePhoneOffPaused = false;
        adaptiveLastPhoneOff = false;
        adaptiveOffHighRefreshMisses = 0;
        adaptiveLastIdleError = "";
        activeAdaptiveCap = null;
        try { if (journal != null) journal.saveAdaptiveSession(null); } catch (Exception ignored) {}
    }

    private java.util.List<AppPacingController.PanelMode> safePanelModes(String physical) {
        try { return AppPacingController.panelModes(physical); }
        catch (Exception ignored) { return java.util.List.of(); }
    }

    private static String adaptiveUnavailableMessage(String reasonCode) {
        return switch (reasonCode) {
            case "FOREIGN_CONFLICT" -> "SurfaceFlinger đang bị ứng dụng khác điều khiển; không thể bật Adaptive";
            case "NO_EXTERNAL_PACESETTER" -> "Firmware không hỗ trợ chuyển nguồn nhịp ngoài mà không đổi tín hiệu vật lý";
            case "NO_PHONE_PANEL", "NO_PHONE_60HZ" -> "Panel điện thoại không hỗ trợ mức nghỉ 60 Hz an toàn cho Adaptive";
            case "SIGNAL_MISMATCH" -> "Mức Hz mục tiêu vượt quá tín hiệu vật lý hiện tại của màn hình ngoài";
            default -> "Firmware hiện tại chưa xác minh được khả năng chuyển nhịp Adaptive không đổi tín hiệu vật lý";
        };
    }

    private boolean isRecoveringNow(java.util.List<DisplayDetectionManager.Screen> screens) {
        boolean lightRecovery = screens != null && screens.stream()
                .anyMatch(screen -> restoreLights.contains(screen.identity));
        return (state != null && state.rollback()) || samsungRestore
                || externalPacingRestore || pacingRestore || phoneDisplayRestore || lightRecovery
                || phoneScaleBackup != null;
    }

    @Override public Bundle restore() {
        return work(() -> {
            if (journal == null) return beginRestore(DisplayRecoveryManager.RecoveryFlow.MODULE_REMOVAL);
            return prepareOrRestore(DisplayRecoveryManager.RecoveryFlow.MODULE_REMOVAL);
        });
    }

    private boolean hasOwnedChanges() {
        return ownership().ownsChanges();
    }

    private DisplayRestoreOwnership.Snapshot ownership() {
        return new DisplayRestoreOwnership.Snapshot(
                state != null, samsung != null, samsungRestore, pacing != null,
                externalPacing != null, externalPacingRestore, !liveForcedPhysical.isEmpty(),
                externalPolicy != null, systemRefresh != null, phoneScaleBackup != null,
                phoneTrial != null, !lights.isEmpty(), !scaledDisplays.isEmpty(),
                false, adaptiveEnabled);
    }

    private boolean hasPendingPackageCleanup(java.util.List<DisplayDetectionManager.Screen> screens) {
        boolean connectedLights = lights.keySet().stream()
                .anyMatch(id -> DisplayRecoveryManager.hasConnectedExternal(screens, id));
        boolean connectedScaled = scaledDisplays.keySet().stream()
                .anyMatch(id -> DisplayRecoveryManager.hasConnectedExternal(screens, id));
        return new DisplayRestoreOwnership.Snapshot(
                state != null, samsung != null, samsungRestore, pacing != null,
                externalPacing != null, externalPacingRestore, !liveForcedPhysical.isEmpty(),
                externalPolicy != null, systemRefresh != null, phoneScaleBackup != null,
                phoneTrial != null, connectedLights, connectedScaled,
                false, adaptiveEnabled).ownsChanges();
    }

    private void requestSamsungRestore() throws Exception {
        journal.saveSamsung(samsung, false);
        samsungRestore = true;
    }

    @Override public Bundle prepareForPackageChange() {
        return work(() -> {
            requireJournal();
            return prepareOrRestore(DisplayRecoveryManager.RecoveryFlow.OTA_UPDATE);
        });
    }

    private Bundle prepareOrRestore(DisplayRecoveryManager.RecoveryFlow flow) throws Exception {
        stopAdaptiveEngine(true);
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
        return beginRestore(flow);
    }

    @Override public Bundle clearDisconnectedScales() {
        return work(() -> {
            requireJournal();
            var screens = displays.list();
            var cleared = DisplayRecoveryManager.clearDisconnectedScalesInService(
                    journal,
                    scaledDisplays,
                    screens,
                    ownership(),
                    isRecoveringNow(screens),
                    hasPendingPackageCleanup(screens),
                    lights,
                    lastRecoveryBlocker);
            if (cleared.removedCount() > 0) {
                lastRecoveryBlocker = "";
            }
            if (cleared.removedCount() > 0 && cleared.skippedConnectedCount() == 0 && cleared.skippedAmbiguousCount() == 0) {
                message = "Đã xóa và xác minh xóa nhật ký Scale của " + cleared.removedCount() + " màn hình ngoài không kết nối";
            } else if (cleared.removedCount() > 0) {
                message = "Đã xóa " + cleared.removedCount() + " nhật ký ngoại tuyến; giữ nguyên "
                        + (cleared.skippedConnectedCount() + cleared.skippedAmbiguousCount()) + " màn hình đang kết nối";
            } else if (cleared.skippedConnectedCount() + cleared.skippedAmbiguousCount() > 0) {
                message = "Không xóa: các màn hình có nhật ký Scale đều đang kết nối";
            } else {
                message = "Không có nhật ký Scale ngoại tuyến nào cần xóa";
            }
            Bundle out = response(true, message);
            out.putInt("removedCount", cleared.removedCount());
            out.putInt("skippedConnectedCount", cleared.skippedConnectedCount());
            out.putInt("skippedAmbiguousCount", cleared.skippedAmbiguousCount());
            cleared.state().writeToBundle(out);
            return out;
        });
    }

    private Bundle beginRestore(DisplayRecoveryManager.RecoveryFlow flow) throws Exception {
        stopAdaptiveEngine(true);
        boolean allowDeferredDisconnected = flow.allowDeferredDisconnected;
        var screens = displays.list();
        boolean missingDisconnectedScale = false;
        for (var entry : new ArrayList<>(scaledDisplays.entrySet())) {
            var backup = entry.getValue();
            if (!DisplayRecoveryManager.hasConnectedExternal(screens, entry.getKey())) {
                if (allowDeferredDisconnected) continue;
                missingDisconnectedScale = true;
                continue;
            }
            var screen = unique(screens, entry.getKey());
            if (screen == null) {
                throw new IllegalStateException("Nhiều màn hình ngoài có cùng định danh; không thể khôi phục Scale an toàn.");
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
            boolean sizeMismatch = sizeOwned && (original.customSize()
                    ? !restored.sameSize(original)
                    : restored.customSize());
            boolean dpiMismatch = dpiOwned && (original.customDpi()
                    ? restored.baseDpi() != original.baseDpi()
                    : restored.customDpi());
            if (restored == null || sizeMismatch || dpiMismatch) {
                throw new IllegalStateException("Could not verify the original display Scale.");
            }
            storeScale(entry.getKey(), null);
        }
        pacingRestore = pacing != null;
        phoneDisplayRestore = false;
        externalPacingRestore = DisplayRestoreOwnership.needsExternalPacingRestore(
                externalPacing != null, !liveForcedPhysical.isEmpty());
        if (state != null) store(DisplaySafetyManager.rollback(state, true));
        restoreLights.addAll(lights.keySet());
        tick();
        if (flow == DisplayRecoveryManager.RecoveryFlow.MODULE_REMOVAL && !lights.isEmpty()) {
            // DDC monitor brightness lives in unplugged monitor EEPROM; drop unreachable offline entries after connected cleanup.
            var postScreens = displays.list();
            var connectedLightsOnly = new LinkedHashMap<String, RecoveryJournal.Light>();
            for (var lightEntry : lights.entrySet()) {
                if (DisplayRecoveryManager.hasConnectedExternal(postScreens, lightEntry.getKey())) {
                    connectedLightsOnly.put(lightEntry.getKey(), lightEntry.getValue());
                } else {
                    restoreLights.remove(lightEntry.getKey());
                    lightDisplayIds.remove(lightEntry.getKey());
                }
            }
            if (connectedLightsOnly.size() != lights.size()) {
                journal.saveBrightness(connectedLightsOnly);
                lights.clear();
                lights.putAll(connectedLightsOnly);
            }
        }
        if (missingDisconnectedScale) {
            throw new IllegalStateException("Reconnect the display to restore its Scale.");
        }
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
                stopAdaptiveEngine(true);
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
        stopAdaptiveEngine(true);
        if (samsungSettingsObserver != null) {
            try { SamsungHighRefresh.resolveShellContext(appContext).getContentResolver().unregisterContentObserver(samsungSettingsObserver); }
            catch (Exception ignored) {}
        }
        if (displayManager != null && panelWatcher != null) {
            try { displayManager.unregisterDisplayListener(panelWatcher); } catch (Exception ignored) {}
        }
        try {
            if (journal != null && hasPendingPackageCleanup(displays.list())) {
                work(() -> prepareOrRestore(DisplayRecoveryManager.RecoveryFlow.OTA_UPDATE));
            }
        } catch (Exception ignored) {}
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
