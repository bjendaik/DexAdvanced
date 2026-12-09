package dev.dexweb;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.IBinder;

import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;
import rikka.shizuku.Shizuku;

final class ShellAccess {
    static volatile IShellDisplay remote;
    static volatile String status = "Đang chờ Shizuku.";
    private static boolean binding;
    private static long bindingSince;
    private static Shizuku.UserServiceArgs args;

    private static final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            binding = false;
            remote = IShellDisplay.Stub.asInterface(binder);
            status = "Shizuku UserService đã kết nối (shell UID 2000).";
            Journal.add(status);
        }

        @Override public void onServiceDisconnected(ComponentName name) {
            remote = null;
            binding = false;
            status = "Shizuku UserService đã ngắt.";
        }
    };

    static void connect(Context context) {
        ShizukuStatus access = ShizukuAccess.INSTANCE.status();
        if (access != ShizukuStatus.READY) {
            remote = null;
            binding = false;
            status = access.getLabel(context) + "\n" + context.getString(R.string.web_manage_shizuku);
            return;
        }
        bind(context);
    }

    private static void bind(Context context) {
        if (ready() != null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (binding && now - bindingSince < 8000) return;
        if (args == null) {
            args = ShizukuAccess.INSTANCE.service(new ComponentName(context, ShellDisplay.class),
                    "display_shell", 17);
        }
        status = context.getString(R.string.web_bind_shizuku);
        try {
            binding = true;
            bindingSince = now;
            ShizukuAccess.INSTANCE.bind(args, connection);
        } catch (RuntimeException e) {
            binding = false;
            status = ShellDisplay.describe(e);
            Journal.add(status);
        }
    }

    static IShellDisplay ready() {
        IShellDisplay current = remote;
        return current != null && current.asBinder().isBinderAlive() ? current : null;
    }
}
