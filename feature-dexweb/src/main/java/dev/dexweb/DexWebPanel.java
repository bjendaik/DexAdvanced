package dev.dexweb;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;
import java.util.Objects;

public final class DexWebPanel {
    private static final String SAVED_WIDTH = "virtual_width";
    private static final String SAVED_HEIGHT = "virtual_height";
    private static final int WIRELESS_MODE = 0;
    private static final int VIRTUAL_MODE = 1;

    private final Activity host;
    private final SharedPreferences preferences;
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
            renderSession();
            handler.postDelayed(this, 700);
        }
    };
    private Bundle draft;
    private ScrollView page;
    private boolean started;
    private boolean attached;
    private Spinner network;
    private Spinner mode;
    private Spinner ratio;
    private Spinner resolution;
    private VirtualResolution.Ratio shownRatio;
    private LinearLayout resolutionRow;
    private Button start;
    private Switch directAccess;
    private Button copyLink;
    private Button files;
    private TextView shellStatus;
    private TextView sessionState;
    private TextView address;
    private LinearLayout pairing;
    private String shownUrl = "";
    private String shownPairing;
    private long launchingUntil;
    private long refreshAfter;
    private List<NetworkChoice> shownNetworks;

    public DexWebPanel(Activity host, Bundle state) {
        this.host = host;
        preferences = host.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        draft = state == null ? new Bundle() : new Bundle(state);
    }

    public View createView(Context context, boolean dark, int icon) {
        if (page != null) releaseView(page);
        var layout = PhoneUi.layout(PhoneUi.themed(context, dark));
        ScrollView scroll = layout.scroll();
        LinearLayout root = layout.content();
        page = scroll;
        shownUrl = "";
        shownPairing = null;
        shownNetworks = null;
        PhoneUi.hero(root, icon, "DeX Web", host.getString(R.string.web_subtitle));

        LinearLayout session = PhoneUi.card(root, host.getString(R.string.web_session));
        shellStatus = PhoneUi.text(session, "", 14);
        network = selector(session, host.getString(R.string.web_server_address));
        PhoneUi.text(session, host.getString(R.string.web_server_hint), 14);
        mode = selector(session, host.getString(R.string.web_display_mode));
        setOptions(mode, List.of(host.getString(R.string.web_wireless), host.getString(R.string.web_virtual_mode)));
        resolutionRow = PhoneUi.column(session.getContext());
        session.addView(resolutionRow);
        ratio = selector(resolutionRow, host.getString(R.string.web_virtual_ratio));
        setOptions(ratio, List.of(VirtualResolution.Ratio.values()));
        resolution = selector(resolutionRow, host.getString(R.string.web_virtual_resolution));
        boolean virtual = draft.getBoolean("virtual_mode", preferences.getBoolean("virtual_mode", false));
        mode.setSelection(virtual ? VIRTUAL_MODE : WIRELESS_MODE);
        VirtualResolution selected = VirtualResolution.restore(
                draft.getInt(SAVED_WIDTH, preferences.getInt(SAVED_WIDTH, VirtualResolution.DEFAULT.width())),
                draft.getInt(SAVED_HEIGHT, preferences.getInt(SAVED_HEIGHT, 0)));
        VirtualResolution.Ratio initialRatio = Objects.requireNonNull(selected.ratio());
        ratio.setSelection(initialRatio.ordinal());
        showResolutions(initialRatio, selected.height());
        ratio.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateResolutionChoices();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        updateResolutionVisibility();
        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateResolutionVisibility();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {
                updateResolutionVisibility();
            }
        });
        directAccess = PhoneUi.toggle(session, R.string.dexweb_direct_access, draft.getBoolean(DexService.DIRECT_ACCESS));
        directAccess.setOnCheckedChangeListener((button, checked) -> redraw());
        Switch autoReceive = PhoneUi.toggle(session, R.string.dexweb_auto_receive_files,
                preferences.getBoolean(DexWeb.AUTO_RECEIVE_FILES, false));
        autoReceive.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean(DexWeb.AUTO_RECEIVE_FILES, checked).apply();
            DexService active = DexService.current;
            if (checked && active != null && active.server() != null) active.server().approvePendingUpload();
            renderAfterInteraction();
        });
        start = PhoneUi.button(session, host.getString(R.string.web_open), true, this::toggleSession);
        sessionState = PhoneUi.text(session, "", 15);
        address = PhoneUi.text(session, "", 17);
        address.setTextIsSelectable(true);
        address.setVisibility(View.GONE);
        copyLink = PhoneUi.button(session, host.getString(R.string.web_copy_link), () -> {
            if (!shownUrl.isEmpty()) {
                host.getSystemService(ClipboardManager.class)
                        .setPrimaryClip(ClipData.newPlainText("DeX Web", shownUrl));
            }
        });
        copyLink.setVisibility(View.GONE);
        files = PhoneUi.button(session, host.getString(R.string.web_transfer), () ->
                host.startActivity(new Intent(host, FileTransferActivity.class).putExtra(DexWeb.DARK_THEME, dark)));
        files.setVisibility(View.GONE);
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
        if (page == null) return state;
        state.putInt("scroll", page.getScrollY());
        state.putBoolean("virtual_mode", mode.getSelectedItemPosition() == VIRTUAL_MODE);
        if (resolution.getSelectedItem() instanceof VirtualResolution selected) {
            state.putInt(SAVED_WIDTH, selected.width());
            state.putInt(SAVED_HEIGHT, selected.height());
        }
        if (network.getSelectedItem() instanceof NetworkChoice selected) state.putString("network", selected.authority());
        state.putBoolean(DexService.DIRECT_ACCESS, directAccess.isChecked());
        return state;
    }

    public void releaseView(View view) {
        if (page == null || page != view) return;
        draft = saveState();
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

    private Spinner selector(LinearLayout card, String title) {
        TextView label = PhoneUi.text(card, title, 15);
        Spinner spinner = new Spinner(card.getContext(), Spinner.MODE_DROPDOWN);
        spinner.setId(View.generateViewId());
        label.setLabelFor(spinner.getId());
        card.addView(spinner, new LinearLayout.LayoutParams(-1, PhoneUi.dp(card.getContext(), 48)));
        return spinner;
    }

    private <T> void setOptions(Spinner spinner, List<T> options) {
        ArrayAdapter<T> adapter = new ArrayAdapter<>(spinner.getContext(), android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
    }

    private void updateResolutionVisibility() {
        int visibility = mode.getSelectedItemPosition() == VIRTUAL_MODE ? View.VISIBLE : View.GONE;
        if (resolutionRow.getVisibility() == visibility) return;
        resolutionRow.setVisibility(visibility);
        redraw();
    }

    private void updateResolutionChoices() {
        if (!(ratio.getSelectedItem() instanceof VirtualResolution.Ratio selected) || selected == shownRatio) return;
        int previousHeight = resolution.getSelectedItem() instanceof VirtualResolution previous
                ? previous.height() : VirtualResolution.DEFAULT.height();
        showResolutions(selected, previousHeight);
        redraw();
    }

    private void showResolutions(VirtualResolution.Ratio selected, int preferredHeight) {
        List<VirtualResolution> options = selected.resolutions;
        int nearest = 0;
        for (int i = 1; i < options.size(); i++) {
            if (Math.abs(options.get(i).height() - preferredHeight)
                    < Math.abs(options.get(nearest).height() - preferredHeight)) nearest = i;
        }
        shownRatio = selected;
        setOptions(resolution, options);
        resolution.setSelection(nearest);
    }

    private void refreshNetwork() {
        try {
            List<NetworkChoice> addresses = NetworkChoice.available();
            if (addresses.equals(shownNetworks)) return;
            String authority = network.getSelectedItem() instanceof NetworkChoice old
                    ? old.authority() : draft.getString("network", "");
            int selected = 0;
            for (int i = 0; i < addresses.size(); i++) {
                if (addresses.get(i).authority().equals(authority)) {
                    selected = i;
                    break;
                }
            }
            setOptions(network, addresses);
            if (!addresses.isEmpty()) network.setSelection(selected);
            shownNetworks = addresses;
            redraw();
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
        refreshNetwork();
        if (!(network.getSelectedItem() instanceof NetworkChoice selectedNetwork)) {
            toast(host.getString(R.string.web_network_missing));
            return;
        }
        if (host.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            host.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 22);
            return;
        }
        boolean useVirtual = mode.getSelectedItemPosition() == VIRTUAL_MODE;
        updateResolutionChoices();
        VirtualResolution selected = (VirtualResolution) resolution.getSelectedItem();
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
        start.setEnabled(!stopping && (hasSession || (!launching && shellReady)));
        mode.setEnabled(!hasSession && !launching);
        ratio.setEnabled(mode.isEnabled());
        resolution.setEnabled(mode.isEnabled());
        directAccess.setEnabled(mode.isEnabled());
        String detail = hasSession ? active.descriptor() : DexService.lastFailure;
        PhoneUi.setText(sessionState, detail);
        sessionState.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        LanServer server = hasSession ? active.server() : null;
        if (server != null) directAccess.setChecked(server.directAccessEnabled());
        files.setVisibility(server == null ? View.GONE : View.VISIBLE);
        PhoneUi.setText(files, server != null && server.incomingFile() != null ? host.getString(R.string.web_transfer_pending) : host.getString(R.string.web_transfer));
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

    private void toast(String value) {
        Toast.makeText(host, value, Toast.LENGTH_LONG).show();
    }
}
