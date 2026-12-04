package dev.dexweb;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

import androidx.annotation.ChecksSdkIntAtLeast;

/** Entry point for the DeX Web page from the session notification. */
public final class DexWeb {
    public static final String OPEN_PAGE = "com.dexadvanced.app.OPEN_DEX_WEB";
    static final String DARK_THEME = "dev.dexweb.DARK_THEME";

    private DexWeb() {}

    @ChecksSdkIntAtLeast(api = 34)
    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 34;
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
