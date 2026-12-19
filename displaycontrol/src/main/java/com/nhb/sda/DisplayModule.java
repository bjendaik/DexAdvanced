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
        CoreServices.recovery().register(new RecoveryRegistry.Provider() {
            @Override public String moduleId() { return "displaycontrol"; }

            @Override public List<RecoveryRegistry.Item> inspect(Object context) {
                if (!(context instanceof Context ctx)) return List.of();
                Bundle snap = app.shizuku.snapshot();
                boolean recovering = snap.getBoolean("recovering");
                File dir = new File("/data/local/tmp", ctx.getPackageName() + "-display-recovery");
                File[] files = dir.isDirectory() ? dir.listFiles() : null;
                boolean hasFiles = files != null && files.length > 0;
                if (!recovering && !hasFiles) return List.of();
                return List.of(new RecoveryRegistry.Item(
                        "displaycontrol.journal",
                        "displaycontrol",
                        "Display Control Configuration",
                        recovering ? "Display recovery is active in Shizuku UserService."
                                : "Display recovery journal files exist on device.",
                        true,
                        app.shizuku.connected(),
                        false,
                        "Open Display Control or reconnect Shizuku to restore display mode, scale, and brightness."
                ));
            }

            @Override public String recover(Object context) throws Exception {
                if (!(context instanceof Context ctx)) throw new IllegalArgumentException("Android Context required");
                if (!app.shizuku.connected()) throw new IllegalStateException("DisplayUserService is not connected.");
                prepareForPackageChange(ctx);
                app.shizuku.refresh();
                return "Display settings restored.";
            }
        });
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
        var marker = context.getSharedPreferences("lab_display_recovery", Context.MODE_PRIVATE);
        return marker.getBoolean("owned_changes", false)
                || !CoreServices.recovery().inspectOwners(context, Set.of("displaycontrol")).isEmpty();
    }

    private void ensureConnectedForCleanup(Context context) throws InterruptedException {
        if (!app.shizuku.connected() && ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY
                && hasPendingRecovery(context)) {
            app.shizuku.connectForRemoval();
        }
    }

    public void prepareForPackageChange(Context context) throws Exception {
        context.stopService(new Intent(context, FloatingWidgetService.class));
        ensureConnectedForCleanup(context);
        if (!app.shizuku.connected()) {
            if (hasPendingRecovery(context)) {
                throw new IllegalStateException("Reconnect Shizuku to restore display settings.");
            }
            return;
        }
        long deadline = SystemClock.uptimeMillis() + 12_000;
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
                    return;
                }
                throw new IllegalStateException(result.getString("message"));
            }
            if (!result.getBoolean("ownedChanges")) return;
            Thread.sleep(250);
        } while (SystemClock.uptimeMillis() < deadline);
        throw new IllegalStateException("Display settings have not been restored yet.");
    }

    public void prepareForRemoval(Context context) throws Exception {
        app.settings.pauseAutoApplyForRemoval();
        prepareForPackageChange(context);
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
            ModeSpec timing = ModeSpec.parse(screen.getString("composerTiming", ""));
            if (timing != null) signal = new Signal(screen.getInt("id"), timing.width(), timing.height(), timing.hz());
        }
        String hrState = snapshot.getString("highRefreshSystemState", snapshot.getBoolean("samsungSession") ? "ON" : "UNKNOWN");
        String hrOwner = snapshot.getString("highRefreshOwnership", snapshot.getBoolean("samsungSession") ? "MANAGED" : "UNKNOWN");
        String hrBackend = snapshot.getString("highRefreshBackend", "UNKNOWN");
        String hrCap = snapshot.getString("highRefreshCapability", "UNKNOWN");
        boolean hrExternal = snapshot.getBoolean("highRefreshExternal");
        boolean activeHighRefresh = snapshot.getBoolean("highRefreshActive") || "ON".equals(hrState) || snapshot.getBoolean("samsungSession");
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

    public void toggleHighRefresh(Activity host, Consumer<Bundle> callback) {
        toggleHighRefresh(host, quickTarget(app.shizuku.snapshot()), callback);
    }

    boolean canToggle(Bundle screen) {
        Bundle snapshot = app.shizuku.snapshot();
        if (changingHighRefresh || !app.shizuku.connected() || !snapshot.getBoolean("journal")
                || snapshot.getBoolean("recovering") || !snapshot.getString("token", "").isEmpty()) return false;
        RefreshMode activeMode = RefreshMode.fromWire(snapshot.getString("refreshMode", ""));
        if (activeMode != RefreshMode.STANDARD
                || snapshot.getBoolean("highRefreshActive") || snapshot.getBoolean("samsungSession")) return true;
        return screen != null && screen.getInt("type") == DisplayDetectionManager.EXTERNAL
                && !screen.getString("identity", "").isEmpty() && app.settings.on(SettingsRepository.WIRED);
    }

    RefreshMode refreshMode() {
        Bundle snapshot = app.shizuku.snapshot();
        RefreshMode explicit = RefreshMode.parseNullable(snapshot.getString("refreshMode", ""));
        if (explicit != null && explicit != RefreshMode.STANDARD) return explicit;
        if (snapshot.getBoolean("highRefreshActive") || snapshot.getBoolean("samsungSession")) {
            return RefreshMode.HIGH;
        }
        return RefreshMode.STANDARD;
    }

    RefreshMode.AdaptiveState adaptiveState() {
        return RefreshMode.AdaptiveState.fromWire(app.shizuku.snapshot().getString("adaptiveState", ""));
    }

    void setRefreshMode(Activity host, String identity, String displayName, RefreshMode mode,
                        String timing, int customHz, Consumer<Bundle> callback) {
        if (!app.shizuku.connected() || changingHighRefresh) return;
        changingHighRefresh = true;
        app.shizuku.changed();
        if (mode != RefreshMode.STANDARD) {
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        String savedPhone = app.profiles.savedPhoneTiming(app.shizuku.snapshot());
        app.shizuku.submit(
                api -> api.setRefreshMode(identity, mode.name(), timing, customHz, false, savedPhone),
                result -> {
                    if (result.getBoolean("ok") && identity != null && !identity.isEmpty() && !identity.startsWith("phone:")) {
                        ModeSpec spec = timing != null && !timing.isEmpty() ? ModeSpec.parse(timing) : null;
                        app.profiles.saveRefreshMode(identity, displayName, mode, spec, customHz);
                    }
                    finishToggle(result, callback);
                });
    }

    void toggleHighRefresh(Activity host, Bundle screen, Consumer<Bundle> callback) {
        if (!canToggle(screen)) return;
        var snapshot = app.shizuku.snapshot();
        changingHighRefresh = true;
        app.shizuku.changed();
        RefreshMode activeMode = refreshMode();
        if (activeMode != RefreshMode.STANDARD && !"EXTERNAL".equals(snapshot.getString("highRefreshOwnership"))) {
            String identity = screen != null ? screen.getString("identity", "") : "";
            String name = screen != null ? screen.getString("name", "") : "";
            app.shizuku.submit(
                    api -> api.setRefreshMode(identity, RefreshMode.STANDARD.name(), null, 0, false, ""),
                    result -> {
                        if (result.getBoolean("ok") && !identity.isEmpty()) {
                            app.profiles.saveRefreshMode(identity, name, RefreshMode.STANDARD, null, 0);
                        }
                        finishToggle(result, callback);
                    });
        } else if (snapshot.getBoolean("highRefreshActive") || snapshot.getBoolean("samsungSession")) {
            app.shizuku.submit(IDisplayControl::disableSamsungHighRefresh, result -> finishToggle(result, callback));
        } else {
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
            int id = screen.getInt("id");
            String identity = screen.getString("identity");
            app.shizuku.submit(api -> api.enableSamsungHighRefresh(id, identity), result -> finishToggle(result, callback));
        }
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
        app.shizuku.submit(api -> api.finishTrial(token, keep), result -> {
            if (result.getBoolean("ok")) {
                answeredToken = token;
                if (keep && result.containsKey("saved")) {
                    var saved = ModeSpec.parse(result.getString("saved"));
                    String savedId = result.getString("identity");
                    String savedName = result.getString("name");
                    if (saved != null) {
                        app.profiles.saveMode(savedId, savedName, saved);
                        if (savedId != null && !savedId.startsWith("phone:")) {
                            RefreshMode mode = refreshMode();
                            if (mode == RefreshMode.STANDARD && saved.hz() > 60.5f) {
                                mode = RefreshMode.HIGH;
                            }
                            app.profiles.saveRefreshMode(savedId, savedName, mode, saved,
                                    mode == RefreshMode.CUSTOM ? Math.round(saved.hz()) : 0);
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
        app.shizuku.refresh();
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
