package com.nhb.sda;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;
import com.dexadvanced.sdk.CoreServices;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Coordinates Display Control lifecycle: startup, background service & auto-apply teardown,
 * manual recovery, OTA update handoff, and verified module removal.
 */
final class DisplayLifecycleManager {
    private static final long SERVICE_STOP_TIMEOUT_MS = 1_500L;
    private static final long CLEANUP_TIMEOUT_MS = 12_000L;
    private static final long POLL_INTERVAL_MS = 250L;

    private final Context context;
    private final SettingsRepository settings;
    private final ShizukuManager shizuku;
    private final DisplayRecoveryManager recovery;
    private volatile boolean cleaningUp;

    DisplayLifecycleManager(
            Context context,
            SettingsRepository settings,
            ShizukuManager shizuku,
            DisplayRecoveryManager recovery) {
        this.context = context.getApplicationContext();
        this.settings = settings;
        this.shizuku = shizuku;
        this.recovery = recovery;
    }

    boolean isCleaningUp() {
        return cleaningUp || CoreServices.packageChange().isPreparingFor("displaycontrol");
    }

    void start(Activity host) {
        if (isCleaningUp()) return;
        if (!FloatingWidgetService.running) FloatingWidgetService.start(host);
        shizuku.connect();
        shizuku.refresh();
    }

    void onPackageChangeFinished(Activity host) {
        settings.resumeAutoApplyAfterPackageChange();
        start(host);
    }

    void haltBackgroundAndAutoApplyForClear() {
        settings.pauseAutoApplyTemporarily();
        stopFloatingWidgetSync(context);
    }

    void prepareForUpdate(Context callerContext) throws Exception {
        executeTeardown(callerContext, DisplayRecoveryManager.RecoveryFlow.OTA_UPDATE);
    }

    void prepareForRemoval(Context callerContext) throws Exception {
        executeTeardown(callerContext, DisplayRecoveryManager.RecoveryFlow.MODULE_REMOVAL);
    }

    String runManualRestore(Context callerContext) throws Exception {
        Context appCtx = callerContext.getApplicationContext();
        settings.pauseAutoApplyTemporarily();
        stopFloatingWidgetSync(appCtx);

        if (!shizuku.connected()) {
            if (ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY) {
                shizuku.connectForRemoval();
            } else {
                throw new IllegalStateException("Shizuku chưa sẵn sàng; hãy kết nối Shizuku để khôi phục.");
            }
        }

        Bundle initial = invokeOnceForCleanup(IDisplayControl::restore);
        recovery.updateFromUserServiceBundle(appCtx, initial, true);
        if (!initial.getBoolean("ok")) {
            String detail = nonEmpty(initial.getString("recoveryBlocker"), initial.getString("message"));
            throw new IllegalStateException(detail.isEmpty() ? "Không thể khôi phục cấu hình hiển thị" : detail);
        }

        Bundle latest = pollUntilSettled(initial, false);
        recovery.updateFromUserServiceBundle(appCtx, latest, true);
        DisplayRecoveryManager.RecoveryState state = DisplayRecoveryManager.RecoveryState.fromBundle(latest);
        if (!state.hasAnyRecovery()) {
            recovery.clearMarkersSync(appCtx);
        }
        shizuku.refresh();
        return state.hasAnyRecovery()
                ? "Đã khôi phục phần đang kết nối. Còn tồn đọng: " + state.summary() + "."
                : "Đã khôi phục toàn bộ thay đổi hiển thị.";
    }

    private void executeTeardown(Context callerContext, DisplayRecoveryManager.RecoveryFlow flow) throws Exception {
        Context appCtx = callerContext.getApplicationContext();
        boolean removing = flow == DisplayRecoveryManager.RecoveryFlow.MODULE_REMOVAL;
        cleaningUp = true;
        shizuku.beginExclusiveCleanup();
        try {
            settings.pauseAutoApplyForRemoval();
            stopFloatingWidgetSync(appCtx);
            ensureConnectedForCleanup(appCtx);
            if (!shizuku.connected()) {
                if (recovery.hasPendingRecovery(appCtx, shizuku)) {
                    throw new IllegalStateException("Reconnect Shizuku to restore display settings.");
                }
                recovery.clearMarkersSync(appCtx);
                return;
            }

            // Send the recovery/prepare command EXACTLY ONCE, then poll read-only status(false).
            Bundle initial = invokeOnceForCleanup(removing
                    ? IDisplayControl::restore
                    : IDisplayControl::prepareForPackageChange);
            recovery.updateFromUserServiceBundle(appCtx, initial, false);
            if (!initial.getBoolean("ok")) {
                if (!shizuku.connected() && !recovery.hasPendingRecovery(appCtx, shizuku)) {
                    recovery.clearMarkersSync(appCtx);
                    shizuku.stopForRemoval();
                    return;
                }
                String cause = nonEmpty(initial.getString("recoveryBlocker"), initial.getString("message"));
                throw new IllegalStateException(cause.isEmpty()
                        ? "Display recovery failed during teardown." : cause);
            }

            Bundle settled = pollUntilSettled(initial, removing);
            DisplayRecoveryManager.RecoveryState state = DisplayRecoveryManager.RecoveryState.fromBundle(settled);
            boolean done = isTeardownComplete(state, removing);
            if (!done) {
                String cause = nonEmpty(state.blockerMessage(), settled.getString("message"));
                if (!cause.isEmpty()) {
                    throw new IllegalStateException(cause);
                }
                if (removing && state.disconnectedScaleCount() > 0) {
                    throw new IllegalStateException(
                            "Còn " + state.disconnectedScaleCount()
                                    + " nhật ký Scale màn hình ngoại tuyến. Cắm lại màn hình gốc hoặc xóa nhật ký trong Màn hình trước khi gỡ.");
                }
                throw new IllegalStateException(!state.summary().isEmpty()
                        ? "Chưa hoàn tất khôi phục: " + state.summary()
                        : "Display settings have not been restored yet.");
            }

            if (removing && state.disconnectedScaleCount() == 0 && state.hasOwnedChanges()) {
                // Removal completed active restores; clear owned marker synchronously once verified.
                recovery.clearMarkersSync(appCtx);
            } else if (!state.hasAnyRecovery()) {
                recovery.clearMarkersSync(appCtx);
            } else {
                // OTA Update preserving disconnected offline Scale/brightness journals safely.
                recovery.updateFromUserServiceBundle(appCtx, settled, false);
                if (!state.pendingCleanup() && !state.recovering()) {
                    recovery.clearMarkersSync(appCtx);
                }
            }
            shizuku.stopForRemoval();
        } finally {
            cleaningUp = false;
            shizuku.endExclusiveCleanup();
        }
    }

    static boolean isTeardownComplete(DisplayRecoveryManager.RecoveryState state, boolean removing) {
        if (state.pendingCleanup() || state.recovering()) return false;
        if (removing) {
            return state.scaledDisplayCount() == 0 && !state.hasOwnedChanges();
        }
        return true;
    }

    private void ensureConnectedForCleanup(Context appCtx) throws InterruptedException {
        if (!shizuku.connected()
                && ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY
                && (shizuku.isBinding() || recovery.hasPendingRecovery(appCtx, shizuku))) {
            shizuku.connectForRemoval();
        }
    }

    private Bundle invokeOnceForCleanup(ShizukuManager.Command command) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Bundle[] holder = new Bundle[1];
        shizuku.submitForCleanup(command, result -> {
            holder[0] = result;
            done.countDown();
        });
        if (!done.await(CLEANUP_TIMEOUT_MS, TimeUnit.MILLISECONDS) || holder[0] == null) {
            throw new IllegalStateException("Timed out waiting for Display UserService response.");
        }
        return holder[0];
    }

    private Bundle pollUntilSettled(Bundle initial, boolean removing) throws Exception {
        Bundle current = initial;
        long deadline = SystemClock.uptimeMillis() + CLEANUP_TIMEOUT_MS;
        while (SystemClock.uptimeMillis() < deadline) {
            DisplayRecoveryManager.RecoveryState state = DisplayRecoveryManager.RecoveryState.fromBundle(current);
            if (!state.pendingCleanup() && !state.recovering()) {
                return current;
            }
            Thread.sleep(POLL_INTERVAL_MS);
            CountDownLatch done = new CountDownLatch(1);
            Bundle[] polled = new Bundle[1];
            shizuku.submitForCleanup(api -> api.status(false), result -> {
                polled[0] = result;
                done.countDown();
            });
            long remaining = Math.max(1L, deadline - SystemClock.uptimeMillis());
            if (!done.await(remaining, TimeUnit.MILLISECONDS) || polled[0] == null) break;
            current = polled[0];
            if (!current.getBoolean("ok")) {
                if (removing && !shizuku.connected()) break;
                String msg = nonEmpty(current.getString("recoveryBlocker"), current.getString("message"));
                if (!msg.isEmpty()) throw new IllegalStateException(msg);
                break;
            }
        }
        return current;
    }

    private static void stopFloatingWidgetSync(Context appCtx) {
        appCtx.stopService(new Intent(appCtx, FloatingWidgetService.class));
        long stopDeadline = SystemClock.uptimeMillis() + SERVICE_STOP_TIMEOUT_MS;
        while (FloatingWidgetService.running && SystemClock.uptimeMillis() < stopDeadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static String nonEmpty(String primary, String fallback) {
        if (primary != null && !primary.trim().isEmpty()) return primary;
        return fallback == null ? "" : fallback;
    }
}
