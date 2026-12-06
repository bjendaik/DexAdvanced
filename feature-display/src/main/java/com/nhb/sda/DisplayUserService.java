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
    private ExternalPacesetter.Codes pacingCodes;
    private ExternalPacesetter.Backup externalPacing;
    private boolean externalPacingRestore;
    private long confirmedDisplayMissingSince = -1;
    private DisplaySafetyManager.State state;
    private String qualcommSignature = "";
    private boolean qualcommDirectMode;
    private boolean qualcommRecoveryAttempted;
    private ExternalPacesetter.Backup pacingBeforeTrial;
    private SamsungHighRefresh.Session samsung;
    private long samsungReconnectUntil;
    private boolean samsungRestore;
    private boolean samsungNeedsApply;
    private final Map<String, RecoveryJournal.Light> lights = new LinkedHashMap<>();
    private final HashSet<String> restoreLights = new HashSet<>();
    private final Map<String, Integer> lightDisplayIds = new LinkedHashMap<>();
    private long nextRollbackWrite;
    private String message = "";
    private String modeUnavailable = "";
    private DeviceCapabilityProbe.Report capabilities;
    private String lastDisplayTopology = "";
    private IBinder shizuku;
    private final IBinder.DeathRecipient shizukuDeath = () -> requestRestoreOnDeath();

    public DisplayUserService(Context context) {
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
                String prevFingerprint = journal.firmwareFingerprint();
                String currentFingerprint = android.os.Build.FINGERPRINT == null ? "" : android.os.Build.FINGERPRINT;
                boolean firmwareUpdated = !prevFingerprint.equals(currentFingerprint);
                pacingCodes = ExternalPacesetter.discover();
                var initScreens = displays.list();
                ensureCapabilities(initScreens, true);
                if (firmwareUpdated || prevFingerprint.isEmpty()) {
                    journal.saveFirmware(currentFingerprint, android.os.Build.VERSION.SDK_INT,
                            capabilities != null ? capabilities.identity().oneUiVersion() : "");
                }
                externalPacing = journal.externalPacing();

                pacing = journal.pacing();
                pacingRestore = pacing != null;
                phoneDisplayRestore = pacing != null && !pacing.wiredDisplay().isEmpty();
                state = journal.mode();
                qualcommSignature = journal.qualcommSignature();
                samsung = journal.samsung();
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
            ensureCapabilities(screens, false);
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
                } else if (!AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied())) {
                    storePacing(null);
                    phoneTrial = null;
                    phoneBeforeTrial = null;
                    message = "Android đã thay đổi chính sách nhịp vẽ";
                }
            } catch (Exception pacingError) {
                message = describe(pacingError);
            }
            if (samsung != null) {
                var target = unique(screens, samsung.identity());
                if (samsungRestore) {
                    disableSamsung();
                } else if (target == null && !confirmedReconnecting && now >= samsungReconnectUntil) {
                    samsungNeedsApply = true;
                } else if (target != null && samsungNeedsApply && !confirmedReconnecting
                        && screens.stream().filter(DisplayDetectionManager.Screen::external).count() == 1) {
                    if (!verifiedSamsung(target)) SamsungHighRefresh.set(true);
                    samsungNeedsApply = false;
                    samsungReconnectUntil = now + 15_000;
                }
            }
            if (state != null) {
                var screen = unique(screens, state.identity());
                boolean waitingForQualcomm = state.pending() && !qualcommSignature.isEmpty()
                        && SystemClock.elapsedRealtime() < state.deadline();
                if (!state.rollback() && (screen == null && !waitingForQualcomm && !confirmedReconnecting || samsungRestore)) {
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
        } catch (Exception error) {
            message = describe(error);
        } finally {
            schedule();
        }
    }

    private void schedule() {
        handler.removeCallbacks(watchdog);
        if (journal != null && (state != null || samsung != null || pacing != null || externalPacing != null || !lights.isEmpty())) {
            long delay = state != null && state.pending()
                    ? Math.max(0, Math.min(500, state.deadline() - SystemClock.elapsedRealtime())) : 2000;
            if (phoneTrial != null) delay = Math.min(delay, Math.max(0,
                    Math.min(500, phoneTrial.deadline() - SystemClock.elapsedRealtime())));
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
        if (mode.activeMethod() != ExternalDisplayModeController.Method.USER_PREFERRED_MODE
                && mode.preferred(screen.id) != null && destination != null) {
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
            var previousPacing = pacingBeforeTrial;
            var settled = DisplaySafetyManager.settled(state);
            store(settled);
            pacingBeforeTrial = null;
            if (settled != null && previousPacing != null && previousPacing.identity().equals(screen.identity)) {
                forceExternalPacing(screen, previousPacing.rate());
            }
            qualcommRecoveryAttempted = false;
            message = "Đã xác minh mode Qualcomm sau khi khôi phục";
            return;
        }
        if (qualcommRecoveryAttempted) {
            store(null);
            message = "Chưa xác minh được mode cũ; High Refresh vẫn bật";
            return;
        }
        qualcommRecoveryAttempted = true;
        var composer = QualcommModeController.open();
        if (qualcommDirectMode || !SamsungHighRefresh.available()) {
            composer.applyDirect(target);
        } else {
            composer.reconnectTo(target, qualcommSignature);
        }
        message = "Đã yêu cầu khôi phục mode Qualcomm; đang chờ xác minh";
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
        if (Math.abs(reading.value() - lightBackup.value()) > 0.001f) light.write(screen, reading, lightBackup.value());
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
            qualcommDirectMode = false;
            pacingBeforeTrial = null;
            qualcommRecoveryAttempted = false;
        }
    }

    private void ensureCapabilities(java.util.List<DisplayDetectionManager.Screen> screens, boolean force) {
        String topology = topologyKey(screens);
        if (!force && capabilities != null && topology.equals(lastDisplayTopology)) return;
        lastDisplayTopology = topology;
        DisplayDetectionManager.Screen firstExternal = screens.stream()
                .filter(DisplayDetectionManager.Screen::external).findFirst().orElse(null);
        if (pacingCodes == null) pacingCodes = ExternalPacesetter.discover();
        capabilities = DeviceCapabilityProbe.runLive(displays, surface, mode, pacingCodes, firstExternal);
        modeUnavailable = capabilities.externalModeProbe().reason();
    }

    private static String topologyKey(java.util.List<DisplayDetectionManager.Screen> screens) {
        var sb = new StringBuilder();
        for (var s : screens) {
            if (!s.external()) continue;
            sb.append(s.id).append(':').append(s.identity).append(':').append(s.physical).append(';');
        }
        return sb.toString();
    }

    private void requireJournal() {
        if (journal == null) throw new IllegalStateException("Không có nhật ký phục hồi khả dụng");
    }

    private Bundle work(Callable<Bundle> callable) {
        FutureTask<Bundle> task = new FutureTask<>(() -> {
            try {
                return callable.call();
            } catch (Exception error) {
                message = describe(error);
                return response(false, message);
            } finally {
                schedule();
            }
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
            out.putInt("pacingRate", externalPacing != null && !externalPacingRestore ? externalPacing.rate() : 0);
            out.putBoolean("externalPacing", pacingCodes != null);
            var desktop = WiredDexController.status();
            out.putBoolean("dex", desktop.dual());
            out.putString("dexStatus", desktop.label());
            var screens = displays.list();
            ensureCapabilities(screens, diagnostics);
            if (capabilities != null) capabilities.writeToBundle(out);
            boolean lightRecovery = screens.stream().anyMatch(screen -> restoreLights.contains(screen.identity));
            out.putBoolean("recovering", (state != null && state.rollback()) || samsungRestore || externalPacingRestore || lightRecovery);
            out.putBoolean("samsungSession", samsung != null && !samsungRestore);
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
            var external = screens.stream().filter(DisplayDetectionManager.Screen::external)
                    .collect(java.util.stream.Collectors.toList());
            if (external.size() == 1 && external.get(0).wired() && !external.get(0).physical.isEmpty()) {
                try {
                    composerTiming = QualcommModeController.open().currentTiming();
                    if (composerTiming != null
                            && displays.external(external.get(0).id, external.get(0).identity) == null) {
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
                if (composerTiming != null && screen.id == external.get(0).id) {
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
                if (verified) out.putString("verifiedMode", "Điện thoại · " + requested.width() + " × "
                        + requested.height() + " · " + RefreshRateMonitor.hz(requested.hz()) + " Hz");
            }
            if (diagnostics) {
                out.putString("phoneConfiguredShell", PhoneRefreshController.readWithShell());
                out.putString("scheduler", state != null && state.pending()
                        ? "Tạm hoãn truy vấn scheduler trong phiên thử mode" : surface.scheduler());
                out.putString("paceApi", pacingCodes == null ? surface.apiStatus() : "Có API nguồn nhịp màn hình ngoài qua libgui");
                out.putString("samsungApi", SamsungHighRefresh.probe());
                if (capabilities != null) out.putString("capabilityReport", capabilities.summaryText());
            }
            return out;
        });
    }

    @Override public Bundle probeCapabilities() {
        return work(() -> {
            var screens = displays.list();
            ensureCapabilities(screens, true);
            Bundle out = response(true, "Đã cập nhật kết quả kiểm tra khả năng thiết bị");
            if (capabilities != null) capabilities.writeToBundle(out);
            return out;
        });
    }

    @Override public Bundle applyExternalSignal(int displayId, String identity, String timing) {
        return work(() -> applyExternalSignalInternal(displayId, identity, timing));
    }

    private Bundle applyExternalSignalInternal(int id, String identity, String timing) throws Exception {
        if ("".equals(timing)) {
            if (state != null) {
                store(DisplaySafetyManager.rollback(state, true));
                tick();
            } else {
                mode.clear();
            }
            return response(true, "Đã yêu cầu trả tín hiệu màn hình ngoài về mặc định Android");
        }
        var screens = displays.list();
        ensureCapabilities(screens, false);
        var screen = displays.external(id, identity);
        if (screen == null) return response(false, "Không xác minh được màn hình ngoài");
        var candidates = new ArrayList<ModeSpec>();
        for (var item : screen.modes) candidates.add(ModeSpec.of(item));
        if (screen.wired() && capabilities != null && capabilities.qualcommProbe().anyAvailable()) {
            try {
                for (var candidate : QualcommModeController.open().timings()) candidates.add(candidate.mode());
            } catch (Exception ignored) { }
        }
        var choices = ExternalPacesetter.modeChoices(candidates);
        ModeSpec activeSpec = ModeSpec.of(screen.active);
        if (activeSpec == null && screen.wired() && !screen.physical.isEmpty()) {
            activeSpec = surface.activeMode(screen.physical);
        }
        var out = response(true, activeSpec == null ? "Đã đọc danh sách tín hiệu màn hình ngoài"
                : "Tín hiệu ngoài · " + activeSpec.width() + " × " + activeSpec.height()
                + " · " + RefreshRateMonitor.hz(activeSpec.hz()) + " Hz");
        out.putStringArrayList("choices", choices.stream().map(ModeSpec::encode)
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
        if (activeSpec != null) out.putString("activeTiming", activeSpec.encode());
        if (capabilities != null) capabilities.writeToBundle(out);
        if (timing == null) return out;
        ModeSpec requested = ModeSpec.parse(timing);
        Display.Mode match = screen.match(requested);
        if (match != null) {
            return tryModeInternal(id, identity, match.getModeId());
        }
        if (screen.wired() && capabilities != null && capabilities.qualcommProbe().anyAvailable()) {
            return beginQualcommTrial(screen, requested);
        }
        return response(false, "Màn hình ngoài không công bố tín hiệu " + requested.encode());
    }

    @Override public Bundle tryMode(int id, String identity, int modeId) {
        return work(() -> tryModeInternal(id, identity, modeId));
    }

    private Bundle tryModeInternal(int id, String identity, int modeId) throws Exception {
            requireJournal();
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

            ensureCapabilities(displays.list(), false);
            var modeProbe = mode.probe(screen);
            boolean canQualcomm = screen.wired() && capabilities != null && capabilities.qualcommProbe().anyAvailable();
            if (!modeProbe.anyAvailable()) {
                if (canQualcomm) return beginQualcommTrial(screen, ModeSpec.of(desired));
                return response(false, !modeProbe.reason().isEmpty() ? modeProbe.reason()
                        : "Không có API điều chỉnh tín hiệu màn hình ngoài khả dụng");
            }

            resetExternalPacing();
            try {
                if (state == null) mode.preflight(screen, ownsSamsungDisplay(identity));
                else if ((mode.activeMethod() != ExternalDisplayModeController.Method.USER_PREFERRED_MODE
                        && mode.preferred(id) != null)
                        || !surface.idleForModeChange()
                        || !verifiedManual(screen, state.confirmed())) {
                    return response(false, "Không xác minh được quyền quản lý mode hiện tại");
                }
            } catch (Exception preflightError) {
                if (canQualcomm) return beginQualcommTrial(screen, ModeSpec.of(desired));
                throw preflightError;
            }
            var previous = state;
            ModeSpec baseline = ModeSpec.of(screen.active);
            ModeSpec requested = ModeSpec.of(desired);
            store(DisplaySafetyManager.begin(previous, identity, baseline, requested, SystemClock.elapsedRealtime()));
            ExternalDisplayModeController.Method appliedMethod = null;
            Exception lastMethodError = null;
            for (var candidateMethod : mode.availableMethods(screen)) {
                try {
                    mode.setWithMethod(id, identity, requested, candidateMethod);
                    if (waitForManualMode(identity, requested)) {
                        appliedMethod = candidateMethod;
                        break;
                    }
                    lastMethodError = new IllegalStateException(candidateMethod.name() + ": Android chưa xác nhận mode đã chọn");
                    try { mode.clear(); } catch (Exception ignored) {}
                } catch (Exception error) {
                    lastMethodError = error;
                    try { mode.clear(); } catch (Exception ignored) {}
                }
            }
            if (appliedMethod == null) {
                store(previous);
                if (canQualcomm) {
                    return beginQualcommTrial(screen, requested);
                }
                store(DisplaySafetyManager.rollback(
                        DisplaySafetyManager.begin(previous, identity, baseline, requested, SystemClock.elapsedRealtime()), false));
                tick();
                throw lastMethodError != null ? lastMethodError
                        : new IllegalStateException("Android chưa xác nhận mode đã chọn");
            }
            store(DisplaySafetyManager.begin(previous, identity, baseline, requested, SystemClock.elapsedRealtime()));
            message = "Đã xác minh mode (" + appliedMethod.name() + "). Chọn Giữ thay đổi trong "
                    + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
            Bundle out = response(true, message);
            out.putString("token", state.token());
            out.putLong("deadline", state.deadline());
            out.putString("signalMethod", appliedMethod.name());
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
        boolean useSamsungReconnect = SamsungHighRefresh.available() && ownsSamsungDisplay(screen.identity);
        qualcommSignature = signature;
        qualcommDirectMode = !useSamsungReconnect;
        qualcommRecoveryAttempted = false;
        // Persist the original mode before touching the driver, including if this process dies during reconnect.
        store(DisplaySafetyManager.begin(previous, screen.identity, baseline, requested, SystemClock.elapsedRealtime()));
        pacingBeforeTrial = externalPacing;
        try {
            resetExternalPacing();
            samsungReconnectUntil = SystemClock.elapsedRealtime() + 30_000;
            if (useSamsungReconnect) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    Exception reconnectFailure = null;
                    try { composer.reconnectTo(requested, signature); }
                    catch (Exception error) { reconnectFailure = error; }
                    if (waitForManualMode(screen.identity, requested)) {
                        store(DisplaySafetyManager.begin(previous, screen.identity, baseline, requested, SystemClock.elapsedRealtime()));
                        message = "Đã xác minh mode Qualcomm (" + composer.backendVersion()
                                + "). Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
                        Bundle out = response(true, message);
                        out.putString("token", state.token());
                        out.putLong("deadline", state.deadline());
                        return out;
                    }
                    if (attempt == 1 || unique(displays.list(), screen.identity) == null) {
                        throw new IllegalStateException("Samsung chưa áp dụng mode sau khi tự kết nối lại", reconnectFailure);
                    }
                }
            } else {
                composer.applyDirect(requested);
                if (waitForManualMode(screen.identity, requested)) {
                    store(DisplaySafetyManager.begin(previous, screen.identity, baseline, requested, SystemClock.elapsedRealtime()));
                    message = "Đã xác minh mode Qualcomm trực tiếp (" + composer.backendVersion()
                            + "). Chọn Giữ thay đổi trong " + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.";
                    Bundle out = response(true, message);
                    out.putString("token", state.token());
                    out.putLong("deadline", state.deadline());
                    return out;
                }
            }
            throw new IllegalStateException("Không xác minh được mode Qualcomm");
        } catch (Exception error) {
            store(DisplaySafetyManager.rollback(state, false));
            throw error;
        }
    }

    private boolean waitForManualMode(String identity, ModeSpec requested) {
        long end = SystemClock.elapsedRealtime() + 3000;
        do {
            var target = unique(displays.list(), identity);
            if (target != null && verifiedManual(target, requested)) return true;
            SystemClock.sleep(125);
        } while (SystemClock.elapsedRealtime() < end);
        return false;
    }

    @Override public Bundle enableSamsungHighRefresh(int id, String identity) {
        return work(() -> {
            requireJournal();
            if (state != null || samsung != null || !restoreLights.isEmpty()) {
                return response(false, "Đang có thay đổi màn hình hoặc quá trình khôi phục");
            }
            var screens = displays.list();
            var target = unique(screens, identity);
            if (target == null || target.id != id || !target.wired() || target.physical.isEmpty()
                    || screens.stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            if (!SamsungHighRefresh.available()) {
                return response(false, SamsungHighRefresh.probe());
            }
            ModeSpec baseline = ModeSpec.of(target.active);
            if (baseline == null || baseline.hz() > 60.1f || !mode.verified(target, baseline)
                    || !surface.idleForModeChange()) {
                return response(false, "Cần mode DeX chuẩn đã xác minh và SurfaceFlinger không bị ứng dụng khác điều khiển");
            }
            var session = new SamsungHighRefresh.Session(identity, baseline);
            journal.saveSamsung(session, true);
            samsung = session;
            samsungReconnectUntil = SystemClock.elapsedRealtime() + 15_000;
            try {
                SamsungHighRefresh.set(true);
            } catch (Exception error) {
                samsungNeedsApply = true;
                throw error;
            }
            message = "Đã gửi lệnh bật High Refresh cho Samsung. Khi màn hình kết nối lại, chọn độ phân giải và Hz để thử.";
            return response(true, message);
        });
    }

    private boolean verifiedSamsung(DisplayDetectionManager.Screen target) {
        if (target == null || !target.wired()) return false;
        ModeSpec active = ModeSpec.of(target.active);
        return samsung.improved(active) && mode.verified(target, active);
    }

    @Override public Bundle disableSamsungHighRefresh() {
        return work(() -> {
            requireJournal();
            if (samsung == null) return response(true, "Samsung High Refresh đã tắt");
            journal.saveSamsung(samsung, false);
            samsungRestore = true;
            disableSamsung();
            return response(true, "Đã tắt Samsung High Refresh");
        });
    }

    private void disableSamsung() throws Exception {
        resetExternalPacing();
        if (!phonePacing()) releasePacing();
        mode.clear();
        if (SamsungHighRefresh.available()) SamsungHighRefresh.set(false);
        store(null);
        journal.saveSamsung(null, false);
        samsung = null;
        samsungRestore = false;
        samsungNeedsApply = false;
        message = "Đã tắt Samsung High Refresh";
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
                Bundle saved = response(true, "Đã lưu cấu hình màn hình điện thoại");
                saved.putString("saved", trial.requested().encode());
                saved.putString("name", "Màn hình điện thoại");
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
        if (pacing == null) return false;
        pacingRestore = true;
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
        return restored || current.equals(target);
    }

    private boolean verifiedPhone(ModeSpec requested) {
        try {
            return phonePacing() && !pacingRestore && requested.near(surface.activeMode(pacing.panelPhysical()))
                    && AppPacingController.read(pacing.panelPhysical()).equals(pacing.applied());
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean phonePacing() {
        return pacing != null && pacing.externalIdentity().startsWith("phone:");
    }

    private void settlePhoneTrial(boolean keep) throws Exception {
        phoneTrial = null;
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
        Bundle res = response(true, "Panel đã đổi mode. Chọn Giữ thay đổi trong "
                + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.");
        res.putString("token", phoneTrial.token());
        res.putLong("deadline", phoneTrial.deadline());
        return res;
    }

    private void applyPhonePolicy(DisplayDetectionManager.Screen panel, String identity, ModeSpec requested,
                                  AppPacingController.PanelMode selected, AppPacingController.Policy current,
                                  String wiredDisplay) throws Exception {
        var previous = pacing;
        var applied = AppPacingController.forPanelMode(selected);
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
            var requestedPolicy = AppPacingController.forPanelMode(selected);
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
            if (identity.startsWith("phone:")) return phonePacing(identity, timing);
            if ("".equals(timing)) {
                resetExternalPacing();
                if (phonePacing()) {
                    phoneTrial = null;
                    phoneBeforeTrial = null;
                    releasePacing();
                } else {
                    releasePacing();
                }
                return response(true, "Đã trả quyền điều chỉnh nhịp vẽ về Android");
            }
            requireJournal();
            var screens = displays.list();
            ensureCapabilities(screens, false);
            if (pacingCodes == null) {
                return fallbackAppPacingToPhone(screens, timing, savedProfile, savedPhoneTiming);
            }
            var target = unique(screens, identity);
            if (target == null || !target.wired() || target.physical.isEmpty()
                    || screens.stream().filter(DisplayDetectionManager.Screen::external).count() != 1) {
                return response(false, "Cần đúng một màn hình ngoài có dây đã xác minh");
            }
            ModeSpec link = surface.activeMode(target.physical);
            if (link == null) return response(false, "Chưa đọc được timing màn hình ngoài");
            var candidates = new ArrayList<ModeSpec>();
            candidates.add(link);
            boolean useQualcomm = !modeUnavailable.isEmpty() && capabilities != null && capabilities.qualcommProbe().anyAvailable();
            if (useQualcomm) {
                try {
                    for (var candidate : QualcommModeController.open().timings()) candidates.add(candidate.mode());
                } catch (Exception ignored) { }
            }
            if (modeUnavailable.isEmpty()) {
                for (var item : target.modes) candidates.add(ModeSpec.of(item));
            }
            var choices = ExternalPacesetter.modeChoices(candidates);
            var out = response(true, "Pacesetter màn hình ngoài · " + link.width() + " × " + link.height()
                    + " · " + RefreshRateMonitor.hz(link.hz()) + " Hz");
            out.putStringArrayList("choices", choices.stream().map(ModeSpec::encode)
                    .collect(java.util.stream.Collectors.toCollection(ArrayList::new)));
            out.putString("activeTiming", link.encode());
            out.putString("pacingStrategy", DeviceCapabilityProbe.PacingStrategy.EXTERNAL_PACESETTER.name());
            if (timing == null) return out;
            if ((!ownsSamsungDisplay(identity) && !WiredDexController.desktopActive()
                    && (capabilities == null || !capabilities.externalSignalSupported()))
                    || externalPacingRestore
                    || samsungRestore || state != null && (state.pending() || state.rollback())) {
                return response(false, "Chưa xác minh quyền điều khiển hoặc đang đổi mode");
            }
            ModeSpec choice = ModeSpec.parse(timing);
            if (!choices.contains(choice)) return response(false, "Màn hình ngoài không còn hỗ trợ mode đã chọn");
            int rate = Math.round(choice.hz());
            if (phoneTrial != null) return response(false, "Đang chờ xác nhận mode điện thoại");
            if (!phonePacing()) releasePacing();
            if (!link.near(choice)) {
                Bundle trial;
                Display.Mode selected = target.match(choice);
                if (selected != null && modeUnavailable.isEmpty()) {
                    trial = tryModeInternal(target.id, identity, selected.getModeId());
                } else if (useQualcomm) {
                    trial = beginQualcommTrial(target, choice);
                } else {
                    return response(false, "Mode không còn khả dụng");
                }
                if (!trial.getBoolean("ok")) return trial;
                target = unique(displays.list(), identity);
                if (target == null || !verifiedManual(target, choice)) {
                    if (state != null && state.pending()) store(DisplaySafetyManager.rollback(state, false));
                    return response(false, "Không xác minh được mode màn hình ngoài");
                }
            } else {
                if (!verifiedManual(target, choice)) {
                    return response(false, "Timing tín hiệu và SurfaceFlinger chưa khớp");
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

    private Bundle fallbackAppPacingToPhone(java.util.List<DisplayDetectionManager.Screen> screens, String timing,
                                           boolean savedProfile, String savedPhoneTiming) throws Exception {
        var panel = screens.stream().filter(screen -> screen.id == Display.DEFAULT_DISPLAY
                && screen.type == DisplayDetectionManager.INTERNAL && !screen.physical.isEmpty())
                .findFirst().orElse(null);
        if (panel == null) {
            return response(false, "Firmware không hỗ trợ pacesetter ngoài và không đọc được panel điện thoại");
        }
        String phoneIdentity = "phone:" + panel.physical;
        ModeSpec phoneActive = surface.activeMode(panel.physical);
        var panelModes = AppPacingController.panelModes(panel.physical);
        if (phoneActive == null || panelModes.isEmpty()) {
            return response(false, "Firmware không hỗ trợ pacesetter ngoài và panel điện thoại không công bố mode nhịp vẽ");
        }
        if (timing == null) {
            Bundle out = phonePacing(phoneIdentity, null);
            out.putBoolean("pacingFallbackPhone", true);
            out.putString("phoneIdentity", phoneIdentity);
            out.putString("pacingStrategy", DeviceCapabilityProbe.PacingStrategy.PHONE_DISPLAY_FALLBACK.name());
            out.putString("message", "Tự chuyển nhịp vẽ sang màn hình điện thoại (không có pacesetter ngoài)");
            return out;
        }
        if (savedProfile && savedPhoneTiming != null && !savedPhoneTiming.isEmpty()) {
            String note = reapplyPhone(savedPhoneTiming, screens.stream()
                    .filter(s -> s.external() && s.wired()).map(s -> s.identity).findFirst().orElse(""));
            Bundle out = response(!note.contains("Không áp lại được"), "Đã áp dụng nhịp vẽ điện thoại dự phòng" + note);
            out.putBoolean("pacingFallbackPhone", true);
            out.putString("phoneIdentity", phoneIdentity);
            return out;
        }
        ModeSpec requested = ModeSpec.parse(timing);
        // Pick the panel mode matching requested resolution+Hz first, else matching active phone resolution at requested Hz.
        ModeSpec matched = null;
        for (var candidate : panelModes) {
            if (requested.near(candidate.timing())) {
                matched = candidate.timing();
                break;
            }
        }
        if (matched == null) {
            for (var candidate : panelModes) {
                var spec = candidate.timing();
                if (spec.width() == phoneActive.width() && spec.height() == phoneActive.height()
                        && Math.abs(spec.hz() - requested.hz()) < 1.0f) {
                    matched = spec;
                    break;
                }
            }
        }
        if (matched == null) {
            return response(false, "Panel điện thoại không hỗ trợ mức "
                    + RefreshRateMonitor.hz(requested.hz()) + " Hz để làm nguồn nhịp dự phòng");
        }
        Bundle result = phonePacing(phoneIdentity, matched.encode());
        result.putBoolean("pacingFallbackPhone", true);
        result.putString("phoneIdentity", phoneIdentity);
        result.putString("pacingStrategy", DeviceCapabilityProbe.PacingStrategy.PHONE_DISPLAY_FALLBACK.name());
        if (phoneTrial != null) {
            result.putString("token", phoneTrial.token());
            result.putLong("deadline", phoneTrial.deadline());
        }
        return result;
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
            if (!lights.containsKey(identity)) {
                var backup = new RecoveryJournal.Light(identity, reading.value(), reading.source());
                var updated = new LinkedHashMap<>(lights);
                updated.put(identity, backup);
                journal.saveBrightness(updated);
                lights.put(identity, backup);
                lightDisplayIds.put(identity, id);
            }
            try {
                return light.write(screen, reading, reading.raw(percent)).bundle();
            } catch (Exception error) {
                restoreLights.add(identity);
                tick();
                throw error;
            }
        });
    }

    @Override public Bundle restore() { return work(this::beginRestore); }

    private Bundle beginRestore() throws Exception {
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
                    tick();
                }
            }
            catch (Exception e) { message = describe(e); }
        });
    }

    @Override public void destroy() {
        restore();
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
