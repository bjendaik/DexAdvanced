package com.nhb.sda;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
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
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

public final class FloatingWidgetService extends Service implements DisplayManager.DisplayListener {
    static volatile boolean running;
    static final String RELOAD = "com.nhb.sda.RELOAD";
    static final String RESTORE = "com.nhb.sda.RESTORE";
    static final String MANUAL = "com.nhb.sda.MANUAL_TRIAL";
    private static final int ID = 100;
    private static final String CHANNEL = "dex_monitor";
    private static final String TRIAL_CHANNEL = "dex_trial";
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

    static boolean start(Context context) { return start(context, RELOAD); }

    static boolean start(Context context, String action) {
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
        NotificationManager notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "Tự động hóa DeX", NotificationManager.IMPORTANCE_LOW));
        notifications.createNotificationChannel(new NotificationChannel(TRIAL_CHANNEL, "Xác nhận chế độ màn hình", NotificationManager.IMPORTANCE_HIGH));
        ServiceCompat.startForeground(this, ID, notification("Đang theo dõi màn hình", CHANNEL,
                activity("")), android.os.Build.VERSION.SDK_INT >= 34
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

    private Notification notification(String message, String channel, PendingIntent open) {
        return new NotificationCompat.Builder(this, channel).setSmallIcon(R.drawable.ic_dex)
                .setContentTitle(getString(R.string.display_feature_name)).setContentText(message)
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(CHANNEL.equals(channel)).build();
    }

    private void update() {
        TelemetryWidget.updateAll(this);
        Bundle state = app.shizuku.snapshot();
        String token = state.getString("token", "");
        NotificationManager notificationManager = getSystemService(NotificationManager.class);
        if (!token.equals(notifiedToken)) {
            if (token.isEmpty()) notificationManager.cancel(ID + 1);
            else notificationManager.notify(ID + 1, new NotificationCompat.Builder(this, TRIAL_CHANNEL)
                    .setSmallIcon(R.drawable.ic_dex).setContentTitle("Giữ chế độ màn hình mới?")
                    .setContentText("Mở xác nhận. Tự khôi phục sau "
                            + DisplaySafetyManager.TIMEOUT_MS / 1000 + " giây.")
                    .setTimeoutAfter(Math.max(1, state.getLong("deadline") - SystemClock.elapsedRealtime()))
                    .setContentIntent(activity(token)).build());
            notifiedToken = token;
        }

        handler.removeCallbacks(refresh);
        if (!token.isEmpty() || state.getBoolean("recovering")) {
            handler.postDelayed(refresh, token.isEmpty() ? 2200 : 500);
        }
        String confirmed = state.getString("confirmed", "");
        if (app.shizuku.connected() && !confirmed.isEmpty()) {
            String target = state.getString("target");
            ModeSpec saved = ModeSpec.parse(confirmed);
            if (!saved.equals(app.profiles.mode(target))) app.profiles.saveMode(target, state.getString("name"), saved);
        }
        reapplySavedProfile(state);
        notificationManager.notify(ID, notification(profileMessage.isEmpty() ? app.shizuku.label() : profileMessage,
                CHANNEL, activity("")));
        if (token.isEmpty() && !state.getBoolean("recovering") && app.shizuku.connected()) {
            handler.postDelayed(refresh, 3000);
        }
    }

    private void reapplySavedProfile(Bundle state) {
        if (!app.settings.on(SettingsRepository.CONNECT)) {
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
            String standby = state.getString("standbyTarget", "");
            var prepared = app.profiles.prepared();
            ModeSpec mode = app.profiles.mode(standby);
            if (mode == null && prepared != null) mode = prepared.mode();
            profileMessage = mode == null || !app.shizuku.connected() || !wired.isEmpty() ? ""
                    : "Đang chờ màn hình · " + mode.width() + " × " + mode.height()
                            + " · " + RefreshRateMonitor.hz(mode.hz()) + " Hz";
            return;
        }
        var screen = wired.get(0);
        String identity = screen.getString("identity", "");
        if (identity.isEmpty() || profileApplying || state.getBoolean("recovering")
                || !state.getString("token", "").isEmpty()) return;
        boolean samsungActive = identity.equals(state.getString("samsungTarget", ""));
        if (!samsungActive && (state.getBoolean("samsungSession") || !state.getBoolean("dex")
                || !state.getString("modeUnavailable", "").isEmpty())) {
            if (!state.getBoolean("samsungSession")) appliedConnection = "";
            return;
        }
        ModeSpec kept = app.profiles.mode(identity);
        if (kept == null) {
            profileMessage = "";
            return;
        }
        String connection = screen.getInt("id") + ":" + identity + ":" + samsungActive;
        String attempt = connection + ":" + kept.encode();
        if (!attempt.equals(attemptedMode)) {
            attemptedMode = attempt;
            applyAttempts = 0;
            retryProfileAt = 0;
        }
        if (attempt.equals(appliedConnection) || applyAttempts >= 2
                || SystemClock.elapsedRealtime() < retryProfileAt) return;
        if (state.getInt("pacingRate") > 0 && kept.encode().equals(state.getString("confirmed", ""))) {
            appliedConnection = attempt;
            profileMessage = "";
            return;
        }
        profileMessage = "Đang áp cấu hình màn hình đã lưu";
        applyAttempts++;
        profileApplying = true;
        String savedPhone = app.profiles.savedPhoneTiming(state);
        app.shizuku.submit(api -> api.appPacing(identity, kept.encode(), true, savedPhone), result -> {
            profileApplying = false;
            if (attempt.equals(attemptedMode)) {
                if (result.getBoolean("ok")) appliedConnection = attempt;
                else retryProfileAt = SystemClock.elapsedRealtime() + 1500;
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
        running = false;
        handler.removeCallbacksAndMessages(null);
        getSystemService(DisplayManager.class).unregisterDisplayListener(this);
        app.shizuku.remove(onShizuku);
        super.onDestroy();
    }
}
