package dev.dexweb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;

public final class FileTransferActivity extends Activity {
    private static final int PICK_FILE = 72;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable update = new Runnable() {
        @Override public void run() {
            render();
            main.postDelayed(this, 500);
        }
    };
    private LinearLayout inbox;
    private TextView dropTarget;
    private TextView status;
    private TextView receivedStatus;
    private Button pick;
    private String shownOffer;
    private boolean sending;

    @Override public void onCreate(Bundle state) {
        boolean dark = getIntent().getBooleanExtra(DexWeb.DARK_THEME, false);
        setTheme(PhoneUi.theme(dark));
        super.onCreate(state);
        if (!DexWeb.isSupported()) { finish(); return; }
        LinearLayout root = PhoneUi.page(this, dark);
        PhoneUi.hero(root, R.drawable.dexweb_ic_session, getString(R.string.web_transfer), "DeX Web");
        LinearLayout outgoing = PhoneUi.card(root, getString(R.string.web_send_file));
        dropTarget = PhoneUi.text(outgoing, getString(R.string.web_phone_drop), 16);
        dropTarget.setPadding(PhoneUi.dp(this, 16), PhoneUi.dp(this, 24), PhoneUi.dp(this, 16), PhoneUi.dp(this, 24));
        colorDrop(false);
        dropTarget.setOnDragListener(this::handleDrag);
        pick = PhoneUi.button(outgoing, getString(R.string.web_pick_file), this::chooseFile);
        status = PhoneUi.text(outgoing, "", 14);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        inbox = new LinearLayout(this);
        inbox.setOrientation(LinearLayout.VERTICAL);
        root.addView(inbox);
        receivedStatus = PhoneUi.text(root, "", 14);
        receivedStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        PhoneUi.button(root, getString(R.string.web_back), this::finish);
    }

    @Override public void onResume() {
        super.onResume();
        main.post(update);
    }

    @Override public void onPause() {
        main.removeCallbacks(update);
        super.onPause();
    }

    private LanServer server() {
        DexService service = DexService.current;
        return service == null ? null : service.server();
    }

    private void render() {
        LanServer server = server();
        pick.setEnabled(!sending && server != null && server.hasFilePeer());
        String progress = server == null ? "" : server.fileStatus();
        if (!progress.contentEquals(receivedStatus.getText())) receivedStatus.setText(progress);
        FileTransfers.Offer offer = server == null ? null : server.incomingFile();
        String id = offer == null ? null : offer.id();
        if (java.util.Objects.equals(id, shownOffer)) return;
        shownOffer = id;
        inbox.removeAllViews();
        if (offer == null) return;
        LinearLayout incoming = PhoneUi.card(inbox, getString(R.string.web_chrome_file));
        PhoneUi.text(incoming, offer.name() + " · " + Formatter.formatFileSize(this, offer.size()), 16);
        PhoneUi.button(incoming, getString(R.string.web_save_download), () -> {
            server.answerFile(offer.id(), true);
            status.setText(getString(R.string.web_chrome_can_send));
            render();
        });
        PhoneUi.button(incoming, getString(R.string.web_deny), () -> {
            server.answerFile(offer.id(), false);
            status.setText(getString(R.string.web_file_declined));
            render();
        });
    }

    private void colorDrop(boolean highlighted) {
        var context = dropTarget.getContext();
        var colors = PhoneUi.palette(context);
        dropTarget.setBackground(PhoneUi.rounded(context, highlighted ? colors.tint() : colors.page(),
                11, highlighted ? colors.accent() : colors.stroke()));
    }

    private boolean handleDrag(View view, DragEvent event) {
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED -> {
                LanServer server = server();
                return !sending && server != null && server.hasFilePeer();
            }
            case DragEvent.ACTION_DRAG_ENTERED -> colorDrop(true);
            case DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> colorDrop(false);
            case DragEvent.ACTION_DROP -> {
                ClipData data = event.getClipData();
                if (data == null || data.getItemCount() != 1 || !contentUri(data.getItemAt(0).getUri())) {
                    status.setText(getString(R.string.web_single_phone_file));
                    return false;
                }
                var access = requestDragAndDropPermissions(event);
                confirmSend(data.getItemAt(0).getUri(), access);
            }
            default -> { }
        }
        return true;
    }

    private void chooseFile() {
        Intent pickDocument = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(pickDocument, PICK_FILE);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == PICK_FILE && result == RESULT_OK && data != null && contentUri(data.getData())) {
            confirmSend(data.getData(), null);
        }
    }

    private static boolean contentUri(Uri uri) {
        return uri != null && "content".equals(uri.getScheme());
    }

    private void confirmSend(Uri uri, DragAndDropPermissions permission) {
        new AlertDialog.Builder(this)
                .setMessage(getString(R.string.web_confirm_send))
                .setPositiveButton(getString(R.string.web_send), (dialog, which) -> sendFile(uri, permission))
                .setNegativeButton(getString(R.string.web_cancel), (dialog, which) -> release(permission))
                .setOnCancelListener(dialog -> release(permission))
                .show();
    }

    private void sendFile(Uri uri, DragAndDropPermissions permission) {
        LanServer server = server();
        if (sending || server == null || !server.hasFilePeer()) {
            release(permission);
            status.setText(getString(R.string.web_chrome_not_ready));
            return;
        }
        sending = true;
        status.setText(getString(R.string.web_preparing_file));
        render();
        new Thread(() -> {
            String result;
            try {
                String name = "file";
                try (var row = getContentResolver().query(uri,
                        new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                    if (row != null && row.moveToFirst()) {
                        if (!row.isNull(0)) name = row.getString(0);
                        if (!row.isNull(1) && row.getLong(1) > FileTransfers.MAX_BYTES) {
                            throw new IOException(getString(R.string.web_file_too_big));
                        }
                    }
                }
                try (var input = getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IOException(getString(R.string.web_cannot_read_file));
                    server.offerFile(name, input);
                }
                result = getString(R.string.web_download_offer_sent);
            } catch (Exception error) {
                result = getString(R.string.web_send_failed, error.getMessage());
            } finally {
                release(permission);
            }
            String message = result;
            main.post(() -> {
                sending = false;
                if (isDestroyed()) return;
                status.setText(message);
                render();
            });
        }, "dex-file-stage").start();
    }

    private static void release(DragAndDropPermissions permission) {
        if (permission != null) permission.release();
    }
}
