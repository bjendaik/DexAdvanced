package dev.dexweb;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

public final class AudioConsentActivity extends Activity {
    static final String SESSION = "dev.dexweb.AUDIO_SESSION";
    private static final int AUDIO_PERMISSION = 51;
    private static final int PLAYBACK_PERMISSION = 52;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (!DexWeb.isSupported()) {
            finish();
            return;
        }
        if (state != null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestPlayback();
        } else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION);
    }

    private void requestPlayback() {
        if (!DexWeb.isSupported()) { finish(); return; }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        startActivityForResult(manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()),
                PLAYBACK_PERMISSION);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request != AUDIO_PERMISSION) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) requestPlayback();
        else startSession(null);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PLAYBACK_PERMISSION) startSession(result == RESULT_OK ? data : null);
    }

    private void startSession(Intent consent) {
        if (!DexWeb.isSupported()) { finish(); return; }
        Intent session = getIntent().getParcelableExtra(SESSION, Intent.class);
        if (session != null) {
            if (consent != null) session.putExtra(DexService.AUDIO_CONSENT, consent);
            else Toast.makeText(this, "Phiên DeX Web sẽ mở không có âm thanh.", Toast.LENGTH_SHORT).show();
            startForegroundService(session);
        }
        finish();
    }
}
