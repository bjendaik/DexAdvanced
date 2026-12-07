package com.nhb.sda;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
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
            main.removeCallbacks(bindTimeout);
            if (!ready()) { disconnected(); return; }
            try { binder.linkToDeath(() -> main.post(() -> {
                if (service != null && service.asBinder() == binder) disconnected();
            }), 0); }
            catch (Exception e) { disconnected(); return; }
            IBinder remote = ShizukuAccess.INSTANCE.binder();
            submit(api -> {
                api.watchShizuku(remote);
                return api.status(false);
            }, result -> {
                snapshot = service == null ? new Bundle() : result;
                changed();
            });
        }
        @Override public void onServiceDisconnected(ComponentName name) { disconnected(); }
    };

    private void disconnected() {
        service = null;
        binding = false;
        main.removeCallbacks(bindTimeout);
        snapshot = new Bundle();
        changed();
        if (ready()) main.postDelayed(this::connect, 1800);
    }

    void add(Runnable callback) { listeners.add(callback); }
    void remove(Runnable callback) { listeners.remove(callback); }
    void changed() { for (Runnable listener : listeners) listener.run(); }

    private boolean ready() { return ShizukuAccess.INSTANCE.status() == ShizukuStatus.READY; }

    boolean connected() { return service != null && service.asBinder().isBinderAlive(); }

    String label() {
        var status = ShizukuAccess.INSTANCE.status();
        if (status != ShizukuStatus.READY) return status.getLabel(context);
        if (!connected()) return context.getString(R.string.shizuku_waiting_service);
        if (!snapshot.getBoolean("journal")) return context.getString(R.string.shizuku_connected_no_recovery);
        return context.getString(R.string.shizuku_connected_uid, snapshot.getInt("uid"));
    }

    void connect() {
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
        if (!connected() || refreshing) return;
        refreshing = true;
        IDisplayControl expected = service;
        submit(api -> api.status(false), result -> {
            refreshing = false;
            if (service == expected) {
                snapshot = result;
                changed();
            }
        });
    }

    void submit(Command command, Consumer<Bundle> result) {
        worker.execute(() -> {
            Bundle response;
            IDisplayControl api = service;
            try {
                response = api == null ? DisplayUserService.response(false, context.getString(R.string.shizuku_user_service_disconnected))
                        : command.run(api);
            } catch (Exception e) {
                response = DisplayUserService.response(false, context.getString(R.string.shizuku_request_failed, e.getClass().getSimpleName()));
                if (api != null && !api.asBinder().isBinderAlive()) main.post(this::disconnected);
            }
            Bundle output = response;
            main.post(() -> result.accept(output));
        });
    }

    interface Command { Bundle run(IDisplayControl api) throws Exception; }
}
