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

            @Override public boolean canRecoverOnPackageChange() { return true; }

            @Override public List<RecoveryRegistry.Item> inspect(Object context) {
                if (!(context instanceof Context ctx)) return List.of();
                Bundle snap = app.shizuku.snapshot();
                boolean recovering = snap.getBoolean("recovering");
                int scaledDisplayCount = snap.getInt("scaledDisplayCount", 0);
                boolean ownedMarker = ctx.getSharedPreferences("lab_display_recovery", Context.MODE_PRIVATE)
                        .getBoolean("owned_changes", false);
                File dir = new File("/data/local/tmp", ctx.getPackageName() + "-display-recovery");
                File[] files = dir.isDirectory() ? dir.listFiles() : null;
                boolean hasFiles = files != null && files.length > 0;
                if (!recovering && scaledDisplayCount == 0 && !ownedMarker && !hasFiles) return List.of();
                return List.of(new RecoveryRegistry.Item(
                        "displaycontrol.journal",
                        "displaycontrol",
                        "Display Control Configuration",
                        recovering ? "Display recovery is active in Shizuku UserService."
                                : scaledDisplayCount > 0 ? "Display scale recovery entries are active on device."
                                : "Display recovery journal files exist on device.",
                        true,
                        ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY,
                        false,
                        "Open Display Control or reconnect Shizuku to restore display mode, scale, and brightness."
                ));
            }

            @Override public String recover(Object context) throws Exception {
                if (!(context instanceof Context ctx)) throw new IllegalArgumentException("Android Context required");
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
                || app.shizuku.snapshot().getBoolean("recovering")
                || !CoreServices.recovery().inspectOwners(context, Set.of("displaycontrol")).isEmpty();
    }

    private void ensureConnectedForCleanup(Context context) throws InterruptedException {
        if (!app.shizuku.connected() && ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY
                && (app.shizuku.isBinding() || hasPendingRecovery(context))) {
            app.shizuku.connectForRemoval();
        }
    }

    public void prepareForPackageChange(Context context) throws Exception {
        prepareForPackageChange(context, false);
    }

    public void prepareForRemoval(Context context) throws Exception {
        prepareForPackageChange(context, true);
    }

    private void prepareForPackageChange(Context context, boolean removing) throws Exception {
        app.settings.pauseAutoApplyForRemoval();
        context.stopService(new Intent(context, FloatingWidgetService.class));
        long stopDeadline = SystemClock.uptimeMillis() + 1_500;
        while (FloatingWidgetService.running && SystemClock.uptimeMillis() < stopDeadline) {
            Thread.sleep(50);
        }
        ensureConnectedForCleanup(context);
        if (!app.shizuku.connected()) {
            if (hasPendingRecovery(context)) {
                throw new IllegalStateException("Reconnect Shizuku to restore display settings.");
            }
            return;
        }
        long deadline = SystemClock.uptimeMillis() + 12_000;
        boolean clean = false;
        boolean initialSent = false;
        do {
            CountDownLatch done = new CountDownLatch(1);
            Bundle[] response = new Bundle[1];
            boolean pollStatusOnly = removing && initialSent;
            app.shizuku.submitForCleanup(
                    pollStatusOnly ? api -> api.status(false)
                            : (removing ? IDisplayControl::restore : IDisplayControl::prepareForPackageChange),
                    result -> {
                        response[0] = result;
                        done.countDown();
                    });
            initialSent = true;
            if (!done.await(Math.max(1, deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS)) break;
            Bundle result = response[0];
            if (!result.getBoolean("ok")) {
                if (!app.shizuku.connected() && !hasPendingRecovery(context)) {
                    clean = true;
                    break;
                }
                throw new IllegalStateException(result.getString("message"));
            }
            if (!removing) {
                if (!result.getBoolean("pendingCleanup", result.getBoolean("ownedChanges"))) {
                    clean = true;
                    break;
                }
            } else {
                boolean pendingCleanup = result.containsKey("pendingCleanup")
                        ? result.getBoolean("pendingCleanup")
                        : result.getBoolean("recovering");
                int scaledCount = result.containsKey("scaledDisplayCount")
                        ? result.getInt("scaledDisplayCount", 0)
                        : app.shizuku.snapshot().getInt("scaledDisplayCount", 0);
                if (!pendingCleanup && !result.getBoolean("recovering") && scaledCount == 0) {
                    clean = true;
                    break;
                }
            }
            Thread.sleep(250);
        } while (SystemClock.uptimeMillis() < deadline);
        if (!clean) {
            throw new IllegalStateException("Display settings have not been restored yet.");
        }
        context.getSharedPreferences("lab_display_recovery", Context.MODE_PRIVATE)
                .edit().putBoolean("owned_changes", false).commit();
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

    boolean adaptiveEnabled() { return app.shizuku.snapshot().getBoolean("adaptiveEnabled"); }

    AdaptivePacingController.State adaptiveState() {
        return AdaptivePacingController.State.fromWire(app.shizuku.snapshot().getString("adaptiveState", ""));
    }

    boolean adaptiveCapable() { return app.shizuku.snapshot().getBoolean("adaptiveCapable"); }

    String adaptiveReason() { return app.shizuku.snapshot().getString("adaptiveReason", ""); }

    int adaptiveAppliedHz() { return app.shizuku.snapshot().getInt("adaptiveAppliedHz", 0); }

    void notifyUserActivity() {
        if (!adaptiveEnabled() || !app.shizuku.connected()) return;
        app.shizuku.submit(api -> {
            api.notifyUserActivity();
            return DisplayUserService.response(true, "");
        }, ignored -> {});
    }

    void clearDisconnectedScales(Consumer<Bundle> callback) {
        if (!app.shizuku.connected() || changingHighRefresh) return;
        changingHighRefresh = true;
        app.shizuku.changed();
        app.shizuku.submit(
                IDisplayControl::clearDisconnectedScales,
                result -> finishToggle(result, callback));
    }

    void setAdaptive(Activity host, String identity, String displayName, boolean enabled,
                     int targetHz, Consumer<Bundle> callback) {
        if (!app.shizuku.connected() || changingHighRefresh) return;
        changingHighRefresh = true;
        app.shizuku.changed();
        if (enabled) {
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        app.shizuku.submit(
                api -> api.setAdaptive(identity, enabled, targetHz),
                result -> {
                    if (result.getBoolean("ok") && identity != null && !identity.isEmpty() && !identity.startsWith("phone:")) {
                        app.profiles.saveAdaptive(identity, displayName, enabled);
                    }
                    finishToggle(result, callback);
                });
    }

    public void toggleHighRefresh(Activity host, Consumer<Bundle> callback) {
        toggleHighRefresh(host, quickTarget(app.shizuku.snapshot()), callback);
    }

    boolean canToggle(Bundle screen) {
        Bundle snapshot = app.shizuku.snapshot();
        if (changingHighRefresh || !app.shizuku.connected() || !snapshot.getBoolean("journal")
                || snapshot.getBoolean("recovering") || !snapshot.getString("token", "").isEmpty()) return false;
        if (snapshot.getBoolean("highRefreshActive") || snapshot.getBoolean("samsungSession")) return true;
        return screen != null && screen.getInt("type") == DisplayDetectionManager.EXTERNAL
                && !screen.getString("identity", "").isEmpty() && app.settings.on(SettingsRepository.WIRED);
    }

    void toggleHighRefresh(Activity host, Bundle screen, Consumer<Bundle> callback) {
        if (!canToggle(screen)) return;
        var snapshot = app.shizuku.snapshot();
        changingHighRefresh = true;
        app.shizuku.changed();
        if (snapshot.getBoolean("highRefreshActive") || snapshot.getBoolean("samsungSession")) {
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
                    if (saved != null) app.profiles.saveMode(result.getString("identity"), result.getString("name"), saved);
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
