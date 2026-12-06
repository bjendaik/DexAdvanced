package com.nhb.sda;

import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class DisplayPanel implements DisplayManager.DisplayListener {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable onState = this::render;
    private final Activity host;
    private final DexApplication app;
    private final DisplayModule module;
    private Context panelContext;
    private ScrollView page;
    private int scrollPosition;
    private boolean hostStarted;
    private ModeSpec draftMode;
    private PacingKey draftKey;
    private TextView androidRates;
    private TextView connection, externalHz, externalInfo, status, signalHz, phoneHz, capabilityInfo, hardwareInfo;
    private FrameProbe frameProbe;
    private double localFps = Double.NaN;
    private long localFpsAt;
    private int measuringId = -1;
    private final Runnable readFrameRate = this::renderMeasuredRate;
    private Spinner displays;
    private List<Bundle> available = new ArrayList<>();
    private MaterialButton samsungRefresh;
    private TextView dexReasonText;
    private LinearLayout signalGroup;
    private Spinner signalSize, signalRate;
    private MaterialButton signalApply, signalRestore;
    private TextView signalStatus;
    private List<ModeSpec> signalChoices = new ArrayList<>();
    private List<ModeSpec> signalSizes = new ArrayList<>();
    private List<ModeSpec> signalRates = new ArrayList<>();
    private ModeSpec signalActive;
    private boolean signalBusy;
    private PacingKey signalKey;
    private String signalScreen = "";

    private Spinner pacingSize, pacingRate;
    private MaterialButton pacingApply, phoneDefault;
    private MaterialSwitch autoApply;
    private TextView pacingStatus;
    private LinearLayout confirmation;
    private TextView confirmationTime;
    private MaterialButton cancelMode, keepMode;
    private String confirmationToken;
    private final Runnable updateConfirmation = this::renderConfirmation;
    private List<ModeSpec> pacingChoices = new ArrayList<>();
    private List<ModeSpec> pacingSizes = new ArrayList<>();
    private List<ModeSpec> pacingRates = new ArrayList<>();
    private ModeSpec pacingActive;
    private boolean pacingBusy;
    private PacingKey pacingKey;
    private String pacingScreen = "";
    private Bundle selected;
    private String displayPreference = "";
    private String fingerprint = "";
    private boolean syncing, visible;

    private record PacingKey(String screen, String topology, String physicalTiming,
                             String composerTiming, String samsungTarget, String confirmed, int pacingRate) {}

    public DisplayPanel(Activity host) {
        this.host = host;
        this.app = DexApplication.from(host);
        this.module = app.display;
    }

    public void setHostStarted(boolean started) {
        hostStarted = started;
        updateVisibility();
    }

    private void updateVisibility() {
        boolean show = hostStarted && page != null && page.isAttachedToWindow();
        if (show == visible) return;
        if (!show) {
            hide();
            return;
        }
        visible = true;
        host.getSystemService(DisplayManager.class).registerDisplayListener(this, handler);
        app.shizuku.add(onState);
        app.shizuku.refresh();
        render();
    }

    private void hide() {
        if (!visible) return;
        draftKey = pacingBusy ? null : pacingKey;
        draftMode = draftKey == null ? null : selectedPacing();
        scrollPosition = page.getScrollY();
        visible = false;
        handler.removeCallbacksAndMessages(null);
        frameProbe.setRunning(false);
        measuringId = -1;
        localFps = Double.NaN;
        app.shizuku.remove(onState);
        host.getSystemService(DisplayManager.class).unregisterDisplayListener(this);
    }

    public View createView(Context context, boolean dark, int accent, int onAccent, int surface, int pageIcon) {
        hide();
        Configuration configuration = new Configuration(context.getResources().getConfiguration());
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        panelContext = new ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.Theme_Dex);
        fingerprint = "";
        pacingKey = null;
        pacingScreen = "";
        signalKey = null;
        signalScreen = "";
        measuringId = -1;
        localFps = Double.NaN;
        LinearLayout root = Ui.column(panelContext);
        Ui.pad(root, 20);
        LinearLayout heading = new LinearLayout(panelContext);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        var badge = new GradientDrawable();
        badge.setShape(GradientDrawable.OVAL);
        badge.setColor(accent);
        var icon = new ImageView(panelContext);
        icon.setImageResource(pageIcon);
        icon.setColorFilter(onAccent);
        icon.setBackground(badge);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int inset = Ui.dp(panelContext, 11);
        icon.setPadding(inset, inset, inset, inset);
        var iconLayout = new LinearLayout.LayoutParams(Ui.dp(panelContext, 48), Ui.dp(panelContext, 48));
        iconLayout.setMarginEnd(Ui.dp(panelContext, 14));
        heading.addView(icon, iconLayout);
        var title = Ui.heading(heading, host.getString(R.string.display_title), 26);
        title.setTextColor(dark ? Color.WHITE : Color.BLACK);
        title.setAccessibilityHeading(true);
        root.addView(heading);
        Ui.space(root, 12);
        connection = Ui.text(root, "", 14);
        Ui.space(root, 12);
        Ui.text(root, host.getString(R.string.display_android_rates), 13);
        androidRates = Ui.text(root, "", 14);
        Ui.space(root, 16);

        var columns = new DisplayColumns(panelContext);
        root.addView(columns);
        LinearLayout card = Ui.card(columns.left, surface);
        Ui.heading(card, host.getString(R.string.display_device), 20);
        displays = spinner(card, host.getString(R.string.display_choose), this::selectDisplay);
        Ui.text(card, host.getString(R.string.display_measured_pacing), 13);
        externalHz = Ui.heading(card, "— fps", 34);
        frameProbe = new FrameProbe(panelContext, fps -> {
            localFps = fps;
            localFpsAt = android.os.SystemClock.elapsedRealtime();
        });
        card.addView(frameProbe, new LinearLayout.LayoutParams(Ui.dp(panelContext, 4), Ui.dp(panelContext, 4)));
        signalHz = Ui.text(card, host.getString(R.string.display_signal_missing), 14);
        phoneHz = Ui.text(card, host.getString(R.string.display_phone_hz_prefix) + "—", 14);
        externalInfo = Ui.text(card, "", 14);
        capabilityInfo = Ui.text(card, "", 14);
        hardwareInfo = Ui.text(card, "", 14);

        card = Ui.card(columns.right, surface);
        Ui.heading(card, host.getString(R.string.display_dex_section), 18);
        samsungRefresh = Ui.button(card, host.getString(R.string.display_high_refresh_on), accent, this::samsungHighRefresh);
        dexReasonText = Ui.text(card, "", 13);
        status = Ui.text(card, "", 14);
        Ui.space(card, 14);

        Ui.heading(card, host.getString(R.string.display_signal_section), 18);
        signalGroup = Ui.column(panelContext);
        card.addView(signalGroup);
        signalSize = spinner(signalGroup, host.getString(R.string.display_resolution), this::updateSignalRates);
        signalRate = spinner(signalGroup, host.getString(R.string.display_refresh_rate), () -> setSignalEnabled(app.shizuku.snapshot()));
        signalApply = Ui.button(signalGroup, host.getString(R.string.display_signal_apply), accent, () -> {
            ModeSpec choice = selectedSignal();
            if (choice != null && signalApply.isEnabled()) requestSignal(choice.encode());
        });
        signalRestore = Ui.button(signalGroup, host.getString(R.string.display_restore_signal), accent, () -> requestSignal(""));
        signalStatus = Ui.text(card, "", 14);
        Ui.space(card, 14);

        Ui.heading(card, host.getString(R.string.display_app_pacing), 18);
        pacingSize = spinner(card, host.getString(R.string.display_resolution), this::updatePacingRates);
        pacingRate = spinner(card, host.getString(R.string.display_refresh_rate), () -> setPacingEnabled(app.shizuku.snapshot()));
        pacingApply = Ui.button(card, host.getString(R.string.display_pacing_apply), accent, () -> {
            ModeSpec choice = selectedPacing();
            if (choice != null && pacingApply.isEnabled()) requestPacing(choice.encode());
        });
        confirmation = Ui.column(panelContext);
        confirmation.setVisibility(View.GONE);
        card.addView(confirmation);
        confirmationTime = Ui.text(confirmation, "", 14);
        LinearLayout answers = new LinearLayout(panelContext);
        confirmation.addView(answers);
        cancelMode = Ui.button(answers, host.getString(R.string.display_cancel), accent, () -> finishMode(false));
        keepMode = Ui.button(answers, host.getString(R.string.display_keep), accent, () -> finishMode(true));
        cancelMode.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        keepMode.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        pacingStatus = Ui.text(card, host.getString(R.string.display_no_pacing), 14);
        phoneDefault = Ui.button(card, host.getString(R.string.display_restore_phone), accent, () -> requestPacing(""));
        autoApply = Ui.toggle(card, host.getString(R.string.display_auto_apply), module.autoApply(), enabled -> {
            if (enabled != module.autoApply()) module.setAutoApply(enabled);
        });
        ScrollView next = Ui.scroll(panelContext, root);
        page = next;
        int savedScroll = scrollPosition;
        next.post(() -> next.scrollTo(0, savedScroll));
        next.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                if (page == view) updateVisibility();
            }
            @Override public void onViewDetachedFromWindow(View view) {
                if (page == view) hide();
            }
        });
        render();
        return page;
    }

    private Spinner spinner(LinearLayout card, String label, Runnable change) {
        TextView field = Ui.text(card, label, 13);
        Spinner spinner = new Spinner(panelContext, Spinner.MODE_DROPDOWN);
        spinner.setId(View.generateViewId());
        field.setLabelFor(spinner.getId());
        spinner.setMinimumHeight(Ui.dp(panelContext, 46));
        card.addView(spinner);
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> a, View v, int i, long id) { if (!syncing) change.run(); }
            @Override public void onNothingSelected(AdapterView<?> a) {}
        });
        return spinner;
    }

    private void data(Spinner spinner, List<String> labels, int index) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(panelContext, android.R.layout.simple_spinner_item,
                labels.isEmpty() ? java.util.Collections.singletonList("—") : labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        if (!labels.isEmpty()) spinner.setSelection(Math.max(0, Math.min(index, labels.size() - 1)));
    }

    private void render() {
        if (host.isFinishing() || host.isDestroyed() || connection == null) return;
        Bundle state = app.shizuku.snapshot();
        connection.setText(FloatingWidgetService.running ? host.getString(R.string.display_background_running) : host.getString(R.string.display_background_stopped));
        autoApply.setChecked(module.autoApply());
        available = new ArrayList<>();
        for (Bundle screen : RefreshRateMonitor.screens(state)) {
            if (RefreshRateMonitor.external(screen)) available.add(screen);
        }
        for (Bundle screen : RefreshRateMonitor.screens(state)) {
            String physical = screen.getString("physical", "");
            if (screen.getInt("id") == Display.DEFAULT_DISPLAY
                    && screen.getInt("type") == DisplayDetectionManager.INTERNAL && !physical.isEmpty()) {
                Bundle phone = new Bundle(screen);
                phone.putString("identity", "phone:" + physical);
                phone.putString("name", host.getString(R.string.display_phone_screen));
                available.add(phone);
            }
        }
        int index = 0;
        for (int i = 0; i < available.size(); i++) {
            if (displayPreference.equals(displayIdentity(available.get(i)))) {
                index = i;
                break;
            }
        }
        String newFingerprint = available.stream()
                .map(b -> b.getString("identity") + "/" + b.getInt("id") + "/" + b.getString("name"))
                .collect(java.util.stream.Collectors.joining(";"));
        selected = available.isEmpty() ? null : available.get(index);
        if (!fingerprint.equals(newFingerprint) || displays.getAdapter() == null) {
            fingerprint = newFingerprint;
            syncing = true;
            data(displays, available.stream().map(b -> b.getString("name")).collect(java.util.stream.Collectors.toList()), index);
            syncing = false;
        }
        renderExternal();
        var rates = new ArrayList<String>();
        for (Display display : host.getSystemService(DisplayManager.class).getDisplays()) {
            float rate = RefreshRateMonitor.reported(display);
            if (Float.isFinite(rate)) {
                String name = display.getDisplayId() == Display.DEFAULT_DISPLAY
                        ? host.getString(R.string.display_phone) : display.getName();
                rates.add(name + " · #" + display.getDisplayId() + " · " + RefreshRateMonitor.hz(rate) + " Hz");
            }
        }
        androidRates.setText(String.join("\n", rates));
        String message = state.getString("message", "");
        String samsungMode = state.getString("samsungMode", "");
        if (!samsungMode.isEmpty()) message += (host.getString(R.string.display_samsung_mode) + " ") + samsungMode;
        status.setText(message);
        renderConfirmation();
    }

    private void selectDisplay() {
        int i = displays.getSelectedItemPosition();
        Bundle next = i >= 0 && i < available.size() ? available.get(i) : null;
        if (selected == next) return;
        selected = next;
        if (next != null) displayPreference = displayIdentity(next);
        renderExternal();
    }

    private static String displayIdentity(Bundle screen) {
        String identity = screen.getString("identity", "");
        return identity.isEmpty() ? "#" + screen.getInt("id") : identity;
    }

    private String screenKey() { return selected == null ? "" : selected.getInt("id") + ":" + selected.getString("identity", ""); }

    private void renderExternal() {
        var state = app.shizuku.snapshot();
        Bundle phoneScreen = null;
        Bundle externalScreen = null;
        for (Bundle item : RefreshRateMonitor.screens(state)) {
            if (item.getInt("id") == Display.DEFAULT_DISPLAY && item.getInt("type") == DisplayDetectionManager.INTERNAL) {
                phoneScreen = item;
            } else if (RefreshRateMonitor.external(item) && externalScreen == null) {
                externalScreen = item;
            }
        }
        Bundle extSource = selected != null && selected.getInt("type") != DisplayDetectionManager.INTERNAL
                ? selected : externalScreen;
        if (extSource == null) {
            signalHz.setText(host.getString(R.string.display_signal_missing));
        } else {
            String androidHz = RefreshRateMonitor.hz(extSource.getFloat("reported")) + " Hz";
            ModeSpec composer = ModeSpec.parse(extSource.getString("composerTiming", ""));
            ModeSpec extActive = ModeSpec.of(RefreshRateMonitor.active(extSource));
            String resPrefix = extActive == null ? "" : extActive.width() + " × " + extActive.height() + " · ";
            signalHz.setText(host.getString(R.string.display_signal_prefix) + resPrefix
                    + (composer == null ? androidHz : RefreshRateMonitor.hz(composer.hz()) + " Hz (Qualcomm)"));
        }
        if (phoneScreen != null) {
            ModeSpec phoneTiming = ModeSpec.parse(phoneScreen.getString("pacingTiming", ""));
            if (phoneTiming == null) phoneTiming = ModeSpec.of(RefreshRateMonitor.active(phoneScreen));
            String phoneRate = phoneTiming != null
                    ? phoneTiming.width() + " × " + phoneTiming.height() + " · " + RefreshRateMonitor.hz(phoneTiming.hz()) + " Hz"
                    : RefreshRateMonitor.hz(phoneScreen.getFloat("reported")) + " Hz";
            phoneHz.setText(host.getString(R.string.display_phone_hz_prefix) + phoneRate);
        } else {
            Display fallbackPhone = host.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            float r = RefreshRateMonitor.reported(fallbackPhone);
            phoneHz.setText(host.getString(R.string.display_phone_hz_prefix)
                    + (Float.isFinite(r) ? RefreshRateMonitor.hz(r) + " Hz" : "—"));
        }

        if (selected == null) {
            externalInfo.setText(host.getString(R.string.display_external_missing));
        } else {
            String androidHz = RefreshRateMonitor.hz(selected.getFloat("reported")) + " Hz";
            ModeSpec composer = ModeSpec.parse(selected.getString("composerTiming", ""));
            var active = RefreshRateMonitor.active(selected);
            double max = active == null ? 0 : Arrays.stream(RefreshRateMonitor.modes(selected))
                    .filter(m -> m.getPhysicalWidth() == active.getPhysicalWidth() && m.getPhysicalHeight() == active.getPhysicalHeight())
                    .mapToDouble(Display.Mode::getRefreshRate).max().orElse(active.getRefreshRate());
            boolean wireless = selected.getInt("type") == DisplayDetectionManager.WIFI;
            externalInfo.setText(selected.getString("transport") + "\n"
                    + (wireless ? (host.getString(R.string.display_virtual_mode) + " ") : (host.getString(R.string.display_physical_mode) + " ")) + RefreshRateMonitor.resolution(RefreshRateMonitor.active(selected))
                    + " · Logic " + selected.getInt("width") + " × " + selected.getInt("height")
                    + (host.getString(R.string.display_max_at_resolution) + " ") + RefreshRateMonitor.hz((float) max) + " Hz"
                    + (wireless ? host.getString(R.string.display_wireless_limit) : composer == null ? host.getString(R.string.display_android_source)
                            : "\nQualcomm · " + composer.width() + " × " + composer.height()
                                    + (host.getString(R.string.display_android_reported) + " ") + androidHz));
        }

        boolean samsungSession = state.getBoolean("samsungSession");
        boolean dexSupported = state.getBoolean("capDexSupported", true);
        samsungRefresh.setText(samsungSession ? host.getString(R.string.display_high_refresh_off) : host.getString(R.string.display_high_refresh_on));
        samsungRefresh.setVisibility(!dexSupported && !samsungSession ? View.GONE : View.VISIBLE);
        samsungRefresh.setEnabled(module.canToggle(selected));
        String dexReason = !dexSupported ? state.getString("dexUnavailableReason", "") : "";
        dexReasonText.setVisibility(dexReason.isEmpty() ? View.GONE : View.VISIBLE);
        dexReasonText.setText(dexReason);

        String level = state.getString("supportLevel", "");
        String levelLabel = state.getString("supportLevelLabel", "");
        String sigStrat = state.getString("signalStrategyLabel", "");
        String paceStrat = state.getString("pacingStrategyLabel", "");
        if (!level.isEmpty()) {
            capabilityInfo.setVisibility(View.VISIBLE);
            capabilityInfo.setText(host.getString(R.string.display_capability_prefix) + level + " · " + levelLabel
                    + "\nTín hiệu: " + sigStrat + "\nNhịp vẽ: " + paceStrat);
        } else {
            capabilityInfo.setVisibility(View.GONE);
        }

        int candidate = selected == null ? -1 : selected.getInt("id");
        Display current = host.getDisplay();
        int local = current != null && current.getDisplayId() == candidate && visible ? candidate : -1;
        if (measuringId != local) {
            frameProbe.setRunning(false);
            localFps = Double.NaN;
            measuringId = local;
        }
        frameProbe.setRunning(local >= 0);
        renderMeasuredRate();
        hardwareInfo.setText("CPU · " + state.getString("cpu", "—")
                + "\nGPU · " + state.getString("gpu", "—"));
        renderSignal(state);
        renderPacing(state);
    }

    private void renderMeasuredRate() {
        handler.removeCallbacks(readFrameRate);
        int target = selected == null ? -1 : selected.getInt("id");
        long now = android.os.SystemClock.elapsedRealtime();
        double fps = target >= 0 && target == measuringId && now - localFpsAt < 1800
                ? localFps : Double.NaN;
        externalHz.setText(Double.isFinite(fps) ? RefreshRateMonitor.hz((float) fps) + " fps" : "— fps");
        if (visible) handler.postDelayed(readFrameRate, 400);
    }

    private void samsungHighRefresh() {
        module.toggleHighRefresh(host, selected, this::completed);
    }

    private void renderSignal(Bundle state) {
        boolean isExternal = selected != null && selected.getInt("type") != DisplayDetectionManager.INTERNAL;
        if (!isExternal) {
            signalGroup.setVisibility(View.GONE);
            signalKey = null;
            signalStatus.setText(selected == null
                    ? host.getString(R.string.display_external_missing)
                    : "Đang chọn màn hình điện thoại; chuyển sang màn hình ngoài để chỉnh tín hiệu ngoài.");
            return;
        }
        String screen = screenKey();
        if (!screen.equals(signalScreen)) {
            signalScreen = screen;
            signalKey = null;
            if (!signalChoices.isEmpty()) setSignalChoices(List.of(), null);
        }
        boolean wiredOrMiracastOk = app.shizuku.connected() && state.getBoolean("journal")
                && state.getBoolean("capSignalSupported", false);
        if (!wiredOrMiracastOk) {
            signalGroup.setVisibility(View.VISIBLE);
            signalKey = null;
            if (!signalChoices.isEmpty()) setSignalChoices(List.of(), null);
            setSignalEnabled(state);
            String reason = state.getString("signalUnavailableReason", "");
            if (!app.shizuku.connected()) signalStatus.setText("Cần kết nối Shizuku để kiểm tra tín hiệu màn hình ngoài.");
            else if (selected.getInt("type") == DisplayDetectionManager.WIFI) {
                signalStatus.setText(host.getString(R.string.display_miracast_limited));
            } else {
                signalStatus.setText(reason.isEmpty() ? "Thiết bị chưa hỗ trợ API chỉnh tín hiệu màn hình ngoài." : reason);
            }
            return;
        }
        signalGroup.setVisibility(View.VISIBLE);
        if (windowChanging(state)) {
            signalKey = null;
            setSignalEnabled(state);
        } else {
            PacingKey key = pacingKey(state);
            if (visible && !signalBusy && !key.equals(signalKey)) readSignal(key);
            else setSignalEnabled(state);
        }
    }

    private ModeSpec selectedSignal() {
        int index = signalRate.getSelectedItemPosition();
        return index >= 0 && index < signalRates.size() ? signalRates.get(index) : null;
    }

    private void setSignalChoices(List<ModeSpec> choices, ModeSpec active) {
        signalChoices = choices;
        signalActive = DisplayOptions.pickerMode(choices, active, null);
        signalSizes = choices.stream().map(DisplayPanel::dimensions).distinct()
                .collect(java.util.stream.Collectors.toList());
        int size = signalActive == null ? 0 : Math.max(0, signalSizes.indexOf(dimensions(signalActive)));
        syncing = true;
        data(signalSize, signalSizes.stream().map(m -> m.width() + " × " + m.height())
                .collect(java.util.stream.Collectors.toList()), size);
        syncing = false;
        updateSignalRates();
    }

    private void updateSignalRates() {
        int size = signalSize.getSelectedItemPosition();
        signalRates = size >= 0 && size < signalSizes.size() ? signalChoices.stream()
                .filter(mode -> dimensions(mode).equals(signalSizes.get(size)))
                .collect(java.util.stream.Collectors.toList()) : new ArrayList<>();
        int index = signalRates.indexOf(signalActive);
        syncing = true;
        data(signalRate, signalRates.stream().map(mode -> RefreshRateMonitor.hz(mode.hz()) + " Hz")
                .collect(java.util.stream.Collectors.toList()), Math.max(0, index));
        syncing = false;
        setSignalEnabled(app.shizuku.snapshot());
    }

    private void setSignalEnabled(Bundle state) {
        boolean ready = !signalBusy && !windowChanging(state) && app.shizuku.connected();
        boolean idle = ready && signalKey != null && state.getBoolean("capSignalSupported", false);
        signalSize.setEnabled(idle && signalSizes.size() > 1);
        signalRate.setEnabled(idle && signalRates.size() > 1);
        signalApply.setEnabled(idle && selectedSignal() != null);
        signalRestore.setEnabled(ready && state.getBoolean("capSignalSupported", false));
    }

    private void readSignal(PacingKey key) {
        int id = selected.getInt("id");
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        signalKey = key;
        signalBusy = true;
        setSignalEnabled(app.shizuku.snapshot());
        signalStatus.setText(host.getString(R.string.display_reading_modes));
        app.shizuku.submit(api -> api.applyExternalSignal(id, target, null), result -> {
            signalBusy = false;
            if (host.isDestroyed() || !visible) {
                if (key.equals(signalKey)) signalKey = null;
                return;
            }
            Bundle state = app.shizuku.snapshot();
            if (!key.equals(signalKey) || selected == null || !key.equals(pacingKey(state))) {
                renderSignal(state);
                return;
            }
            signalStatus.setText(result.getString("message", ""));
            var values = result.getStringArrayList("choices");
            List<ModeSpec> choices = values == null ? List.of() : values.stream().map(ModeSpec::parse)
                    .collect(java.util.stream.Collectors.toList());
            setSignalChoices(choices, ModeSpec.parse(result.getString("activeTiming")));
        });
    }

    private void requestSignal(String timing) {
        if (signalBusy || selected == null) return;
        int id = selected.getInt("id");
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        String screen = screenKey();
        signalBusy = true;
        setSignalEnabled(app.shizuku.snapshot());
        if (!timing.isEmpty()) {
            signalStatus.setText(host.getString(R.string.display_reconnecting));
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        app.shizuku.submit(api -> api.applyExternalSignal(id, target, timing), result -> {
            signalBusy = false;
            app.diagnostics.log(result.getString("message"));
            if (result.getBoolean("ok")) signalKey = null;
            if (visible && !host.isDestroyed() && screen.equals(screenKey())) {
                signalStatus.setText(result.getString("message", ""));
                setSignalEnabled(app.shizuku.snapshot());
            }
            app.shizuku.refresh();
        });
    }

    private void renderPacing(Bundle state) {
        pacingStatus.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        String screen = screenKey();
        if (!screen.equals(pacingScreen)) {
            pacingScreen = screen;
            pacingKey = null;
            if (!pacingChoices.isEmpty()) setPacingChoices(List.of(), null, null);
        }
        boolean phone = selected != null && selected.getInt("type") == DisplayDetectionManager.INTERNAL;
        boolean phoneFallbackActive = !phone && !state.getBoolean("capExternalPacesetter", false)
                && state.getBoolean("capPhonePacing", false);
        phoneDefault.setVisibility(phone || phoneFallbackActive ? View.VISIBLE : View.GONE);
        boolean pacingSupported = selected != null && app.shizuku.connected() && state.getBoolean("journal")
                && (phone ? state.getBoolean("capPhonePacing", true)
                : (selected.getInt("type") == DisplayDetectionManager.EXTERNAL
                && (state.getBoolean("capExternalPacesetter", false) || state.getBoolean("capPhonePacing", false))));
        if (!pacingSupported) {
            pacingKey = null;
            if (!pacingChoices.isEmpty()) setPacingChoices(List.of(), null, null);
            setPacingEnabled(state);
            if (!app.shizuku.connected()) {
                pacingStatus.setText("Cần kết nối Shizuku để điều chỉnh nhịp vẽ ứng dụng.");
            } else if (selected != null && selected.getInt("type") == DisplayDetectionManager.WIFI) {
                pacingStatus.setText(host.getString(R.string.display_miracast_limited));
            } else {
                String reason = state.getString("pacingUnavailableReason", "");
                pacingStatus.setText(reason.isEmpty() ? host.getString(R.string.display_no_pacing) : reason);
            }
        } else if (windowChanging(state)) {
            pacingKey = null;
            setPacingEnabled(state);
        } else {
            PacingKey key = pacingKey(state);
            if (visible && !pacingBusy && !key.equals(pacingKey)) readPacing(key);
            else setPacingEnabled(state);
        }
    }

    private PacingKey pacingKey(Bundle state) {
        ModeSpec androidMode = ModeSpec.of(RefreshRateMonitor.active(selected));
        return new PacingKey(screenKey(), fingerprint,
                selected.getString("pacingTiming", androidMode == null ? "" : androidMode.encode()),
                selected.getString("composerTiming", ""), state.getString("samsungTarget", ""),
                state.getString("confirmed", ""), state.getInt("pacingRate"));
    }

    private static boolean windowChanging(Bundle state) {
        return !state.getString("token", "").isEmpty() || state.getBoolean("recovering");
    }

    private static ModeSpec dimensions(ModeSpec mode) {
        return new ModeSpec(mode.width(), mode.height(), 0);
    }

    private ModeSpec selectedPacing() {
        int index = pacingRate.getSelectedItemPosition();
        return index >= 0 && index < pacingRates.size() ? pacingRates.get(index) : null;
    }

    private void setPacingChoices(List<ModeSpec> choices, ModeSpec active, ModeSpec draft) {
        pacingChoices = choices;
        pacingActive = DisplayOptions.pickerMode(choices, active, null);
        ModeSpec preferred = DisplayOptions.pickerMode(choices, active, draft);
        pacingSizes = choices.stream().map(DisplayPanel::dimensions).distinct()
                .collect(java.util.stream.Collectors.toList());
        int size = preferred == null ? 0 : pacingSizes.indexOf(dimensions(preferred));
        syncing = true;
        data(pacingSize, pacingSizes.stream().map(m -> m.width() + " × " + m.height())
                .collect(java.util.stream.Collectors.toList()), size);
        syncing = false;
        updatePacingRates(preferred);
    }

    private void updatePacingRates() {
        updatePacingRates(selectedPacing());
    }

    private void updatePacingRates(ModeSpec preferred) {
        int size = pacingSize.getSelectedItemPosition();
        pacingRates = size >= 0 && size < pacingSizes.size() ? pacingChoices.stream()
                .filter(mode -> dimensions(mode).equals(pacingSizes.get(size)))
                .collect(java.util.stream.Collectors.toList()) : new ArrayList<>();
        int index = pacingRates.indexOf(preferred);
        if (index < 0) index = pacingRates.indexOf(pacingActive);
        syncing = true;
        data(pacingRate, pacingRates.stream().map(mode -> RefreshRateMonitor.hz(mode.hz()) + " Hz")
                .collect(java.util.stream.Collectors.toList()), index);
        syncing = false;
        setPacingEnabled(app.shizuku.snapshot());
    }

    private void setPacingEnabled(Bundle state) {
        boolean ready = !pacingBusy && !signalBusy && !windowChanging(state);
        boolean idle = ready && pacingKey != null;
        pacingSize.setEnabled(idle && pacingSizes.size() > 1);
        pacingRate.setEnabled(idle && pacingRates.size() > 1);
        pacingApply.setEnabled(idle && selectedPacing() != null);
        phoneDefault.setEnabled(ready && app.shizuku.connected());
    }

    private void readPacing(PacingKey key) {
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        pacingKey = key;
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        pacingStatus.setText(host.getString(R.string.display_reading_modes));
        app.shizuku.submit(api -> api.appPacing(target, null, false, ""), result -> {
            pacingBusy = false;
            if (host.isDestroyed() || !visible) {
                if (key.equals(pacingKey)) pacingKey = null;
                return;
            }
            Bundle state = app.shizuku.snapshot();
            if (!key.equals(pacingKey) || selected == null || !key.equals(pacingKey(state))) {
                renderPacing(state);
                return;
            }
            pacingStatus.setText(result.getString("message", ""));
            var values = result.getStringArrayList("choices");
            List<ModeSpec> choices = values == null ? List.of() : values.stream().map(ModeSpec::parse)
                    .collect(java.util.stream.Collectors.toList());
            ModeSpec draft = key.equals(draftKey) ? draftMode : null;
            draftMode = null;
            draftKey = null;
            setPacingChoices(choices, ModeSpec.parse(result.getString("activeTiming")), draft);
        });
    }

    private void requestPacing(String timing) {
        if (pacingBusy || selected == null) return;
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        pacingStatus.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        String screen = screenKey();
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        if (!timing.isEmpty()) {
            pacingStatus.setText(target.startsWith("phone:") ? host.getString(R.string.display_applying_phone)
                    : host.getString(R.string.display_reconnecting));
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        String savedPhone = app.profiles.savedPhoneTiming(app.shizuku.snapshot());
        app.shizuku.submit(api -> api.appPacing(target, timing, false, savedPhone), result -> {
            boolean ok = result.getBoolean("ok");
            if (timing.isEmpty() && ok) app.profiles.forgetPhoneMode(target);
            pacingBusy = false;
            app.diagnostics.log(result.getString("message"));
            if (ok) {
                pacingKey = null;
                draftMode = null;
                draftKey = null;
            }
            if (visible && !host.isDestroyed() && screen.equals(screenKey())) {
                pacingStatus.setText(result.getString("message", ""));
                setPacingEnabled(app.shizuku.snapshot());
            }
            app.shizuku.refresh();
        });
    }

    private void completed(Bundle result) {
        if (host.isDestroyed() || !visible) return;
        String message = result.getString("message", "");
        status.setText(message);
        if (!message.isEmpty()) Toast.makeText(host, message, Toast.LENGTH_LONG).show();
    }

    private void renderConfirmation() {
        handler.removeCallbacks(updateConfirmation);
        var trial = module.trial();
        long now = SystemClock.elapsedRealtime();
        long left = trial == null ? 0 : trial.deadline() - now;
        if (left <= 0) {
            confirmationToken = null;
            confirmation.setVisibility(View.GONE);
            return;
        }
        confirmationToken = trial.token();
        confirmation.setVisibility(View.VISIBLE);
        keepMode.setEnabled(trial.canAnswer(now));
        cancelMode.setEnabled(trial.canAnswer(now));
        String mode = trial.answering() ? host.getString(R.string.display_confirming)
                : trial.verified() ? trial.mode() : host.getString(R.string.display_keep_hint);
        confirmationTime.setText(host.getString(R.string.display_revert_countdown, mode, (left + 999) / 1000));
        if (visible) handler.postDelayed(updateConfirmation, Math.min(left, 250));
    }

    private void finishMode(boolean keep) {
        if (confirmationToken == null) return;
        module.finishTrial(confirmationToken, keep, result -> {
            if (visible && !host.isDestroyed()) pacingStatus.setText(result.getString("message", ""));
        });
    }

    @Override public void onDisplayAdded(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayRemoved(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayChanged(int id) { app.shizuku.refresh(); render(); }
}
