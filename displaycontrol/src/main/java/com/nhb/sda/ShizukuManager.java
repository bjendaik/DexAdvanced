package com.nhb.sda;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
import com.dexadvanced.sdk.CoreServices;
import rikka.shizuku.Shizuku;

final class ShizukuManager {
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Shizuku.UserServiceArgs args;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private volatile IDisplayControl service;
    private volatile Bundle snapshot = new Bundle();
    private boolean binding;
    private boolean refreshing;
    private boolean refreshPending;
    private long sessionGeneration;
    private long lastSnapshotAtMs;
    private boolean snapshotReady;
    private String lastRefreshError = "";
    private int consecutiveErrors;
    private final Runnable reconnect = this::connect;
    private final Runnable retryRefresh = this::refresh;

    static boolean shouldAcceptResult(long requestGen, long currentGen, boolean sameService) {
        return requestGen == currentGen && sameService;
    }

    static final class RefreshCoalescer {
        boolean inFlight;
        boolean pending;

        boolean begin() {
            if (inFlight) {
                pending = true;
                return false;
            }
            inFlight = true;
            pending = false;
            return true;
        }

        boolean finish() {
            inFlight = false;
            if (pending) {
                pending = false;
                return true;
            }
            return false;
        }

        void reset() {
            inFlight = false;
            pending = false;
        }
    }

    private final RefreshCoalescer refreshCoalescer = new RefreshCoalescer();

    ShizukuManager(Context context) {
        this.context = context.getApplicationContext();
        args = ShizukuAccess.INSTANCE.service(new ComponentName(context, DisplayUserService.class),
                "display_control", BuildConfig.USER_SERVICE_VERSION, true);
        ShizukuAccess.INSTANCE.observeStatus(status -> {
            if (status == ShizukuStatus.READY) connect();
            else disconnected();
        });
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = IDisplayControl.Stub.asInterface(binder);
            binding = false;
            sessionGeneration++;
            refreshCoalescer.reset();
            refreshing = false;
            refreshPending = false;
            consecutiveErrors = 0;
            lastRefreshError = "";
            snapshotReady = false;
            main.removeCallbacks(bindTimeout);
            main.removeCallbacks(retryRefresh);
            if (!ready()) { disconnected(); return; }
            try { binder.linkToDeath(() -> main.post(() -> {
                if (service != null && service.asBinder() == binder) disconnected();
            }), 0); }
            catch (Exception e) { disconnected(); return; }
            final long gen = sessionGeneration;
            final IDisplayControl expected = service;
            IBinder remote = ShizukuAccess.INSTANCE.binder();
            submitForCleanup(api -> {
                api.watchShizuku(remote);
                return api.status(false);
            }, result -> {
                if (!shouldAcceptResult(gen, sessionGeneration, service == expected)) return;
                applySnapshotResult(result);
                changed();
            });
        }
        @Override public void onServiceDisconnected(ComponentName name) { disconnected(); }
    };

    private void disconnected() {
        service = null;
        binding = false;
        sessionGeneration++;
        refreshCoalescer.reset();
        refreshing = false;
        refreshPending = false;
        snapshotReady = false;
        consecutiveErrors = 0;
        lastSnapshotAtMs = 0;
        main.removeCallbacks(bindTimeout);
        main.removeCallbacks(retryRefresh);
        snapshot = new Bundle();
        changed();
        if (ready() && !CoreServices.packageChange().isPreparingFor("displaycontrol")) {
            main.postDelayed(reconnect, 1800);
        }
    }

    private void applySnapshotResult(Bundle result) {
        if (result == null) {
            lastRefreshError = "Null snapshot";
            consecutiveErrors++;
            return;
        }
        if (result.getBoolean("ok")) {
            snapshot = result;
            snapshotReady = true;
            lastSnapshotAtMs = android.os.SystemClock.elapsedRealtime();
            lastRefreshError = "";
            consecutiveErrors = 0;
        } else {
            lastRefreshError = result.getString("message", "Snapshot error");
            consecutiveErrors++;
            // Do not overwrite the last valid inventory with a transient error snapshot.
            if (!snapshotReady) {
                snapshot = result;
            }
        }
    }

    void add(Runnable callback) { listeners.add(callback); }
    void remove(Runnable callback) { listeners.remove(callback); }
    void changed() { for (Runnable listener : listeners) listener.run(); }

    private boolean ready() { return ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY; }

    boolean connected() { return service != null && service.asBinder().isBinderAlive(); }

    boolean isBinding() { return binding; }

    boolean snapshotReady() { return snapshotReady; }

    long snapshotAgeMs() {
        return lastSnapshotAtMs <= 0 ? -1L
                : Math.max(0L, android.os.SystemClock.elapsedRealtime() - lastSnapshotAtMs);
    }

    String lastRefreshError() { return lastRefreshError; }

    String label() {
        var status = ShizukuAccess.INSTANCE.status();
        if (status != ShizukuStatus.READY) return status.getLabel(context);
        if (!connected()) return context.getString(R.string.shizuku_waiting_service);
        if (!snapshot.getBoolean("journal")) return context.getString(R.string.shizuku_connected_no_recovery);
        return context.getString(R.string.shizuku_connected_uid, snapshot.getInt("uid"));
    }

    void connect() {
        connect(false);
    }

    private void connect(boolean cleanup) {
        if (!cleanup && CoreServices.packageChange().isPreparingFor("displaycontrol")) return;
        if (connected() || !ready() || binding) { changed(); return; }
        try {
            binding = true;
            ShizukuAccess.INSTANCE.bind(args, connection);
            main.removeCallbacks(bindTimeout);
            main.postDelayed(bindTimeout, 8000);
        } catch (RuntimeException e) {
            binding = false;
            changed();
        }
    }

    private final Runnable bindTimeout = () -> {
        if (binding) { binding = false; changed(); }
    };

    Bundle snapshot() { return snapshot; }

    void refresh() {
        if (!connected()) return;
        if (!refreshCoalescer.begin()) {
            refreshPending = true;
            return;
        }
        refreshing = true;
        final long gen = sessionGeneration;
        final IDisplayControl expected = service;
        submitForCleanup(api -> api.status(false), result -> {
            if (!shouldAcceptResult(gen, sessionGeneration, service == expected)) return;
            applySnapshotResult(result);
            changed();
            boolean followUp = refreshCoalescer.finish();
            refreshing = false;
            refreshPending = false;
            if (followUp) {
                main.post(retryRefresh);
            } else if (result != null && !result.getBoolean("ok") && consecutiveErrors <= 3) {
                long backoffMs = 800L * consecutiveErrors;
                main.removeCallbacks(retryRefresh);
                main.postDelayed(retryRefresh, backoffMs);
            }
        });
    }

    void submit(Command command, Consumer<Bundle> result) {
        submit(command, result, false);
    }

    void connectForRemoval() throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(1);
        Runnable listener = () -> { if (connected()) ready.countDown(); };
        add(listener);
        try {
            main.post(() -> connect(true));
            if (!ready.await(6, TimeUnit.SECONDS)) throw new IllegalStateException("Display recovery service did not connect");
        } finally {
            remove(listener);
        }
    }

    void stopForRemoval() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        AtomicReference<IBinder> detached = new AtomicReference<>();
        main.post(() -> {
            try {
                main.removeCallbacks(reconnect);
                if (service != null) detached.set(service.asBinder());
                if ((service != null || binding) && ready()) {
                    try {
                        ShizukuAccess.INSTANCE.unbind(args, connection);
                    } catch (RuntimeException ignored) {
                        if (ready()) throw ignored;
                    }
                }
                disconnected();
            } catch (RuntimeException error) {
                failure.set(error);
            } finally {
                stopped.countDown();
            }
        });
        if (!stopped.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Display recovery service did not detach");
        if (failure.get() != null) throw failure.get();
        IBinder binder = detached.get();
        if (binder == null || !binder.isBinderAlive()) return;
        CountDownLatch died = new CountDownLatch(1);
        IBinder.DeathRecipient death = died::countDown;
        try {
            binder.linkToDeath(death, 0);
        } catch (android.os.DeadObjectException alreadyStopped) {
            return;
        }
        try {
            if (!died.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("Display UserService is still running");
        } finally {
            binder.unlinkToDeath(death, 0);
        }
    }

    void submitForCleanup(Command command, Consumer<Bundle> result) {
        submit(command, result, true);
    }

    private void submit(Command command, Consumer<Bundle> result, boolean cleanup) {
        worker.execute(() -> {
            Bundle response;
            IDisplayControl api = service;
            try {
                if (!cleanup && CoreServices.packageChange().isPreparingFor("displaycontrol")) {
                    response = DisplayUserService.response(false, "Lab is preparing an APK change");
                } else {
                    response = api == null ? DisplayUserService.response(false, context.getString(R.string.shizuku_user_service_disconnected))
                            : command.run(api);
                }
                if (response.getBoolean("ok") && response.containsKey("ownedChanges")) {
                    context.getSharedPreferences("lab_display_recovery", Context.MODE_PRIVATE).edit()
                            .putBoolean("owned_changes", response.getBoolean("ownedChanges")).apply();
                }
            } catch (Exception e) {
                com.dexadvanced.shizuku.DiagnosticLog.record(context, "displaycontrol", "binder.command", e);
                response = DisplayUserService.response(false, context.getString(R.string.shizuku_request_failed, e.getClass().getSimpleName()));
                if (api != null && !api.asBinder().isBinderAlive()) main.post(this::disconnected);
            }
            Bundle output = response;
            main.post(() -> result.accept(output));
        });
    }

    interface Command { Bundle run(IDisplayControl api) throws Exception; }
}
