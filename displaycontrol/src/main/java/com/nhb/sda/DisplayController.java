package com.nhb.sda;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import java.util.function.Consumer;

/**
 * Coordinates interactive display commands between DisplayPanel UI, ShizukuManager,
 * DisplayRecoveryManager, and DisplayLifecycleManager.
 */
final class DisplayController {
    private final DexApplication app;
    private final DisplayRecoveryManager recovery;
    private final DisplayLifecycleManager lifecycle;
    private boolean changingHighRefresh;
    private boolean answeringTrial;
    private String answeredToken = "";

    DisplayController(
            DexApplication app,
            DisplayRecoveryManager recovery,
            DisplayLifecycleManager lifecycle) {
        this.app = app;
        this.recovery = recovery;
        this.lifecycle = lifecycle;
    }

    boolean isBusy() {
        return changingHighRefresh;
    }

    boolean autoApply() {
        return app.settings.autoApply();
    }

    void setAutoApply(boolean enabled) {
        app.settings.setAutoApply(enabled);
        app.shizuku.changed();
    }

    boolean adaptiveEnabled() {
        return app.shizuku.snapshot().getBoolean("adaptiveEnabled");
    }

    AdaptivePacingController.State adaptiveState() {
        return AdaptivePacingController.State.fromWire(app.shizuku.snapshot().getString("adaptiveState", ""));
    }

    boolean adaptiveCapable() {
        return app.shizuku.snapshot().getBoolean("adaptiveCapable");
    }

    String adaptiveReason() {
        return app.shizuku.snapshot().getString("adaptiveReason", "");
    }

    int adaptiveAppliedHz() {
        return app.shizuku.snapshot().getInt("adaptiveAppliedHz", 0);
    }

    DisplayModule.Trial trial() {
        Bundle snapshot = app.shizuku.snapshot();
        String token = snapshot.getString("token", "");
        if (token.isEmpty()) answeredToken = "";
        return token.isEmpty() || token.equals(answeredToken) ? null : new DisplayModule.Trial(
                token, snapshot.getLong("deadline"), snapshot.getBoolean("verified"),
                snapshot.getString("verifiedMode", ""), answeringTrial);
    }

    void notifyUserActivity() {
        if (!adaptiveEnabled() || !app.shizuku.connected() || lifecycle.isCleaningUp()) return;
        app.shizuku.submit(api -> {
            api.notifyUserActivity();
            return DisplayUserService.response(true, "");
        }, ignored -> {});
    }

    void clearDisconnectedScales(Consumer<Bundle> callback) {
        if (lifecycle.isCleaningUp()) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_busy_teardown)));
            return;
        }
        if (!app.shizuku.connected()) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_shizuku_required_clear_scale)));
            return;
        }
        if (changingHighRefresh) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_busy_operation)));
            return;
        }
        changingHighRefresh = true;
        lifecycle.haltBackgroundAndAutoApplyForClear();
        app.shizuku.changed();
        app.shizuku.submit(
                IDisplayControl::clearDisconnectedScales,
                result -> {
                    recovery.updateFromUserServiceBundle(app.context, result, true);
                    if (result.getBoolean("ok")
                            && !DisplayRecoveryManager.RecoveryState.fromBundle(result).hasAnyRecovery()) {
                        recovery.clearMarkersSync(app.context);
                    }
                    finishToggle(result, callback);
                });
    }

    void setAdaptive(Activity host, String identity, String displayName, boolean enabled,
                     int targetHz, Consumer<Bundle> callback) {
        if (lifecycle.isCleaningUp()) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_busy_teardown)));
            return;
        }
        if (!app.shizuku.connected()) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_shizuku_required_action)));
            return;
        }
        if (changingHighRefresh) {
            callback.accept(DisplayUserService.response(false,
                    app.context.getString(R.string.z_display_zzz_busy_operation)));
            return;
        }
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

    boolean canToggle(Bundle screen) {
        Bundle snapshot = app.shizuku.snapshot();
        if (changingHighRefresh || lifecycle.isCleaningUp() || !app.shizuku.connected()
                || !snapshot.getBoolean("journal")
                || snapshot.getBoolean("recovering")
                || !snapshot.getString("token", "").isEmpty()) {
            return false;
        }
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
            completed(DisplayModule.Operation.MODE_TRIAL, result, callback);
        });
    }

    private void finishToggle(Bundle result, Consumer<Bundle> callback) {
        changingHighRefresh = false;
        completed(DisplayModule.Operation.HIGH_REFRESH, result, callback);
    }

    private void completed(DisplayModule.Operation operation, Bundle result, Consumer<Bundle> callback) {
        String rawMessage = result.getString("message");
        app.diagnostics.recordResult(operation, result);
        recovery.updateFromUserServiceBundle(app.context, result, !lifecycle.isCleaningUp());
        if (rawMessage != null && !rawMessage.isEmpty()) {
            Bundle localized = new Bundle(result);
            localized.putString("message", ServiceMessageLocalizer.localize(app.context, rawMessage));
            result = localized;
        }
        app.shizuku.changed();
        app.shizuku.refresh();
        callback.accept(result);
    }
}
