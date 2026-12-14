package dev.dexweb;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.ChecksSdkIntAtLeast;

/** Entry point for the DeX Web page from the session notification. */
public final class DexWeb {
    public static final String OPEN_PAGE = "com.dexadvanced.app.OPEN_DEX_WEB";
    static final String PREFERENCES = "dev.dexweb.MainActivity";
    static final String AUTO_RECEIVE_FILES = "auto_receive_files";

    private DexWeb() {}

    @ChecksSdkIntAtLeast(api = 34)
    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 34;
    }

    public static boolean hasVirtualDisplay() {
        return activeVirtualSession() != null;
    }

    public enum SessionFailure {
        NONE, PHONE_LOCKED, SHIZUKU_DISCONNECTED, WIRELESS_BUSY, START, VIDEO, INPUT
    }

    public static SessionFailure lastSessionFailure() {
        return DexService.lastSessionFailure;
    }

    static DexService activeVirtualSession() {
        DexService active = DexService.current;
        return active != null && active.streaming() && active.virtualPreset() != null ? active : null;
    }

    static DexService.InternalDisplay internalDisplay() {
        DexService active = DexService.current;
        return active == null ? null : active.internalDisplay();
    }

    public static boolean isInternalDisplay(int displayId, String name) {
        var display = internalDisplay();
        return display != null && display.id() == displayId && display.name().equals(name);
    }

    public static String sessionStatus(Context context) {
        DexService active = DexService.current;
        if (active != null) {
            return active.canShare() ? active.descriptor() : context.getString(R.string.web_stopping);
        }
        String failure = DexService.lastFailure;
        return failure.isEmpty() ? context.getString(R.string.web_inactive) : failure;
    }

    public static AutoCloseable observeSession(Runnable changed) {
        Handler main = new Handler(Looper.getMainLooper());
        Runnable observer = () -> main.post(changed);
        DexService.addObserver(observer);
        return () -> {
            DexService.removeObserver(observer);
            main.removeCallbacks(changed);
        };
    }

    static Intent panelIntent(Context context) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
        return intent == null ? null : intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(OPEN_PAGE, true);
    }

    static boolean isPhoneUnlocked(Context context) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        return context.getSystemService(PowerManager.class).isInteractive()
                && !keyguard.isDeviceLocked() && !keyguard.isKeyguardLocked();
    }
}
