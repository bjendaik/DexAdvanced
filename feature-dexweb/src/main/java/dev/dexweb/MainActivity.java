package dev.dexweb;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;


import java.util.List;
import java.util.Objects;
public final class MainActivity extends Activity {
    private enum Mode {
        WIRELESS("Wireless DeX nội bộ"),
        VIRTUAL("Virtual display (30 FPS)");

        final String label;

        Mode(String label) { this.label = label; }

        @Override public String toString() { return label; }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable update = new Runnable() {
        @Override public void run() {
            renderSession();
            handler.postDelayed(this, 700);
        }
    };
    private Spinner network;
    private Spinner mode;
    private Spinner resolution;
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
    private boolean launching;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!DexWeb.isSupported()) { finish(); return; }
        LinearLayout root = PhoneUi.page(this);
        PhoneUi.heading(root, "DeX Web", 34);
        shellStatus = PhoneUi.text(root, "", 14);
        PhoneUi.button(root, "Kết nối dịch vụ DeX Web", () -> ShellAccess.connect(getApplicationContext()));
        network = selector(root, "Địa chỉ máy chủ");
        PhoneUi.button(root, "Làm mới địa chỉ mạng", this::refreshNetwork);
        PhoneUi.text(root, "HTTP cổng 8080. Dùng trên mạng riêng đáng tin cậy.", 14);
        mode = selector(root, "Chế độ hiển thị");
        setOptions(mode, List.of(Mode.values()));
        resolutionRow = new LinearLayout(this);
        resolutionRow.setOrientation(LinearLayout.VERTICAL);
        root.addView(resolutionRow);
        resolution = selector(resolutionRow, "Độ phân giải virtual display");
        setOptions(resolution, List.of(VirtualResolution.values()));
        var preferences = getPreferences(MODE_PRIVATE);
        mode.setSelection(preferences.getBoolean("virtual_mode", false) ? Mode.VIRTUAL.ordinal() : Mode.WIRELESS.ordinal());
        int savedWidth = preferences.getInt("virtual_width", VirtualResolution.FULL_HD.width);
        VirtualResolution selected;
        try {
            selected = VirtualResolution.fromWidth(savedWidth);
        } catch (IllegalArgumentException e) {
            selected = VirtualResolution.FULL_HD;
        }
        resolution.setSelection(selected.ordinal());
        updateResolutionVisibility();
        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateResolutionVisibility();
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {
                updateResolutionVisibility();
            }
        });
        directAccess = new Switch(this);
        directAccess.setText(R.string.dexweb_direct_access);
        directAccess.setChecked(state != null && state.getBoolean(DexService.DIRECT_ACCESS));
        root.addView(directAccess);
        start = PhoneUi.button(root, "Mở phiên", this::toggleSession);
        sessionState = PhoneUi.text(root, "", 15);
        address = PhoneUi.text(root, "", 17);
        address.setTextIsSelectable(true);
        copyLink = PhoneUi.button(root, "Sao chép link", () -> {
            if (!shownUrl.isEmpty()) {
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("DeX Web", shownUrl));
            }
        });
        copyLink.setVisibility(View.GONE);
        files = PhoneUi.button(root, "Truyền file", () -> startActivity(new Intent(this, FileTransferActivity.class)));
        files.setVisibility(View.GONE);
        pairing = new LinearLayout(this);
        pairing.setOrientation(LinearLayout.VERTICAL);
        root.addView(pairing);
    }

    @Override public void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean(DexService.DIRECT_ACCESS, directAccess.isChecked());
    }

    @Override public void onResume() {
        super.onResume();
        if (!DexWeb.isSupported()) return;
        ShellAccess.connect(getApplicationContext());
        refreshNetwork();
        handler.post(update);
    }

    @Override public void onPause() {
        handler.removeCallbacks(update);
        super.onPause();
    }

    private Spinner selector(LinearLayout parent, String title) {
        TextView label = PhoneUi.text(parent, title, 15);
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        spinner.setId(View.generateViewId());
        label.setLabelFor(spinner.getId());
        parent.addView(spinner, new LinearLayout.LayoutParams(-1, PhoneUi.dp(this, 48)));
        return spinner;
    }

    private <T> void setOptions(Spinner spinner, List<T> options) {
        ArrayAdapter<T> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
    }

    private void updateResolutionVisibility() {
        resolutionRow.setVisibility(mode.getSelectedItem() == Mode.VIRTUAL ? View.VISIBLE : View.GONE);
    }

    private void refreshNetwork() {
        try {
            List<NetworkChoice> addresses = NetworkChoice.available();
            int selected = addresses.indexOf(network.getSelectedItem());
            setOptions(network, addresses);
            if (!addresses.isEmpty()) network.setSelection(Math.max(0, selected));
        } catch (Exception e) {
            Journal.add("Đọc interface: " + ShellDisplay.describe(e));
        }
    }

    private void toggleSession() {
        DexService service = DexService.current;
        if (service != null) service.finish("Người dùng dừng phiên.");
        else startSession();
    }

    private void startSession() {
        if (ShellAccess.ready() == null) { toast(ShellAccess.status); return; }
        if (!(network.getSelectedItem() instanceof NetworkChoice host)) {
            toast("Không thấy địa chỉ LAN IPv4 riêng. Hãy kết nối Wi-Fi hoặc bật hotspot.");
            return;
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 22);
            return;
        }
        boolean useVirtual = mode.getSelectedItem() == Mode.VIRTUAL;
        VirtualResolution selected = (VirtualResolution) resolution.getSelectedItem();
        getPreferences(MODE_PRIVATE).edit().putBoolean("virtual_mode", useVirtual)
                .putInt("virtual_width", selected.width).apply();
        launching = true;
        handler.postDelayed(() -> launching = false, 1200);
        startForegroundService(new Intent(this, DexService.class).putExtra(DexService.NETWORK, host.authority())
                .putExtra(DexService.VIRTUAL_WIDTH, useVirtual ? selected.width : 0)
                .putExtra(DexService.DIRECT_ACCESS, directAccess.isChecked()));
        renderSession();
    }

    private void renderSession() {
        shellStatus.setText(ShellAccess.status);
        DexService active = DexService.current;
        boolean hasSession = active != null;
        if (hasSession) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String action = hasSession ? "Dừng phiên" : "Mở phiên";
        if (!action.contentEquals(start.getText())) start.setText(action);
        start.setEnabled(hasSession || (!launching && ShellAccess.ready() != null));
        mode.setEnabled(!hasSession && !launching);
        resolution.setEnabled(mode.isEnabled());
        directAccess.setEnabled(mode.isEnabled());
        sessionState.setText(hasSession ? active.descriptor() : DexService.lastFailure);
        LanServer server = hasSession ? active.server() : null;
        if (server != null) directAccess.setChecked(server.directAccessEnabled());
        files.setVisibility(server == null ? View.GONE : View.VISIBLE);
        String fileAction = server != null && server.incomingFile() != null ? "Truyền file · Có file chờ" : "Truyền file";
        if (!fileAction.contentEquals(files.getText())) files.setText(fileAction);
        String url = server == null ? "" : server.accessUrl();
        if (!shownUrl.equals(url)) {
            shownUrl = url;
            address.setText(url);
            copyLink.setVisibility(url.isEmpty() ? View.GONE : View.VISIBLE);
        }
        LanServer.Request request = server == null ? null : server.pending();
        List<LanServer.Device> devices = server == null ? List.of() : server.devices();
        String pairingState = String.valueOf(request) + devices;
        if (Objects.equals(pairingState, shownPairing)) return;
        shownPairing = pairingState;
        pairing.removeAllViews();
        if (server == null) return;
        if (request != null) {
            PhoneUi.heading(pairing, "Duyệt ghép nối", 20);
            PhoneUi.text(pairing, request.address() + " · Mã " + request.code() + "\nĐối chiếu mã trên Chrome.", 16);
            PhoneUi.button(pairing, "Cho phép " + request.code(), () -> {
                if (!server.approve(request.code())) toast("Yêu cầu đã hết hạn hoặc phiên đang bận.");
                renderSession();
            });
            PhoneUi.button(pairing, "Từ chối", () -> { server.deny(request.code()); renderSession(); });
        }
        if (!devices.isEmpty()) PhoneUi.heading(pairing, "Thiết bị được phép", 20);

        for (LanServer.Device device : devices) {
            PhoneUi.button(pairing, "Thu hồi " + device.address() + " · " + device.id(),
                    () -> { server.revoke(device.id()); renderSession(); });
        }
    }

    private void toast(String value) {
        Toast.makeText(this, value, Toast.LENGTH_LONG).show();
    }
}
