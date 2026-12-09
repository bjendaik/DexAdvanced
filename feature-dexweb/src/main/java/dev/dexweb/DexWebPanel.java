package dev.dexweb;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import com.dexadvanced.notifications.HoverTooltips;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class DexWebPanel {
    private static final String SAVED_WIDTH = "virtual_width";
    private static final String SAVED_HEIGHT = "virtual_height";
    private static final String PENDING_DOCUMENT = "pending_document";
    private static final int WIRELESS_MODE = 0;
    private static final int VIRTUAL_MODE = 1;

    private final Activity host;
    private final SharedPreferences preferences;
    private final Runnable openFilePicker;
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
    private Button network;
    private Button mode;
    private Button ratio;
    private Button resolution;
    private PopupMenu choiceMenu;
    private int selectedMode;
    private NetworkChoice selectedNetwork;
    private VirtualResolution selectedResolution;
    private VirtualResolution.Ratio selectedRatio;
    private LinearLayout resolutionRow;
    private Button start;
    private Button openVirtual;
    private Switch directAccess;
    private Button copyLink;
    private Button files;
    private TextView sendStatus;
    private TextView receivedStatus;
    private LinearLayout incoming;
    private String shownOffer;
    private String sendMessage = "";
    private boolean sending;
    private boolean hostResumed;
    private boolean dark;
    private Uri pendingDocument;
    private AlertDialog sendConfirmation;
    private TextView shellStatus;
    private TextView sessionState;
    private TextView address;
    private LinearLayout pairing;
    private String shownUrl = "";
    private String shownPairing;
    private long launchingUntil;
    private long refreshAfter;
    private List<NetworkChoice> shownNetworks;
    private boolean checkingWirelessDisplay;
    private Boolean wirelessDisplayBusy;

    public DexWebPanel(Activity host, Bundle state, Runnable openFilePicker) {
        this.host = host;
        this.openFilePicker = openFilePicker;
        preferences = host.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        draft = state == null ? new Bundle() : new Bundle(state);
        String selectedDocument = draft.getString(PENDING_DOCUMENT);
        if (selectedDocument != null) pendingDocument = Uri.parse(selectedDocument);
    }

    public View createView(Context context, boolean dark, int icon) {
        if (page != null) releaseView(page);
        this.dark = dark;
        var layout = PhoneUi.layout(PhoneUi.themed(context, dark));
        ScrollView scroll = layout.scroll();
        LinearLayout root = layout.content();
        page = scroll;
        shownUrl = "";
        shownPairing = null;
        shownOffer = null;
        shownNetworks = List.of();
        selectedNetwork = null;
        PhoneUi.hero(root, icon, "DeX Web", host.getString(R.string.web_subtitle));

        LinearLayout session = PhoneUi.card(root, host.getString(R.string.web_session));
        shellStatus = PhoneUi.text(session, "", 14);
        network = selector(session, host.getString(R.string.web_server_address), () ->
                showChoices(network, shownNetworks, selectedNetwork, value -> {
                    if (shownNetworks.contains(value)) {
                        selectedNetwork = value;
                        renderChoices();
                    }
                }));
        HoverTooltips.bind(network, host.getString(R.string.tip_web_network));
        PhoneUi.text(session, host.getString(R.string.web_server_hint), 14);
        List<String> modes = List.of(host.getString(R.string.web_wireless), host.getString(R.string.web_virtual_mode));
        selectedMode = draft.getBoolean("virtual_mode", preferences.getBoolean("virtual_mode", false))
                ? VIRTUAL_MODE : WIRELESS_MODE;
        mode = selector(session, host.getString(R.string.web_display_mode), () ->
                showChoices(mode, modes, modes.get(selectedMode), value -> {
                    selectedMode = modes.indexOf(value);
                    renderChoices();
                }));
        HoverTooltips.bind(mode, host.getString(R.string.tip_web_mode));

        Context rowContext = session.getContext();
        resolutionRow = new LinearLayout(rowContext);
        resolutionRow.setOrientation(LinearLayout.HORIZONTAL);
        session.addView(resolutionRow, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout ratioColumn = PhoneUi.column(rowContext);
        LinearLayout resolutionColumn = PhoneUi.column(rowContext);
        var ratioLayout = new LinearLayout.LayoutParams(0, -2, 1f);
        ratioLayout.setMarginEnd(PhoneUi.dp(rowContext, 10));
        resolutionRow.addView(ratioColumn, ratioLayout);
        resolutionRow.addView(resolutionColumn, new LinearLayout.LayoutParams(0, -2, 1.6f));

        selectedResolution = VirtualResolution.restore(
                draft.getInt(SAVED_WIDTH, preferences.getInt(SAVED_WIDTH, VirtualResolution.DEFAULT.width())),
                draft.getInt(SAVED_HEIGHT, preferences.getInt(SAVED_HEIGHT, 0)));
        selectedRatio = Objects.requireNonNull(selectedResolution.ratio());
        ratio = selector(ratioColumn, host.getString(R.string.web_virtual_ratio), () ->
                showChoices(ratio, List.of(VirtualResolution.Ratio.values()), selectedRatio, this::selectRatio));
        HoverTooltips.bind(ratio, host.getString(R.string.tip_web_ratio));
        resolution = selector(resolutionColumn, host.getString(R.string.web_virtual_resolution), () ->
                showChoices(resolution, selectedRatio.resolutions, selectedResolution, value -> {
                    selectedResolution = value;
                    renderChoices();
                }));
        HoverTooltips.bind(resolution, host.getString(R.string.tip_web_resolution));
        renderChoices();
        directAccess = PhoneUi.toggle(session, R.string.dexweb_direct_access, draft.getBoolean(DexService.DIRECT_ACCESS));
        HoverTooltips.bind(directAccess, host.getString(R.string.tip_web_direct));
        directAccess.setOnCheckedChangeListener((button, checked) -> redraw());
        Switch autoReceive = PhoneUi.toggle(session, R.string.dexweb_auto_receive_files,
                preferences.getBoolean(DexWeb.AUTO_RECEIVE_FILES, false));
        HoverTooltips.bind(autoReceive, host.getString(R.string.tip_web_auto_receive));
        autoReceive.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean(DexWeb.AUTO_RECEIVE_FILES, checked).apply();
            DexService active = DexService.current;
            if (checked && active != null && active.server() != null) active.server().approvePendingUpload();
            renderAfterInteraction();
        });
        start = PhoneUi.button(session, host.getString(R.string.web_open), true, this::toggleSession);
        HoverTooltips.bind(start, host.getString(R.string.tip_web_start));
        sessionState = PhoneUi.text(session, "", 15);
        openVirtual = PhoneUi.button(session, host.getString(R.string.web_open_virtual_instead), () -> {
            selectedMode = VIRTUAL_MODE;
            renderChoices();
            startSession();
            renderAfterInteraction();
        });
        address = PhoneUi.text(session, "", 17);
        address.setTextIsSelectable(true);
        address.setVisibility(View.GONE);
        copyLink = PhoneUi.button(session, host.getString(R.string.web_copy_link), () -> {
            if (!shownUrl.isEmpty()) {
                host.getSystemService(ClipboardManager.class)
                        .setPrimaryClip(ClipData.newPlainText("DeX Web", shownUrl));
            }
        });
        HoverTooltips.bind(copyLink, host.getString(R.string.tip_web_copy));
        copyLink.setVisibility(View.GONE);
        files = PhoneUi.button(session, host.getString(R.string.web_transfer), openFilePicker);
        HoverTooltips.bind(files, host.getString(R.string.tip_web_files));
        files.setVisibility(View.GONE);
        sendStatus = PhoneUi.text(session, "", 14);
        sendStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        receivedStatus = PhoneUi.text(session, "", 14);
        receivedStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        incoming = PhoneUi.column(session.getContext());
        session.addView(incoming);
        pairing = PhoneUi.column(session.getContext());
        session.addView(pairing);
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
        state.putInt(SAVED_WIDTH, selectedResolution.width());
        state.putInt(SAVED_HEIGHT, selectedResolution.height());
        if (selectedNetwork != null) state.putString("network", selectedNetwork.authority());
        state.putBoolean(DexService.DIRECT_ACCESS, directAccess.isChecked());
        return state;
    }

    public void releaseView(View view) {
        if (page == null || page != view) return;
        draft = saveState();
        if (choiceMenu != null) choiceMenu.dismiss();
        attached = false;
        page = null;
        pairing.removeAllViews();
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

    private Button selector(LinearLayout card, String title, Runnable openChoices) {
        TextView label = PhoneUi.text(card, title, 14);
        Button button = PhoneUi.button(card, "", openChoices);
        button.setId(View.generateViewId());
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        label.setLabelFor(button.getId());
        return button;
    }

    private <T> void showChoices(View anchor, List<T> options, T selection, Consumer<T> choose) {
        if (choiceMenu != null) choiceMenu.dismiss();
        PopupMenu menu = new PopupMenu(anchor.getContext(), anchor);
        for (int i = 0; i < options.size(); i++) {
            T option = options.get(i);
            menu.getMenu().add(0, i, i, option.toString()).setCheckable(true).setChecked(option.equals(selection));
        }
        menu.setOnMenuItemClickListener(item -> {
            choose.accept(options.get(item.getItemId()));
            return true;
        });
        menu.setOnDismissListener(popup -> {
            if (choiceMenu == popup) choiceMenu = null;
        });
        choiceMenu = menu;
        menu.show();
    }

    private void selectRatio(VirtualResolution.Ratio value) {
        int previousHeight = selectedResolution.height();
        selectedRatio = value;
        selectedResolution = value.resolutions.get(0);
        for (VirtualResolution option : value.resolutions) {
            if (Math.abs(option.height() - previousHeight) < Math.abs(selectedResolution.height() - previousHeight)) {
                selectedResolution = option;
            }
        }
        renderChoices();
    }

    private void renderChoices() {
        PhoneUi.setText(network, selectedNetwork == null ? host.getString(R.string.web_no_address) : selectedNetwork.toString());
        network.setEnabled(!shownNetworks.isEmpty());
        PhoneUi.setText(mode, host.getString(selectedMode == VIRTUAL_MODE ? R.string.web_virtual_mode : R.string.web_wireless));
        resolutionRow.setVisibility(selectedMode == VIRTUAL_MODE ? View.VISIBLE : View.GONE);
        PhoneUi.setText(ratio, selectedRatio.toString());
        PhoneUi.setText(resolution, selectedResolution.toString());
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
        if (ShellAccess.ready() == null) { toast(ShellAccess.status); return; }
        if (blockWirelessStart()) { toast(host.getString(R.string.web_wireless_display_busy)); return; }
        refreshNetwork();
        if (selectedNetwork == null) {
            toast(host.getString(R.string.web_network_missing));
            return;
        }
        if (host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            host.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 22);
            return;
        }
        boolean useVirtual = selectedMode == VIRTUAL_MODE;
        VirtualResolution selected = selectedResolution;
        preferences.edit().putBoolean("virtual_mode", useVirtual)
                .putInt(SAVED_WIDTH, selected.width()).putInt(SAVED_HEIGHT, selected.height()).apply();
        launchingUntil = SystemClock.uptimeMillis() + 1200;
        host.startForegroundService(new Intent(host, DexService.class).putExtra(DexService.NETWORK, selectedNetwork.authority())
                .putExtra(DexService.VIRTUAL_WIDTH, useVirtual ? selected.width() : 0)
                .putExtra(DexService.VIRTUAL_HEIGHT, useVirtual ? selected.height() : 0)
                .putExtra(DexService.DIRECT_ACCESS, directAccess.isChecked()));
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
        if (resumed) queueDocumentConfirmation();
        else host.getWindow().getDecorView().removeCallbacks(showDocument);
    }

    public void destroy() {
        setHostResumed(false);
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
        files.setVisibility(server == null ? View.GONE : View.VISIBLE);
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
        if (offer == null) return;
        LinearLayout card = PhoneUi.card(incoming, host.getString(R.string.web_chrome_file));
        PhoneUi.text(card, offer.name() + " · " + Formatter.formatFileSize(host, offer.size()), 16);
        PhoneUi.button(card, host.getString(R.string.web_save_download), () -> answerFile(server, id, true));
        PhoneUi.button(card, host.getString(R.string.web_deny), () -> answerFile(server, id, false));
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
        String action = stopping ? host.getString(R.string.web_stopping) : hasSession ? host.getString(R.string.web_stop)
                : launching ? host.getString(R.string.web_opening) : host.getString(R.string.web_open);
        PhoneUi.setText(start, action);
        boolean blocked = !hasSession && shellReady && blockWirelessStart();
        start.setEnabled(!stopping && (hasSession || (!launching && shellReady && !blocked)));
        mode.setEnabled(!hasSession && !launching);
        ratio.setEnabled(mode.isEnabled());
        resolution.setEnabled(mode.isEnabled());
        directAccess.setEnabled(mode.isEnabled());
        VirtualResolution actual = hasSession && active.streaming() ? active.virtualResolution() : null;
        if (actual != null && !actual.equals(selectedResolution)) {
            selectedResolution = actual;
            selectedRatio = Objects.requireNonNull(actual.ratio());
            renderChoices();
        }
        openVirtual.setVisibility(blocked && !launching ? View.VISIBLE : View.GONE);
        String detail = hasSession ? active.streaming() ? "" : active.descriptor()
                : blocked ? host.getString(R.string.web_wireless_display_busy)
                : DexService.wirelessDisplayBusy ? "" : DexService.lastFailure;
        PhoneUi.setText(sessionState, detail);
        sessionState.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        LanServer server = hasSession ? active.server() : null;
        if (server != null) directAccess.setChecked(server.directAccessEnabled());
        renderFiles(server);
        String url = server == null ? "" : server.accessUrl();
        if (!shownUrl.equals(url)) {
            shownUrl = url;
            address.setText(url);
            address.setVisibility(url.isEmpty() ? View.GONE : View.VISIBLE);
            copyLink.setVisibility(url.isEmpty() ? View.GONE : View.VISIBLE);
        }
        LanServer.Request request = server == null ? null : server.pending();
        List<LanServer.Device> devices = server == null ? List.of() : server.devices();
        String pairingState = String.valueOf(request) + devices;
        if (Objects.equals(pairingState, shownPairing)) return;
        shownPairing = pairingState;
        pairing.removeAllViews();
        if (server == null || (request == null && devices.isEmpty())) return;
        PhoneUi.heading(pairing, host.getString(R.string.web_pair), 16);
        if (request != null) {
            PhoneUi.text(pairing, host.getString(R.string.web_pair_code, request.address(), request.code()), 16);
            PhoneUi.button(pairing, host.getString(R.string.web_allow, request.code()), () -> {
                if (!server.approve(request.code())) toast(host.getString(R.string.web_pair_expired));
                renderAfterInteraction();
            });
            PhoneUi.button(pairing, host.getString(R.string.web_deny), () -> { server.deny(request.code()); renderAfterInteraction(); });
        }
        if (!devices.isEmpty()) PhoneUi.heading(pairing, host.getString(R.string.web_trusted_devices), 16);
        for (LanServer.Device device : devices) {
            PhoneUi.button(pairing, host.getString(R.string.web_revoke, device.address(), device.id()),
                    () -> { server.revoke(device.id()); renderAfterInteraction(); });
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
