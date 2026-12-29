package com.nhb.sda;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import androidx.annotation.Nullable;
import com.dexadvanced.sdk.CoreServices;
import com.dexadvanced.sdk.RecoveryRegistry;
import com.dexadvanced.sdk.ResourceCatalog;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
import java.io.File;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Process-wide state and commands for the native panel, overview, and widgets. */
public final class DisplayModule {
    public static final String OPEN_DISPLAY = "com.dexadvanced.app.OPEN_DISPLAY";
    private final DexApplication app;
    private boolean changingHighRefresh;
    private boolean answeringTrial;
    private String answeredToken = "";

    public enum Operation { HIGH_REFRESH, MODE_TRIAL, SCALE, APP_PACING }
    public record Signal(int displayId, int width, int height, float rate) {}
    record Trial(String token, long deadline, boolean verified, String mode, boolean answering) {
        boolean canAnswer(long now) { return !answering && now < deadline; }
    }
    public record State(Boolean wiredDisplayConnected, Signal signal, boolean highRefreshOn,
                        boolean canToggle, List<String> events, String capability,
                        String pacingSource, boolean legacyPhonePacing,
                        String highRefreshSystemState, String highRefreshOwnership,
                        String highRefreshBackend, String highRefreshCapability,
                        boolean highRefreshExternal,
                        String pacingOwnership, boolean pacingExternal) {
        public State(Boolean wiredDisplayConnected, Signal signal, boolean highRefreshOn,
                     boolean canToggle, List<String> events) {
            this(wiredDisplayConnected, signal, highRefreshOn, canToggle, events,
                    "UNKNOWN", "NONE", false, "UNKNOWN", "UNKNOWN", "UNKNOWN", "UNKNOWN", false,
                    "NONE", false);
        }

        public State(Boolean wiredDisplayConnected, Signal signal, boolean highRefreshOn,
                     boolean canToggle, List<String> events, String capability,
                     String pacingSource, boolean legacyPhonePacing) {
            this(wiredDisplayConnected, signal, highRefreshOn, canToggle, events,
                    capability, pacingSource, legacyPhonePacing,
                    highRefreshOn ? "ON" : "UNKNOWN",
                    highRefreshOn ? "MANAGED" : "UNKNOWN",
                    "UNKNOWN",
                    "UNKNOWN",
                    false,
                    "NONE",
                    false);
        }

        public State(Boolean wiredDisplayConnected, Signal signal, boolean highRefreshOn,
                     boolean canToggle, List<String> events, String capability,
                     String pacingSource, boolean legacyPhonePacing,
                     String highRefreshSystemState, String highRefreshOwnership,
                     String highRefreshBackend, String highRefreshCapability,
                     boolean highRefreshExternal) {
            this(wiredDisplayConnected, signal, highRefreshOn, canToggle, events,
                    capability, pacingSource, legacyPhonePacing,
                    highRefreshSystemState, highRefreshOwnership, highRefreshBackend, highRefreshCapability,
                    highRefreshExternal, "NONE", false);
        }

        public boolean usesPhonePanelPacing() {
            return DisplayCapability.PacingSource.PHONE_PANEL.name().equals(pacingSource) || legacyPhonePacing;
        }
    }

    DisplayModule(DexApplication app) {
        this.app = app;
        app.shizuku.add(this::publishCoreSnapshot);
        // Recovery provider is owned by Base (DisplayRecoveryProvider in :core-shizuku) so journals
        // remain inspectable and recoverable even after the displaycontrol split is uninstalled.
    }

    private void publishCoreSnapshot() {
        State s = state();
        CoreServices.DisplaySignal sig = s.signal() == null ? null
                : new CoreServices.DisplaySignal(s.signal().displayId(), s.signal().width(), s.signal().height(), s.signal().rate());
        int extCount = (int) RefreshRateMonitor.screens(app.shizuku.snapshot()).stream()
                .filter(RefreshRateMonitor::external).count();
        CoreServices.updateDisplayState(new CoreServices.DisplayStateSnapshot(
                s.wiredDisplayConnected(), extCount, sig,
                s.highRefreshOn(), s.canToggle(), s.usesPhonePanelPacing(),
                s.highRefreshSystemState(), s.highRefreshOwnership(), s.highRefreshBackend(),
                s.highRefreshCapability(), s.highRefreshExternal(),
                s.pacingSource(), s.pacingOwnership(), s.pacingExternal()
        ));
    }

    public static DisplayModule from(Context context) { return DexApplication.from(context).display; }

    public void start(Activity host) {
        if (CoreServices.packageChange().isPreparingFor("displaycontrol")) return;
        if (!FloatingWidgetService.running) FloatingWidgetService.start(host);
        app.shizuku.connect();
        app.shizuku.refresh();
    }

    private boolean hasPendingRecovery(Context context) {
        return com.dexadvanced.shizuku.DisplayRecoveryProvider.hasLocalPending(context)
                || app.shizuku.snapshot().getBoolean("recovering")
                || !CoreServices.recovery().inspectOwners(context, Set.of("displaycontrol")).isEmpty();
    }

    private void ensureConnectedForCleanup(Context context) throws InterruptedException {
        if (!app.shizuku.connected() && ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY
                && (app.shizuku.isBinding() || hasPendingRecovery(context))) {
            app.shizuku.connectForRemoval();
        }
    }

    private void disableTelemetryWidget(Context context) {
        try {
            android.content.ComponentName component =
                    new android.content.ComponentName(context, TelemetryWidget.class);
            context.getPackageManager().setComponentEnabledSetting(
                    component,
                    android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP);
        } catch (RuntimeException ignored) {
            // Optional home-screen widget may already be absent or disabled.
        }
    }

    public void prepareForPackageChange(Context context) throws Exception {
        prepareForPackageChange(context, false);
    }

    public void prepareForRemoval(Context context) throws Exception {
        prepareForPackageChange(context, true);
    }

    private void prepareForPackageChange(Context context, boolean removing) throws Exception {
        // 1. Always stop active resources first (Auto Apply, foreground service, optional widget).
        app.settings.pauseAutoApplyForRemoval();
        context.stopService(new Intent(context, FloatingWidgetService.class));
        long stopDeadline = SystemClock.uptimeMillis() + 1_500;
        while (FloatingWidgetService.running && SystemClock.uptimeMillis() < stopDeadline) {
            Thread.sleep(50);
        }
        if (removing) disableTelemetryWidget(context);

        // 2. If Shizuku is unavailable, skip Shizuku immediately when nothing is pending; on removal
        //    only allow deferral when a durable non-corrupted journal exists for Base to recover.
        ensureConnectedForCleanup(context);
        if (!app.shizuku.connected()) {
            if (!hasPendingRecovery(context)) return;
            if (removing && com.dexadvanced.shizuku.DisplayRecoveryProvider.verifyAndPrepareDefer(context)) {
                return;
            }
            if (com.dexadvanced.shizuku.DisplayRecoveryProvider.hasCorrupted(context)) {
                throw new IllegalStateException("Corrupted display recovery journal; verify display settings before changing module.");
            }
            throw new IllegalStateException("Reconnect Shizuku to restore display settings.");
        }

        // 3. Restore all currently connected/recoverable settings immediately via DisplayUserService.
        //    Disconnected monitor entries remain durably in RecoveryJournal for Base recovery.
        long deadline = SystemClock.uptimeMillis() + 12_000;
        boolean clean = false;
        boolean hasDeferred = false;
        do {
            CountDownLatch done = new CountDownLatch(1);
            Bundle[] response = new Bundle[1];
            app.shizuku.submitForCleanup(IDisplayControl::prepareForPackageChange, result -> {
                response[0] = result;
                done.countDown();
            });
            if (!done.await(Math.max(1, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)) break;
            Bundle result = response[0];
            if (!result.getBoolean("ok")) {
                if (!app.shizuku.connected() && !hasPendingRecovery(context)) {
                    clean = true;
                    hasDeferred = false;
                    break;
                }
                throw new IllegalStateException(result.getString("message"));
            }
            boolean ownedChanges = result.getBoolean("ownedChanges");
            boolean pendingCleanup = result.getBoolean("pendingCleanup", ownedChanges);
            if (!pendingCleanup) {
                clean = true;
                hasDeferred = ownedChanges;
                break;
            }
            Thread.sleep(250);
        } while (SystemClock.uptimeMillis() < deadline);
        if (!clean) {
            throw new IllegalStateException("Display settings have not been restored yet.");
        }
        if (hasDeferred) {
            if (removing && !com.dexadvanced.shizuku.DisplayRecoveryProvider.verifyAndPrepareDefer(context)) {
                throw new IllegalStateException("Could not verify durable display recovery journal before deferral.");
            }
        } else {
            com.dexadvanced.shizuku.DisplayRecoveryProvider.clearState(context);
        }
        app.shizuku.stopForRemoval();
    }

    public AutoCloseable observe(Runnable listener) {
        app.shizuku.add(listener);
        return () -> app.shizuku.remove(listener);
    }

    public State state() {
        Bundle snapshot = app.shizuku.snapshot();
        Signal signal = null;
        Boolean wiredDisplayConnected = null;
        for (Bundle screen : RefreshRateMonitor.screens(snapshot)) {
            if (wiredDisplayConnected == null && screen.getInt("id", -1) == android.view.Display.DEFAULT_DISPLAY) {
                wiredDisplayConnected = false;
            }
            if (screen.getInt("id") <= 0 || screen.getInt("type") != DisplayDetectionManager.EXTERNAL) continue;
            wiredDisplayConnected = true;
            ModeSpec timing = ModeSpec.tryParse(screen.getString("composerTiming", ""));
            if (timing != null) signal = new Signal(screen.getInt("id"), timing.width(), timing.height(), timing.hz());
        }
        String hrState = snapshot.getString("highRefreshSystemState", snapshot.getBoolean("samsungSession") ? "ON" : "UNKNOWN");
        String hrOwner = snapshot.getString("highRefreshOwnership", snapshot.getBoolean("samsungSession") ? "MANAGED" : "UNKNOWN");
        String hrBackend = snapshot.getString("highRefreshBackend", "UNKNOWN");
        String hrCap = snapshot.getString("highRefreshCapability", "UNKNOWN");
        boolean hrExternal = snapshot.getBoolean("highRefreshExternal");
        boolean activeHighRefresh = isHighRefreshToggleOn(snapshot);
        return new State(wiredDisplayConnected, signal, activeHighRefresh,
                canToggle(quickTarget(snapshot)), app.diagnostics.recentEvents(),
                snapshot.getString("capability", "UNKNOWN"),
                snapshot.getString("pacingSource", DisplayCapability.PacingSource.NONE.name()),
                snapshot.getBoolean("legacyPacingSupported"),
                hrState, hrOwner, hrBackend, hrCap, hrExternal,
                snapshot.getString("pacingOwnership", "NONE"),
                snapshot.getBoolean("pacingExternal"));
    }

    @Nullable
    public Operation lastFailedOperation() { return app.diagnostics.lastFailedOperation(); }

    public java.util.List<String> bugReportLines() {
        return app.diagnostics.bugReportLines(app.shizuku.snapshot(), app.profiles);
    }

    Trial trial() {
        Bundle snapshot = app.shizuku.snapshot();
        String token = snapshot.getString("token", "");
        if (token.isEmpty()) answeredToken = "";
        return token.isEmpty() || token.equals(answeredToken) ? null : new Trial(
                token, snapshot.getLong("deadline"), snapshot.getBoolean("verified"),
                snapshot.getString("verifiedMode", ""), answeringTrial);
    }

    boolean autoApply() { return app.settings.autoApply(); }

    void setAutoApply(boolean enabled) {
        app.settings.setAutoApply(enabled);
        app.shizuku.changed();
    }

    enum HighRefreshAction { ENABLE, DISABLE, NO_OP }

    static HighRefreshAction resolveHighRefreshAction(boolean desiredEnabled, boolean currentOn) {
        if (desiredEnabled == currentOn) return HighRefreshAction.NO_OP;
        return desiredEnabled ? HighRefreshAction.ENABLE : HighRefreshAction.DISABLE;
    }

    public void toggleHighRefresh(Activity host, Consumer<Bundle> callback) {
        Bundle snapshot = app.shizuku.snapshot();
        boolean desired = !isHighRefreshToggleOn(snapshot);
        setHighRefresh(host, quickTarget(snapshot), desired, callback);
    }

    void setHighRefresh(Activity host, Bundle screen, boolean desiredEnabled, Consumer<Bundle> callback) {
        Consumer<Bundle> safeCallback = callback == null ? ignored -> {} : callback;
        Bundle snapshot = app.shizuku.snapshot();
        boolean currentOn = isHighRefreshToggleOn(snapshot);
        HighRefreshAction action = resolveHighRefreshAction(desiredEnabled, currentOn);
        if (action == HighRefreshAction.NO_OP) {
            Bundle noop = new Bundle();
            noop.putBoolean("ok", true);
            noop.putBoolean("noop", true);
            noop.putString("message", "");
            safeCallback.accept(noop);
            return;
        }
        if (changingHighRefresh || !app.shizuku.connected() || !snapshot.getBoolean("journal")
                || snapshot.getBoolean("recovering") || !snapshot.getString("token", "").isEmpty()) {
            safeCallback.accept(DisplayUserService.response(false, "Đang có thao tác khác hoặc dịch vụ chưa sẵn sàng"));
            return;
        }
        final Context wakeCtx = app.context;
        if (action == HighRefreshAction.ENABLE) {
            String unlockCap = snapshot.getString("samsungUnlockCapability", "");
            if (!unlockCap.isEmpty()) {
                try {
                    var parsed = DisplayCapability.UnlockCapability.valueOf(unlockCap);
                    if (!DisplayCapability.canToggleSamsungUnlock(parsed)) {
                        safeCallback.accept(DisplayUserService.response(false, "Thiết bị không hỗ trợ bật Samsung High Refresh"));
                        return;
                    }
                } catch (IllegalArgumentException ignored) { }
            }
            if (screen == null || screen.getInt("type") != DisplayDetectionManager.EXTERNAL
                    || !screen.getBoolean("identityVerified", true)
                    || screen.getString("identity", "").isEmpty()
                    || !app.settings.on(SettingsRepository.WIRED)) {
                safeCallback.accept(DisplayUserService.response(false, "Cần đúng một màn hình ngoài có dây đã xác minh"));
                return;
            }
            changingHighRefresh = true;
            app.shizuku.changed();
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
            int id = screen.getInt("id");
            String identity = screen.getString("identity");
            app.shizuku.submitWithReadback(api -> {
                PhoneScreenWakeGuard.WakeResult wake = PhoneScreenWakeGuard.INSTANCE.beginAndWake(wakeCtx);
                try {
                    Bundle res = api.enableSamsungHighRefresh(id, identity);
                    if (!wake.getAwake() && res != null && !wake.getWarning().isEmpty()) {
                        String msg = res.getString("message", "");
                        res.putString("message", msg.isEmpty() ? wake.getWarning() : msg + "\n" + wake.getWarning());
                    }
                    return res;
                } finally {
                    PhoneScreenWakeGuard.INSTANCE.endTransaction(wakeCtx);
                }
            }, result -> finishToggle(result, safeCallback));
        } else {
            changingHighRefresh = true;
            app.shizuku.changed();
            app.shizuku.submitWithReadback(api -> {
                PhoneScreenWakeGuard.WakeResult wake = PhoneScreenWakeGuard.INSTANCE.beginAndWake(wakeCtx);
                try {
                    Bundle res = api.disableSamsungHighRefresh();
                    if (!wake.getAwake() && res != null && !wake.getWarning().isEmpty()) {
                        String msg = res.getString("message", "");
                        res.putString("message", msg.isEmpty() ? wake.getWarning() : msg + "\n" + wake.getWarning());
                    }
                    return res;
                } finally {
                    PhoneScreenWakeGuard.INSTANCE.endTransaction(wakeCtx);
                }
            }, result -> finishToggle(result, safeCallback));
        }
    }

    static boolean isHighRefreshToggleOn(Bundle snapshot) {
        if (snapshot == null) return false;
        if (snapshot.getBoolean("samsungSession")) return true;
        String effective = snapshot.getString("highRefreshSystemState", "UNKNOWN");
        if ("ON".equals(effective)) return true;
        if ("OFF".equals(effective)) return false;
        String requested = snapshot.getString("samsungRequestedState", "UNKNOWN");
        if ("ON".equals(requested)) return true;
        if ("OFF".equals(requested)) return false;
        return snapshot.getBoolean("highRefreshActive");
    }

    boolean canToggle(Bundle screen) {
        Bundle snapshot = app.shizuku.snapshot();
        if (changingHighRefresh || !app.shizuku.connected() || !snapshot.getBoolean("journal")
                || snapshot.getBoolean("recovering") || !snapshot.getString("token", "").isEmpty()) return false;
        String unlockCap = snapshot.getString("samsungUnlockCapability", "");
        if (!unlockCap.isEmpty()) {
            try {
                var parsed = DisplayCapability.UnlockCapability.valueOf(unlockCap);
                if (!DisplayCapability.canToggleSamsungUnlock(parsed) && !isHighRefreshToggleOn(snapshot)) {
                    return false;
                }
            } catch (IllegalArgumentException ignored) { }
        }
        if (isHighRefreshToggleOn(snapshot)) return true;
        return screen != null && screen.getInt("type") == DisplayDetectionManager.EXTERNAL
                && screen.getBoolean("identityVerified", true)
                && !screen.getString("identity", "").isEmpty() && app.settings.on(SettingsRepository.WIRED);
    }

    private void finishToggle(Bundle result, Consumer<Bundle> callback) {
        changingHighRefresh = false;
        completed(Operation.HIGH_REFRESH, result, callback);
    }

    void finishTrial(String token, boolean keep, Consumer<Bundle> callback) {
        var trial = trial();
        if (trial == null || !trial.token().equals(token) || !trial.canAnswer(SystemClock.elapsedRealtime())) return;
        answeringTrial = true;
        app.shizuku.changed();
        app.shizuku.submitWithReadback(api -> api.finishTrial(token, keep), result -> {
            if (result.getBoolean("ok")) {
                answeredToken = token;
                if (keep && result.containsKey("saved")) {
                    var saved = ModeSpec.tryParse(result.getString("saved"));
                    String eventId = result.getString("keepEventId", "");
                    String identity = result.getString("identity", "");
                    String name = result.getString("name", "");
                    if (saved != null) {
                        if (!eventId.isEmpty()) {
                            app.profiles.saveConfirmedEvent(eventId, identity, name, saved);
                        } else {
                            app.profiles.saveMode(identity, name, saved);
                        }
                    }
                }
            }
            answeringTrial = false;
            completed(Operation.MODE_TRIAL, result, callback);
        });
    }

    private void completed(Operation operation, Bundle result, Consumer<Bundle> callback) {
        String rawMessage = result.getString("message");
        app.diagnostics.recordResult(operation, result);
        if (rawMessage != null && !rawMessage.isEmpty()) {
            Bundle localized = new Bundle(result);
            localized.putString("message", ServiceMessageLocalizer.localize(app.context, rawMessage));
            result = localized;
        }
        app.shizuku.changed();
        if (app.shizuku.snapshotStale()) app.shizuku.refresh();
        callback.accept(result);
    }

    private static Bundle quickTarget(Bundle snapshot) {
        Bundle wired = null;
        for (Bundle screen : RefreshRateMonitor.screens(snapshot)) {
            if (screen.getInt("type") != DisplayDetectionManager.EXTERNAL) continue;
            if (wired != null) return null;
            wired = screen;
        }
        return wired;
    }

    static PendingIntent openPanel(Context context, int code) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        if (intent == null) return null;
        intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(OPEN_DISPLAY, true);
        return PendingIntent.getActivity(context, code, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    public JSONObject exportConfig() throws JSONException {
        return new JSONObject().put("autoApply", app.settings.on(SettingsRepository.CONNECT))
                .put("profiles", app.profiles.exportConfig());
    }

    public Runnable prepareRestore(JSONObject data) throws JSONException {
        Object auto = data.get("autoApply");
        if (!(auto instanceof Boolean enabled)) throw new JSONException("Cấu hình Màn hình không hợp lệ");
        var profiles = app.profiles.prepareRestore(data.getJSONObject("profiles"));
        return () -> {
            profiles.apply();
            setAutoApply(enabled);
        };
    }
}
