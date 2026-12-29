package dev.dexweb;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import com.dexadvanced.notifications.ActivityNotifications;
import com.dexadvanced.notifications.HoverTooltips;
import com.dexadvanced.shizuku.ShizukuAccess;
import com.dexadvanced.shizuku.ShizukuStatus;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class DexWebPanel {
    private static final String PENDING_DOCUMENT = "pending_document";
    private static final String NOTIFICATION_ASKED = "notification_permission_asked";
    private static final int WIRELESS_MODE = 0;
    private static final int VIRTUAL_MODE = 1;

    private final ComponentActivity host;
    private final SharedPreferences preferences;
    private final Runnable openFilePicker;
    private final Runnable manageShizuku;
    private final ActivityResultLauncher<String> notificationPermission;
    private final ActivityResultLauncher<Intent> notificationSettings;
    private final Runnable showDocument = this::showPendingDocument;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable renderVisibleSession = () -> {
        if (visible()) renderAfterInteraction();
    };
    private final Runnable sessionChanged = () -> {
        handler.removeCallbacks(renderVisibleSession);
        handler.post(renderVisibleSession);
    };
    private final Runnable update = new Runnable() {
        @Override public void run() {
            if (!visible()) return;
            long now = SystemClock.uptimeMillis();
            if (now >= refreshAfter) {
                refreshAfter = now + 5000;
                if (ShellAccess.ready() == null) ShellAccess.connect(host.getApplicationContext());
                refreshNetwork();
            }
            refreshWirelessDisplay();
            renderSession();
            handler.postDelayed(this, 700);
        }
    };
    private Bundle draft;
    private ScrollView page;
    private boolean started;
    private boolean attached;
    private TextView sessionBadge;
    private PhoneUi.BadgeTone shownBadgeTone;
    private Button network;
    private Button mode;
    private PopupMenu choiceMenu;
    private int selectedMode;
    private NetworkChoice selectedNetwork;
    private Button start;
    private Button openVirtual;
    private Material3ToggleRow directAccess;
    private Material3ToggleRow autoReceive;
    private LinearLayout addressBlock;
    private TextView address;
    private Button copyLink;
    private LinearLayout pairingCard;
    private LinearLayout pairingContent;
    private Button files;
    private TextView sendStatus;
    private TextView receivedStatus;
    private LinearLayout incoming;
    private String shownOffer;
    private String sendMessage = "";
    private boolean sending;
    private boolean hostResumed;
    private boolean startAfterNotificationPermission;
    private boolean dark;
    private Uri pendingDocument;
    private AlertDialog sendConfirmation;
    private TextView shellStatus;
    private TextView sessionState;
    private String shownUrl = "";
    private String shownPairing;
    private long launchingUntil;
    private long refreshAfter;
    private List<NetworkChoice> shownNetworks;
    private boolean checkingWirelessDisplay;
    private Boolean wirelessDisplayBusy;

    public DexWebPanel(ComponentActivity host, Bundle state, Runnable openFilePicker, Runnable manageShizuku) {
        this.host = host;
        this.openFilePicker = openFilePicker;
        this.manageShizuku = manageShizuku;
        preferences = host.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        draft = state == null ? new Bundle() : new Bundle(state);
        String selectedDocument = draft.getString(PENDING_DOCUMENT);
        if (selectedDocument != null) pendingDocument = Uri.parse(selectedDocument);
        notificationPermission = host.getActivityResultRegistry().register(
                "lab.dexweb.notification", new ActivityResultContracts.RequestPermission(),
                granted -> onNotificationPermissionResult());
        notificationSettings = host.getActivityResultRegistry().register(
                "lab.dexweb.notificationSettings", new ActivityResultContracts.StartActivityForResult(),
                ignored -> onNotificationPermissionResult());
    }

    public View createView(Context context, boolean dark, int icon) {
        if (page != null) releaseView(page);
        this.dark = dark;
        Context themedContext = PhoneUi.themed(context, dark);
        PhoneUi.Palette colors = PhoneUi.palette(themedContext);
        var layout = PhoneUi.layout(themedContext);
        ScrollView scroll = layout.scroll();
        LinearLayout content = layout.content();
        LinearLayout left = layout.leftColumn();
        LinearLayout right = layout.rightColumn();
        page = scroll;
        shownUrl = "";
        shownPairing = null;
        shownOffer = null;
        shownBadgeTone = null;
        shownNetworks = List.of();
        selectedNetwork = null;

        PhoneUi.hero(content, icon, host.getString(R.string.dexweb_title), host.getString(R.string.web_subtitle));

        // Left column: DeX Web session card
        var sessionCard = PhoneUi.cardWithBadge(left, host.getString(R.string.web_session), false);
        LinearLayout session = sessionCard.card();
        sessionBadge = sessionCard.badge();

        shellStatus = PhoneUi.callout(session, 12);
        shellStatus.setVisibility(View.GONE);

        network = PhoneUi.selector(session, host.getString(R.string.web_server_address), () ->
                showChoices(network, shownNetworks, selectedNetwork, value -> {
                    if (shownNetworks.contains(value)) {
                        selectedNetwork = value;
                        renderChoices();
                    }
                }));
        HoverTooltips.bind(network, host.getString(R.string.tip_web_network));

        List<String> modes = List.of(host.getString(R.string.web_wireless), host.getString(R.string.web_virtual_mode));
        selectedMode = draft.getBoolean("virtual_mode", preferences.getBoolean("virtual_mode", false))
                ? VIRTUAL_MODE : WIRELESS_MODE;
        mode = PhoneUi.selector(session, host.getString(R.string.web_display_mode), () ->
                showChoices(mode, modes, modes.get(selectedMode), value -> {
                    selectedMode = modes.indexOf(value);
                    renderChoices();
                }));
        HoverTooltips.bind(mode, host.getString(R.string.tip_web_mode));

        renderChoices();
        boolean initialDirectAccess = draft.containsKey(DexService.DIRECT_ACCESS)
                ? draft.getBoolean(DexService.DIRECT_ACCESS)
                : preferences.getBoolean(DexService.DIRECT_ACCESS, false);
        directAccess = PhoneUi.toggle(
                session,
                dark,
                host.getString(R.string.dexweb_direct_access),
                host.getString(R.string.tip_web_direct),
                initialDirectAccess,
                checked -> {
                    preferences.edit().putBoolean(DexService.DIRECT_ACCESS, checked).apply();
                    draft.putBoolean(DexService.DIRECT_ACCESS, checked);
                    DexService active = DexService.current;
                    if (active != null) active.setDirectAccess(checked);
                    renderAfterInteraction();
                }
        );

        start = PhoneUi.button(session, host.getString(R.string.web_open), PhoneUi.ButtonStyle.FILLED, true, 12,
                this::toggleSession);
        start.setId(R.id.web_tour_start_button);
        HoverTooltips.bind(start, host.getString(R.string.tip_web_start));

        sessionState = PhoneUi.callout(session, 12);
        sessionState.setVisibility(View.GONE);

        openVirtual = PhoneUi.button(session, host.getString(R.string.web_open_virtual_instead),
                PhoneUi.ButtonStyle.OUTLINED, true, 12, () -> {
                    selectedMode = VIRTUAL_MODE;
                    renderChoices();
                    startSession();
                    renderAfterInteraction();
                });
        openVirtual.setVisibility(View.GONE);

        addressBlock = PhoneUi.containerBox(session, true, 12);
        addressBlock.setVisibility(View.GONE);
        TextView addressLabel = PhoneUi.text(addressBlock, host.getString(R.string.web_server_address), 12, false, 0);
        addressLabel.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        addressLabel.setTextColor(PhoneUi.withAlpha(colors.onPrimaryContainer(), 0.80f));
        address = PhoneUi.text(addressBlock, "", 16, false, 4);
        address.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        address.setTextColor(colors.onPrimaryContainer());
        address.setTextIsSelectable(true);
        copyLink = PhoneUi.button(addressBlock, host.getString(R.string.web_copy_link),
                PhoneUi.ButtonStyle.SURFACE_OUTLINED, true, 10, () -> {
                    if (!shownUrl.isEmpty()) {
                        host.getSystemService(ClipboardManager.class)
                                .setPrimaryClip(ClipData.newPlainText("DeX Web", shownUrl));
                    }
                });
        HoverTooltips.bind(copyLink, host.getString(R.string.tip_web_copy));

        PhoneUi.text(session, host.getString(R.string.web_server_hint), 13, true, 12);

        // Right column: Pairing card (hidden with zero gap when empty)
        pairingCard = PhoneUi.card(right, host.getString(R.string.web_pair), true);
        pairingCard.setVisibility(View.GONE);
        pairingContent = PhoneUi.column(themedContext);
        pairingCard.addView(pairingContent, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Right column: File transfer card
        LinearLayout transferCard = PhoneUi.card(right, host.getString(R.string.web_transfer), false);
        autoReceive = PhoneUi.toggle(
                transferCard,
                dark,
                host.getString(R.string.dexweb_auto_receive_files),
                host.getString(R.string.tip_web_auto_receive),
                preferences.getBoolean(DexWeb.AUTO_RECEIVE_FILES, false),
                checked -> {
                    preferences.edit().putBoolean(DexWeb.AUTO_RECEIVE_FILES, checked).apply();
                    DexService active = DexService.current;
                    if (checked && active != null && active.server() != null) active.server().approvePendingUpload();
                    renderAfterInteraction();
                }
        );

        files = PhoneUi.button(transferCard, host.getString(R.string.web_transfer),
                PhoneUi.ButtonStyle.OUTLINED, true, 12, openFilePicker);
        HoverTooltips.bind(files, host.getString(R.string.tip_web_files));
        files.setEnabled(false);

        sendStatus = PhoneUi.text(transferCard, "", 14, true, 12);
        sendStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sendStatus.setVisibility(View.GONE);

        receivedStatus = PhoneUi.text(transferCard, "", 14, true, 8);
        receivedStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        receivedStatus.setVisibility(View.GONE);

        incoming = PhoneUi.column(themedContext);
        incoming.setVisibility(View.GONE);
        transferCard.addView(incoming, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        int restoredScroll = draft.getInt("scroll");
        scroll.post(() -> scroll.scrollTo(0, restoredScroll));
        scroll.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                if (page != view) return;
                attached = true;
                updateVisibility();
            }
            @Override public void onViewDetachedFromWindow(View view) {
                if (page != view) return;
                attached = false;
                stopUpdates();
            }
        });
        renderSession();
        return scroll;
    }

    public Bundle saveState() {
        Bundle state = new Bundle(draft);
        if (pendingDocument != null) state.putString(PENDING_DOCUMENT, pendingDocument.toString());
        else state.remove(PENDING_DOCUMENT);
        if (page == null) return state;
        state.putInt("scroll", page.getScrollY());
        state.putBoolean("virtual_mode", selectedMode == VIRTUAL_MODE);
        if (selectedNetwork != null) state.putString("network", selectedNetwork.authority());
        if (directAccess != null) state.putBoolean(DexService.DIRECT_ACCESS, directAccess.isChecked());
        return state;
    }

    public void releaseView(View view) {
        if (page == null || page != view) return;
        draft = saveState();
        if (choiceMenu != null) choiceMenu.dismiss();
        attached = false;
        page = null;
        if (directAccess != null) directAccess.dispose();
        if (autoReceive != null) autoReceive.dispose();
        if (pairingContent != null) pairingContent.removeAllViews();
        if (incoming != null) incoming.removeAllViews();
        stopUpdates();
    }

    public void setHostStarted(boolean started) {
        this.started = started;
        updateVisibility();
    }

    private boolean visible() {
        return started && attached && page != null;
    }

    private void stopUpdates() {
        DexService.removeObserver(sessionChanged);
        handler.removeCallbacks(update);
        handler.removeCallbacks(renderVisibleSession);
    }

    private void updateVisibility() {
        stopUpdates();
        if (!visible()) return;
        DexService.addObserver(sessionChanged);
        ShellAccess.connect(host.getApplicationContext());
        refreshNetwork();
        refreshAfter = SystemClock.uptimeMillis() + 5000;
        handler.post(update);
    }

    private <T> void showChoices(View anchor, List<T> options, T selection, Consumer<T> choose) {
        if (choiceMenu != null) choiceMenu.dismiss();
        PopupMenu menu = PhoneUi.choiceMenu(anchor, options, selection, choose);
        menu.setOnDismissListener(popup -> {
            if (choiceMenu == popup) choiceMenu = null;
        });
        choiceMenu = menu;
        menu.show();
    }

    private void renderChoices() {
        PhoneUi.setText(network, selectedNetwork == null ? host.getString(R.string.web_no_address) : selectedNetwork.toString());
        network.setEnabled(!shownNetworks.isEmpty());
        PhoneUi.setText(mode, host.getString(selectedMode == VIRTUAL_MODE ? R.string.web_virtual_mode : R.string.web_wireless));
        redraw();
    }

    private void refreshNetwork() {
        try {
            List<NetworkChoice> addresses = NetworkChoice.available();
            if (addresses.equals(shownNetworks)) return;
            String authority = selectedNetwork != null ? selectedNetwork.authority() : draft.getString("network", "");
            selectedNetwork = addresses.stream().filter(item -> item.authority().equals(authority)).findFirst()
                    .orElse(addresses.isEmpty() ? null : addresses.get(0));
            shownNetworks = addresses;
            renderChoices();
        } catch (Exception e) {
            Journal.add("Đọc interface: " + ShellDisplay.describe(e));
        }
    }

    private void toggleSession() {
        DexService service = DexService.current;
        if (service != null) service.finish(host.getString(R.string.web_stop_requested));
        else startSession();
        renderAfterInteraction();
    }

    private void startSession() {
        if (ShellAccess.ready() == null) {
            if (ShizukuAccess.INSTANCE.status() != ShizukuStatus.READY) manageShizuku.run();
            else toast(ShellAccess.status);
            return;
        }
        if (blockWirelessStart()) { toast(host.getString(R.string.web_wireless_display_busy)); return; }
        refreshNetwork();
        if (selectedNetwork == null) {
            toast(host.getString(R.string.web_network_missing));
            return;
        }
        if (!ActivityNotifications.enabled(host)) {
            requestNotificationPermission();
            return;
        }
        boolean useVirtual = selectedMode == VIRTUAL_MODE;
        boolean direct = directAccess.isChecked();
        VirtualPreset selected = VirtualDisplaySettings.load(preferences);
        preferences.edit()
                .putBoolean("virtual_mode", useVirtual)
                .putBoolean(DexService.DIRECT_ACCESS, direct)
                .apply();
        launchingUntil = SystemClock.uptimeMillis() + 1200;
        host.startForegroundService(new Intent(host, DexService.class).putExtra(DexService.NETWORK, selectedNetwork.authority())
                .putExtra(DexService.VIRTUAL_WIDTH, useVirtual ? selected.width() : 0)
                .putExtra(DexService.VIRTUAL_HEIGHT, useVirtual ? selected.height() : 0)
                .putExtra(DexService.VIRTUAL_DPI, selected.dpi())
                .putExtra(DexService.DIRECT_ACCESS, direct));
    }

    private void requestNotificationPermission() {
        if (startAfterNotificationPermission) return;
        String permission = Manifest.permission.POST_NOTIFICATIONS;
        boolean rationale = Build.VERSION.SDK_INT >= 33 && host.shouldShowRequestPermissionRationale(permission);
        boolean runtime = Build.VERSION.SDK_INT >= 33
                && host.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED
                && (rationale || !preferences.getBoolean(NOTIFICATION_ASKED, false));
        if (runtime && rationale) {
            int theme = dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
            new AlertDialog.Builder(host, theme)
                    .setMessage(R.string.web_notification_required)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (dialog, which) -> launchNotificationPermission(true))
                    .show();
        } else {
            launchNotificationPermission(runtime);
        }
    }

    private void launchNotificationPermission(boolean runtime) {
        startAfterNotificationPermission = true;
        try {
            if (runtime) {
                preferences.edit().putBoolean(NOTIFICATION_ASKED, true).apply();
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
            } else {
                notificationSettings.launch(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, host.getPackageName()));
            }
        } catch (android.content.ActivityNotFoundException | SecurityException failure) {
            startAfterNotificationPermission = false;
            toast(host.getString(R.string.web_notification_required));
        }
    }

    private void onNotificationPermissionResult() {
        if (!startAfterNotificationPermission) return;
        if (!ActivityNotifications.enabled(host)) {
            startAfterNotificationPermission = false;
            toast(host.getString(R.string.web_notification_required));
        } else {
            continueStartAfterNotificationPermission();
        }
    }

    private void continueStartAfterNotificationPermission() {
        if (!startAfterNotificationPermission || !hostResumed) return;
        startAfterNotificationPermission = false;
        if (visible() && ActivityNotifications.enabled(host) && DexService.current == null) {
            startSession();
            renderAfterInteraction();
        }
    }

    private void renderAfterInteraction() {
        renderSession();
        redraw();
    }

    private void redraw() {
        if (page == null) return;
        page.requestLayout();
        page.postInvalidateOnAnimation();
    }

    public void documentSelected(Uri uri) {
        if (!"content".equals(uri.getScheme()) || host.isFinishing() || host.isDestroyed()) return;
        pendingDocument = uri;
        queueDocumentConfirmation();
    }

    public void setHostResumed(boolean resumed) {
        hostResumed = resumed;
        if (resumed) {
            queueDocumentConfirmation();
            if (ActivityNotifications.enabled(host)) continueStartAfterNotificationPermission();
        }
        else host.getWindow().getDecorView().removeCallbacks(showDocument);
    }

    public void destroy() {
        setHostResumed(false);
        notificationPermission.unregister();
        notificationSettings.unregister();
        if (sendConfirmation != null) sendConfirmation.dismiss();
        stopUpdates();
    }

    private void queueDocumentConfirmation() {
        if (!hostResumed || pendingDocument == null || sendConfirmation != null) return;
        View decor = host.getWindow().getDecorView();
        decor.removeCallbacks(showDocument);
        decor.post(showDocument);
    }

    private void showPendingDocument() {
        Uri uri = pendingDocument;
        if (uri == null || !hostResumed || sendConfirmation != null || host.isFinishing() || host.isDestroyed()) return;
        LanServer server = currentServer();
        if (sending || server == null || !server.hasFilePeer()) {
            pendingDocument = null;
            toast(host.getString(R.string.web_chrome_not_ready));
            return;
        }
        int theme = dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
        // The page is wrapped for theme and density. The dialog needs the resumed activity's window token.
        try {
            AlertDialog dialog = new AlertDialog.Builder(host, theme)
                    .setMessage(R.string.web_confirm_send)
                    .setPositiveButton(R.string.web_send, (view, which) -> {
                        pendingDocument = null;
                        sendFile(server, uri);
                    })
                    .setNegativeButton(R.string.web_cancel, null)
                    .create();
            dialog.setOnDismissListener(view -> {
                if (sendConfirmation == dialog) sendConfirmation = null;
                if (uri.equals(pendingDocument)) pendingDocument = null;
            });
            dialog.show();
            sendConfirmation = dialog;
        } catch (WindowManager.BadTokenException | WindowManager.InvalidDisplayException error) {
            pendingDocument = null;
            Journal.add("DeX Web · " + ShellDisplay.describe(error));
            toast(host.getString(R.string.web_send_failed, ""));
        }
    }

    private LanServer currentServer() {
        DexService service = DexService.current;
        return service == null ? null : service.server();
    }

    private void sendFile(LanServer server, Uri uri) {
        if (sending || server != currentServer() || !server.hasFilePeer()) {
            toast(host.getString(R.string.web_chrome_not_ready));
            return;
        }
        sending = true;
        sendMessage = host.getString(R.string.web_preparing_file);
        renderAfterInteraction();
        Context context = host.getApplicationContext();
        new Thread(() -> {
            String result;
            try {
                PhoneFileStorage.offer(context, server, uri);
                result = context.getString(R.string.web_download_offer_sent);
            } catch (Exception error) {
                result = context.getString(R.string.web_send_failed, error.getMessage());
            }
            String message = result;
            handler.post(() -> {
                sending = false;
                if (host.isDestroyed()) return;
                sendMessage = currentServer() == server ? message : "";
                renderAfterInteraction();
            });
        }, "dex-file-stage").start();
    }

    private void renderFiles(LanServer server) {
        files.setEnabled(!sending && server != null && server.hasFilePeer());
        if (server == null) sendMessage = "";
        PhoneUi.setText(sendStatus, sendMessage);
        sendStatus.setVisibility(sendMessage.isEmpty() ? View.GONE : View.VISIBLE);
        String progress = server == null ? "" : server.fileStatus();
        PhoneUi.setText(receivedStatus, progress);
        receivedStatus.setVisibility(progress.isEmpty() ? View.GONE : View.VISIBLE);
        FileTransfers.Offer offer = server == null ? null : server.incomingFile();
        String id = offer == null ? null : offer.id();
        if (Objects.equals(id, shownOffer)) return;
        shownOffer = id;
        incoming.removeAllViews();
        if (offer == null) {
            incoming.setVisibility(View.GONE);
            return;
        }
        incoming.setVisibility(View.VISIBLE);
        LinearLayout box = PhoneUi.containerBox(incoming, false, 12);
        PhoneUi.sectionLabel(box, host.getString(R.string.web_chrome_file), 0);
        PhoneUi.text(box, offer.name() + " · " + Formatter.formatFileSize(host, offer.size()), 14, false, 6);
        PhoneUi.FlowRowLayout actions = PhoneUi.actionRow(box, 12);
        PhoneUi.button(actions, host.getString(R.string.web_deny), PhoneUi.ButtonStyle.OUTLINED, false, 0,
                () -> answerFile(server, id, false));
        PhoneUi.button(actions, host.getString(R.string.web_save_download), PhoneUi.ButtonStyle.FILLED, false, 0,
                () -> answerFile(server, id, true));
    }

    private void answerFile(LanServer server, String id, boolean accept) {
        if (!server.answerFile(id, accept)) toast(host.getString(R.string.web_file_answer_failed));
        renderAfterInteraction();
    }

    private void renderSession() {
        if (page == null) return;
        boolean shellReady = ShellAccess.ready() != null;
        shellStatus.setVisibility(shellReady ? View.GONE : View.VISIBLE);
        PhoneUi.setText(shellStatus, ShellAccess.status);
        DexService active = DexService.current;
        boolean hasSession = active != null;
        boolean stopping = hasSession && !active.canShare();
        boolean launching = !hasSession && SystemClock.uptimeMillis() < launchingUntil;

        String badgeLabel;
        PhoneUi.BadgeTone badgeTone;
        if (stopping) {
            badgeLabel = host.getString(R.string.web_stopping);
            badgeTone = PhoneUi.BadgeTone.NEUTRAL;
        } else if (hasSession && active.streaming()) {
            badgeLabel = host.getString(R.string.web_running);
            badgeTone = PhoneUi.BadgeTone.ACTIVE;
        } else if (hasSession || launching) {
            badgeLabel = host.getString(R.string.web_opening);
            badgeTone = PhoneUi.BadgeTone.PROGRESS;
        } else {
            badgeLabel = host.getString(R.string.web_inactive);
            badgeTone = PhoneUi.BadgeTone.NEUTRAL;
        }
        PhoneUi.setText(sessionBadge, badgeLabel);
        if (shownBadgeTone != badgeTone) {
            shownBadgeTone = badgeTone;
            PhoneUi.styleBadge(sessionBadge, badgeTone);
        }

        String action = stopping ? host.getString(R.string.web_stopping) : hasSession ? host.getString(R.string.web_stop)
                : launching ? host.getString(R.string.web_opening) : host.getString(R.string.web_open);
        PhoneUi.setText(start, action);
        boolean blocked = !hasSession && shellReady && blockWirelessStart();
        start.setEnabled(!stopping && (hasSession || (!launching && !blocked)));
        mode.setEnabled(!hasSession && !launching);
        directAccess.setEnabled(!stopping);
        openVirtual.setVisibility(blocked && !launching ? View.VISIBLE : View.GONE);
        String detail = hasSession ? active.streaming() ? "" : active.descriptor()
                : blocked ? host.getString(R.string.web_wireless_display_busy)
                : DexService.wirelessDisplayBusy ? "" : DexService.lastFailure;
        PhoneUi.setText(sessionState, detail);
        sessionState.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        LanServer server = hasSession ? active.server() : null;
        if (server != null) {
            directAccess.setChecked(server.directAccessEnabled());
        }
        renderFiles(server);
        String url = server == null ? "" : server.accessUrl();
        if (!shownUrl.equals(url)) {
            shownUrl = url;
            address.setText(url);
            addressBlock.setVisibility(url.isEmpty() ? View.GONE : View.VISIBLE);
        }
        renderPairing(server);
    }

    private void renderPairing(LanServer server) {
        LanServer.Request request = server == null ? null : server.pending();
        List<LanServer.Device> devices = server == null ? List.of() : server.devices();
        String pairingState = String.valueOf(request) + devices;
        if (Objects.equals(pairingState, shownPairing)) return;
        shownPairing = pairingState;
        pairingContent.removeAllViews();
        if (server == null || (request == null && devices.isEmpty())) {
            pairingCard.setVisibility(View.GONE);
            return;
        }
        pairingCard.setVisibility(View.VISIBLE);
        if (request != null) {
            LinearLayout requestBox = PhoneUi.containerBox(pairingContent, false, 12);
            PhoneUi.text(requestBox, host.getString(R.string.web_pair_code, request.address(), request.code()),
                    15, false, 0);
            PhoneUi.FlowRowLayout actions = PhoneUi.actionRow(requestBox, 12);
            PhoneUi.button(actions, host.getString(R.string.web_deny), PhoneUi.ButtonStyle.OUTLINED, false, 0, () -> {
                server.deny(request.code());
                renderAfterInteraction();
            });
            PhoneUi.button(actions, host.getString(R.string.web_allow, request.code()),
                    PhoneUi.ButtonStyle.FILLED, false, 0, () -> {
                        if (!server.approve(request.code())) toast(host.getString(R.string.web_pair_expired));
                        renderAfterInteraction();
                    });
        }
        if (!devices.isEmpty()) {
            PhoneUi.sectionLabel(pairingContent, host.getString(R.string.web_trusted_devices), 12);
            for (LanServer.Device device : devices) {
                PhoneUi.button(pairingContent, host.getString(R.string.web_revoke, device.address(), device.id()),
                        PhoneUi.ButtonStyle.OUTLINED, true, 8, () -> {
                            server.revoke(device.id());
                            renderAfterInteraction();
                        });
            }
        }
    }

    private boolean blockWirelessStart() {
        return selectedMode == WIRELESS_MODE
                && (wirelessDisplayBusy != null ? wirelessDisplayBusy : DexService.wirelessDisplayBusy);
    }

    private void refreshWirelessDisplay() {
        IShellDisplay shell = ShellAccess.ready();
        if (shell == null) wirelessDisplayBusy = null;
        if (shell == null || DexService.current != null || checkingWirelessDisplay) return;
        checkingWirelessDisplay = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                return shell.wirelessDisplayBusy();
            } catch (Exception error) {
                return null;
            }
        }).thenAccept(busy -> handler.post(() -> {
            checkingWirelessDisplay = false;
            if (busy != null && ShellAccess.ready() == shell && visible()) {
                wirelessDisplayBusy = busy;
                renderSession();
            }
        }));
    }

    private void toast(String value) {
        Toast.makeText(host, value, Toast.LENGTH_LONG).show();
    }
}
