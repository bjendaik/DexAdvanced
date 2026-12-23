package com.dexadvanced.lab;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import com.dexadvanced.shizuku.DiagnosticLog;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class InstallStatusReceiver extends BroadcastReceiver {
    static final String ACTION = "com.dexadvanced.app.INSTALL_STATUS";
    static final String MODULE_ACTION = "com.dexadvanced.app.MODULE_INSTALL_STATUS";
    static final String EXTRA_OPEN_MODULE = "com.dexadvanced.app.OPEN_INSTALLED_MODULE";
    static final String EXTRA_PIN_MODULES = "com.dexadvanced.app.PIN_INSTALLED_MODULES";
    private static final String PENDING_OPEN = "pending_open_module";
    record Confirmation(int sessionId, Intent intent) {}
    private static final AtomicReference<Confirmation> updateConfirmation = new AtomicReference<>();
    private static final ThreadPoolExecutor RESULTS = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            task -> new Thread(task, "lab-install-results"));
    static { RESULTS.allowCoreThreadTimeOut(true); }
    static volatile Runnable listener;

    static Confirmation takeUpdateConfirmation() {
        return updateConfirmation.getAndSet(null);
    }

    static void discardConfirmation(int session) {
        updateConfirmation.updateAndGet(old -> old != null && old.sessionId() == session ? null : old);
    }

    static void rememberConfirmation(int session, Intent intent) {
        updateConfirmation.set(new Confirmation(session, intent));
    }

    static String pendingOpen(Context c) {
        return c.getSharedPreferences("lab", Context.MODE_PRIVATE).getString(PENDING_OPEN, null);
    }

    static void clearPendingOpen(Context c) {
        c.getSharedPreferences("lab", Context.MODE_PRIVATE).edit()
                .remove(PENDING_OPEN).apply();
    }

    static void refresh() {
        new Handler(Looper.getMainLooper()).post(() -> {
            Runnable callback = listener;
            if (callback != null) callback.run();
        });
    }

    static void recoverSplitResult(Context context, int sessionId, ModulePackageChange.Operation operation) {
        RESULTS.execute(() -> finishSplitResult(context, sessionId, operation, PackageInstaller.STATUS_SUCCESS, ""));
    }

    private static void finishSplitResult(Context context, int sessionId, ModulePackageChange.Operation operation,
                                          int status, String detail) {
        var pending = ModulePackageChange.pendingOperation(context, sessionId, operation.getToken());
        if (pending == null) return;
        var outcome = status == PackageInstaller.STATUS_FAILURE_ABORTED ? PackageActivityLog.Outcome.CANCELLED
                : PackageActivityLog.Outcome.FAILED;
        try {
            if (status == PackageInstaller.STATUS_SUCCESS) {
                var expected = pending.getVerification();
                if (expected == null || !ModuleCatalog.matchesInstalled(
                        context, pending.getModuleId(), expected.getVersion(), expected.getHash())) {
                    throw new IllegalStateException("Installed split version or SHA-256 does not match the requested update");
                }
                outcome = PackageActivityLog.Outcome.SUCCESS;
                detail = expected.getVersion() + " · SHA-256 " + expected.getHash();
            }
        } catch (Exception invalid) {
            detail = invalid.toString();
        } finally {
            try {
                PackageActivityLog.finish(context, pending, outcome, detail);
            } finally {
                ModuleInstaller.sessionFinished(context, sessionId);
                discardConfirmation(sessionId);
                if (outcome == PackageActivityLog.Outcome.SUCCESS) {
                    ModuleUpdates.refreshOffersSync(context);
                }
                refresh();
            }
        }
    }
    @Override public void onReceive(Context context, Intent intent) {
        if (!MODULE_ACTION.equals(intent.getAction()) && !ACTION.equals(intent.getAction())) return;
        PendingResult result = goAsync();
        Context app = context.getApplicationContext();
        RESULTS.execute(() -> {
            try {
                handleResult(app, intent);
            } catch (RuntimeException error) {
                DiagnosticLog.record(app, "host", "package.result", error);
                refresh();
            } finally {
                result.finish();
            }
        });
    }

    private static void handleResult(Context context, Intent intent) {
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        String token = intent.getStringExtra("operation_token");
        String actionExtra = intent.getStringExtra("operation_action");
        String titleExtra = intent.getStringExtra("operation_title");
        if (token == null || actionExtra == null || titleExtra == null) {
            if (sessionId != -1) ModuleInstaller.sessionFinished(context, sessionId);
            return;
        }
        ModulePackageChange.Action action;
        try {
            action = ModulePackageChange.Action.valueOf(actionExtra);
        } catch (IllegalArgumentException invalid) {
            if (sessionId != -1) ModuleInstaller.sessionFinished(context, sessionId);
            return;
        }
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        if (action == ModulePackageChange.Action.SPLIT_UPDATE && status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            var pending = ModulePackageChange.pendingOperation(context, sessionId, token);
            if (pending != null) {
                finishSplitResult(context, sessionId, pending, status, "PackageInstaller " + status + ": " + detail);
            }
            return;
        }
        var operation = new ModulePackageChange.Operation(
                action,
                intent.getStringExtra("operation_module"), titleExtra, token,
                null, ModulePackageChange.Stage.WORKING);
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirmation = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirmation != null && sessionId != -1) {
                ModulePackageChange.WaitingResult waiting =
                        ModulePackageChange.waiting(context, sessionId, operation, confirmation);
                if (waiting == ModulePackageChange.WaitingResult.ACCEPTED) {
                    refresh();
                } else if (waiting == ModulePackageChange.WaitingResult.CANCELLED) {
                    try {
                        context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
                    } catch (RuntimeException ignored) {}
                    ModuleInstaller.sessionFinished(context, sessionId);
                    PackageActivityLog.finish(context, operation, PackageActivityLog.Outcome.CANCELLED, "");
                    refresh();
                }
                return;
            }
            if (sessionId != -1) {
                try {
                    context.getPackageManager().getPackageInstaller().abandonSession(sessionId);
                } catch (RuntimeException ignored) {}
                ModuleInstaller.sessionFinished(context, sessionId);
            }
            PackageActivityLog.finish(context, operation, PackageActivityLog.Outcome.FAILED,
                    "PackageInstaller returned STATUS_PENDING_USER_ACTION without a confirmation intent");
            refresh();
            return;
        }
        if (sessionId != -1) ModuleInstaller.sessionFinished(context, sessionId);
        discardConfirmation(sessionId);
        var outcome = switch (status) {
            case PackageInstaller.STATUS_SUCCESS -> PackageActivityLog.Outcome.SUCCESS;
            case PackageInstaller.STATUS_FAILURE_ABORTED -> PackageActivityLog.Outcome.CANCELLED;
            default -> PackageActivityLog.Outcome.FAILED;
        };
        boolean first = PackageActivityLog.finish(context, operation, outcome,
                status == PackageInstaller.STATUS_SUCCESS ? "" : "PackageInstaller " + status + ": " + detail);
        if (first && status == PackageInstaller.STATUS_SUCCESS) {
            if (action == ModulePackageChange.Action.REMOVE && operation.getModuleId() != null) {
                ModuleDataCleaner.clearForRemovedModule(context, operation.getModuleId());
            }
            var pinModules = intent.getStringArrayListExtra(EXTRA_PIN_MODULES);
            if (pinModules != null) {
                for (String id : pinModules) {
                    ModulePins.pinOnInstall(context, id);
                }
            }
            String moduleId = intent.getStringExtra(EXTRA_OPEN_MODULE);
            if (moduleId != null) {
                ModulePins.pinOnInstall(context, moduleId);
                context.getSharedPreferences("lab", Context.MODE_PRIVATE).edit()
                        .putString(PENDING_OPEN, moduleId).commit();
            }
        }
        refresh();
    }
}
