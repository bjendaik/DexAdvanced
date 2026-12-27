package com.nhb.sda;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import androidx.core.content.ContextCompat;

import com.dexadvanced.notifications.ActivityNotifications;
import com.dexadvanced.notifications.AppLocales;
import com.dexadvanced.notifications.ActivityNotifications.Slot;

public final class FloatingWidgetService extends Service implements DisplayManager.DisplayListener {
    static volatile boolean running;
    static final String RELOAD = "com.nhb.sda.RELOAD";
    static final String RESTORE = "com.nhb.sda.RESTORE";
    static final String MANUAL = "com.nhb.sda.MANUAL_TRIAL";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private DexApplication app;
    private String notifiedToken = "";
    private String appliedConnection = "";
    private String attemptedMode = "";
    private int applyAttempts;
    private long retryProfileAt;
    private String profileMessage = "";
    private boolean profileApplying;
    private final Runnable onShizuku = this::update;
    private final Runnable refresh = () -> app.shizuku.refresh();
    private final Runnable expireTrial = () -> ActivityNotifications.setNotice(this, Slot.DISPLAY_TRIAL, null);

    static boolean start(Context context) { return start(context, RELOAD); }

    static boolean start(Context context, String action) {
        if (com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("displaycontrol")) return false;
        try {
            ContextCompat.startForegroundService(context, new Intent(context, FloatingWidgetService.class).setAction(action));
            return true;
        } catch (RuntimeException e) {
            DexApplication.from(context).diagnostics.log("Android từ chối khởi động nền · " + e.getClass().getSimpleName());
            return false;
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        app = DexApplication.from(this);
        ActivityNotifications.start(this, Slot.DISPLAY, null, android.os.Build.VERSION.SDK_INT >= 34
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);
        running = true;
        app.shizuku.add(onShizuku);
        getSystemService(DisplayManager.class).registerDisplayListener(this, handler);
        app.shizuku.connect();
        app.shizuku.refresh();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && RESTORE.equals(intent.getAction())) restore();
        update();
        return START_STICKY;
    }

    private void restore() {
        app.settings.put(SettingsRepository.AUTO, false);
        app.settings.put(SettingsRepository.CONNECT, false);
        app.shizuku.submit(IDisplayControl::restore, result -> {
            app.diagnostics.log(result.getString("message"));
            app.shizuku.refresh();
        });
    }

    private PendingIntent activity(String token) {
        return DisplayModule.openPanel(this, token.isEmpty() ? 51 : 52);
    }

    private void update() {
        TelemetryWidget.updateAll(this);
        Bundle state = app.shizuku.snapshot();
        String token = state.getString("token", "");
        if (!token.equals(notifiedToken)) {
            handler.removeCallbacks(expireTrial);
            long remaining = state.getLong("deadline") - SystemClock.elapsedRealtime();
            if (token.isEmpty() || remaining <= 0) {
                ActivityNotifications.setNotice(this, Slot.DISPLAY_TRIAL, null);
            } else {
                PendingIntent open = activity(token);
                ActivityNotifications.setNotice(this, Slot.DISPLAY_TRIAL, new ActivityNotifications.Entry(
                        AppLocales.localizedContext(this).getString(R.string.display_trial_title),
                        AppLocales.localizedContext(this).getString(R.string.display_trial_notice, DisplaySafetyManager.TIMEOUT_MS / 1000),
                        open, new Notification.Action.Builder(null, AppLocales.localizedContext(this)
                                .getString(R.string.display_trial_open), open).build()));
                handler.postDelayed(expireTrial, remaining);
            }
            notifiedToken = token;
        }

        handler.removeCallbacks(refresh);
        if (!token.isEmpty() || state.getBoolean("recovering")) {
            handler.postDelayed(refresh, token.isEmpty() ? 2200 : 500);
        }
        String keepEventId = state.getString("keepEventId", "");
        if (app.shizuku.connected() && !keepEventId.isEmpty() && token.isEmpty()
                && !state.getBoolean("recovering") && state.getBoolean("managed")) {
            String keepIdentity = state.getString("keepIdentity", "");
            ModeSpec keepMode = ModeSpec.tryParse(state.getString("keepMode", ""));
            if (DisplayProfileManager.shouldAcceptConfirmedEvent(
                    keepEventId, app.profiles.lastConfirmedEventId(), keepIdentity, keepMode)) {
                app.profiles.saveConfirmedEvent(keepEventId, keepIdentity, state.getString("keepName", ""), keepMode);
            }
        }
        reapplySavedProfile(state);
        boolean hasScreen = RefreshRateMonitor.screens(state).stream().anyMatch(RefreshRateMonitor::external);
        String notifBody = ServiceMessageLocalizer.localize(this, profileMessage);
        if (state.getBoolean("phonePanelPacingDropped") && hasScreen) {
            notifBody = AppLocales.localizedContext(this).getString(R.string.display_phone_off_pacing_dropped);
        }
        ActivityNotifications.update(this, Slot.DISPLAY, hasScreen
                ? new ActivityNotifications.Entry(AppLocales.localizedContext(this).getString(R.string.display_feature_name),
                        notifBody.isEmpty() ? app.shizuku.label() : notifBody, activity(""))
                : null);
        if (token.isEmpty() && !state.getBoolean("recovering") && app.shizuku.connected()) {
            handler.postDelayed(refresh, 3000);
        }
    }

    private void reapplySavedProfile(Bundle state) {
        if (!app.settings.autoApply()) {
            profileMessage = "";
            appliedConnection = "";
            attemptedMode = "";
            applyAttempts = 0;
            retryProfileAt = 0;
            return;
        }
        var wired = RefreshRateMonitor.screens(state).stream()
                .filter(screen -> screen.getInt("type") == DisplayDetectionManager.EXTERNAL)
                .collect(java.util.stream.Collectors.toList());
        if (!app.shizuku.connected() || wired.size() != 1) {
            appliedConnection = "";
            attemptedMode = "";
            applyAttempts = 0;
            retryProfileAt = 0;
            profileMessage = "";
            return;
        }
        var screen = wired.get(0);
        String identity = screen.getString("identity", "");
        if (!DisplayProfileManager.isStableIdentity(identity) || profileApplying || state.getBoolean("recovering")
                || com.dexadvanced.sdk.CoreServices.packageChange().isPreparingFor("displaycontrol")
                || !state.getString("token", "").isEmpty()
                || "EXTERNAL".equals(state.getString("pacingOwnership"))) return;
        boolean samsungActive = identity.equals(state.getString("samsungTarget", ""));
        boolean externalHighRefresh = state.getBoolean("highRefreshExternal")
                || "ON".equals(state.getString("multiStarState"));
        boolean legacyPhonePacing = state.getBoolean("legacyPacingSupported");
        if (!DisplayCapability.canAutoApplyExternal(
                app.settings.autoApply(),
                wired.size() == 1,
                state.getBoolean("recovering"),
                !state.getString("token", "").isEmpty(),
                identity,
                samsungActive,
                state.getBoolean("samsungSession"),
                state.getBoolean("dex"),
                state.getString("modeUnavailable", ""),
                state.getBoolean("externalPacing"),
                legacyPhonePacing,
                externalHighRefresh)) {
            if (!state.getBoolean("samsungSession") && !externalHighRefresh) appliedConnection = "";
            return;
        }
        ModeSpec kept = app.profiles.mode(identity);
        if (kept == null || !kept.isValid()) {
            profileMessage = "";
            return;
        }
        // Key by stable display identity, NOT logical Display ID (which changes during Qualcomm reconnect).
        String connection = identity + ":" + samsungActive + ":" + externalHighRefresh + ":" + legacyPhonePacing;
        String attempt = connection + ":" + kept.encode();
        if (!attempt.equals(attemptedMode)) {
            attemptedMode = attempt;
            applyAttempts = 0;
            retryProfileAt = 0;
        }
        ModeSpec composerTiming = ModeSpec.tryParse(screen.getString("composerTiming", ""));
        ModeSpec sfTiming = ModeSpec.tryParse(screen.getString("pacingTiming", ""));
        ModeSpec androidTiming = ModeSpec.of(RefreshRateMonitor.active(screen));
        boolean useQualcomm = !state.getString("modeUnavailable", "").isEmpty()
                && state.getBoolean("qualcommApiSupported");
        boolean requireExtPacing = state.getBoolean("externalPacing") && !legacyPhonePacing;
        boolean runtimeMatches = DisplayCapability.runtimeMatchesProfile(
                kept, composerTiming, sfTiming, androidTiming, useQualcomm,
                requireExtPacing, state.getString("pacingSource", ""),
                state.getString("pacingForcedId", ""), screen.getString("physical", ""));
        if (runtimeMatches) {
            appliedConnection = attempt;
            profileMessage = "";
            return;
        }
        if (attempt.equals(appliedConnection) || applyAttempts >= 2
                || SystemClock.elapsedRealtime() < retryProfileAt) return;
        profileMessage = getString(R.string.display_applying_saved_profile);
        applyAttempts++;
        profileApplying = true;
        String savedPhone = app.profiles.savedPhoneTiming(state);
        app.shizuku.submit(api -> api.appPacing(identity, kept.encode(), true, savedPhone), result -> {
            profileApplying = false;
            if (attempt.equals(attemptedMode)) {
                if (result.getBoolean("ok")) appliedConnection = attempt;
                else retryProfileAt = SystemClock.elapsedRealtime() + 2500;
                profileMessage = result.getString("message", "");
            }
            app.diagnostics.log(result.getString("message"));
            app.shizuku.refresh();
        });
    }

    @Override public void onDisplayAdded(int id) {
        handler.removeCallbacks(refresh);
        app.shizuku.refresh();
        handler.postDelayed(refresh, 500);
    }
    @Override public void onDisplayChanged(int id) { app.shizuku.refresh(); }
    @Override public void onDisplayRemoved(int id) {
        app.shizuku.refresh();
    }
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        ActivityNotifications.setNotice(this, Slot.DISPLAY_TRIAL, null);
        ActivityNotifications.stop(this, Slot.DISPLAY);
        running = false;
        handler.removeCallbacksAndMessages(null);
        getSystemService(DisplayManager.class).unregisterDisplayListener(this);
        app.shizuku.remove(onShizuku);
        super.onDestroy();
    }
}
