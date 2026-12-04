package dev.dexweb;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Build;

import androidx.annotation.ChecksSdkIntAtLeast;

/** Entry point for the DeX Web feature from the host app. */
public final class DexWeb {
    private DexWeb() {}

    @ChecksSdkIntAtLeast(api = 34)
    public static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 34;
    }

    public static void open(Context context) {
        if (!isSupported()) return;
        Intent intent = new Intent(context, MainActivity.class);
        Context host = context;
        while (!(host instanceof Activity) && host instanceof ContextWrapper wrapper) {
            Context base = wrapper.getBaseContext();
            if (base == null || base == host) break;
            host = base;
        }
        if (!(host instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        host.startActivity(intent);
    }
}
