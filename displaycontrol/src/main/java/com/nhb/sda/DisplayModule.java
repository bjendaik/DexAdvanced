package com.nhb.sda;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import androidx.annotation.Nullable;
import com.dexadvanced.sdk.CoreServices;
import com.dexadvanced.sdk.RecoveryRegistry;
import com.dexadvanced.sdk.ResourceCatalog;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Process-wide state and commands for the native panel, overview, and widgets. */
public final class DisplayModule {
    public static final String OPEN_DISPLAY = "com.dexadvanced.app.OPEN_DISPLAY";
    private final DexApplication app;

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
                return app.recovery.buildRecoveryItems(ctx, app.shizuku);
            }

            @Override public String recover(Object context) throws Exception {
                if (!(context instanceof Context ctx)) throw new IllegalArgumentException("Android Context required");
                return app.lifecycle.runManualRestore(ctx);
            }
        });
    }

    private void publishCoreSnapshot() {
        Bundle snap = app.shizuku.snapshot();
        app.recovery.syncSnapshot(app.context, snap, !app.lifecycle.isCleaningUp());
        State s = state();
        CoreServices.DisplaySignal sig = s.signal() == null ? null
                : new CoreServices.DisplaySignal(s.signal().displayId(), s.signal().width(), s.signal().height(), s.signal().rate());
        int extCount = (int) RefreshRateMonitor.screens(snap).stream()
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
        app.lifecycle.start(host);
    }

    public void onPackageChangeFinished(Activity host) {
        app.lifecycle.onPackageChangeFinished(host);
    }

    public void prepareForPackageChange(Context context) throws Exception {
        app.lifecycle.prepareForUpdate(context);
    }

    public void prepareForRemoval(Context context) throws Exception {
        app.lifecycle.prepareForRemoval(context);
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

    Trial trial() { return app.controller.trial(); }

    boolean autoApply() { return app.controller.autoApply(); }

    void setAutoApply(boolean enabled) { app.controller.setAutoApply(enabled); }

    boolean adaptiveEnabled() { return app.controller.adaptiveEnabled(); }

    AdaptivePacingController.State adaptiveState() { return app.controller.adaptiveState(); }

    boolean adaptiveCapable() { return app.controller.adaptiveCapable(); }

    String adaptiveReason() { return app.controller.adaptiveReason(); }

    int adaptiveAppliedHz() { return app.controller.adaptiveAppliedHz(); }

    void notifyUserActivity() { app.controller.notifyUserActivity(); }

    void clearDisconnectedScales(Consumer<Bundle> callback) {
        app.controller.clearDisconnectedScales(callback);
    }

    void setAdaptive(Activity host, String identity, String displayName, boolean enabled,
                     int targetHz, Consumer<Bundle> callback) {
        app.controller.setAdaptive(host, identity, displayName, enabled, targetHz, callback);
    }

    public void toggleHighRefresh(Activity host, Consumer<Bundle> callback) {
        toggleHighRefresh(host, quickTarget(app.shizuku.snapshot()), callback);
    }

    boolean canToggle(Bundle screen) { return app.controller.canToggle(screen); }

    void toggleHighRefresh(Activity host, Bundle screen, Consumer<Bundle> callback) {
        app.controller.toggleHighRefresh(host, screen, callback);
    }

    void finishTrial(String token, boolean keep, Consumer<Bundle> callback) {
        app.controller.finishTrial(token, keep, callback);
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
