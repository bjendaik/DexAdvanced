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
import android.util.DisplayMetrics;
import android.view.ContextThemeWrapper;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.content.res.ColorStateList;
import com.dexadvanced.notifications.HoverTooltips;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.slider.Slider;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class DisplayPanel implements DisplayManager.DisplayListener {
    private static final String DEX_WEB_DISPLAY = "dexweb:virtual";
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
    private TextView connection, externalHz, externalInfo, status, signalHz, hardwareInfo;
    private TextView targetRateInfo, appliedRateInfo, adaptiveStateInfo;
    private TextView highRefreshInfo, backendInfo, capabilityInfo, pacingSourceInfo;
    private FrameProbe frameProbe;
    private double localFps = Double.NaN;
    private long localFpsAt;
    private int measuringId = -1;
    private final Runnable readFrameRate = this::renderMeasuredRate;
    private Spinner displays;
    private LinearLayout physicalOptions, virtualOptions, internalDexOptions;
    private LinearLayout modeSelectorBox, refreshCell, adaptiveInfoBox, customBox, customFallbackBox;
    private MaterialButton modeStandardBtn, modeHighBtn, modeAdaptiveBtn, modeCustomBtn;
    private TextView adaptiveDetailText, customSummaryText, customFallbackText;
    private Slider customSlider;
    private EditText customInput;
    private MaterialButton customNearestBtn, customPhysicalBtn;
    private int panelAccent, panelOnAccent, panelSurface;
    private RefreshMode selectedUiMode = RefreshMode.STANDARD;
    private String uiModeScreenKey = "";
    private int customDraftHz = 120;
    private int customNearestHzCandidate;
    private String customPhysicalCandidateSpec = "";
    private ScaleFields internalDexFields;
    private String virtualDisplayName;
    private BooleanSupplier virtualDisplayActive;
    private BiPredicate<Integer, String> matchesInternalDex;
    private boolean virtualSelected;
    private List<Bundle> available = new ArrayList<>();
    private MaterialButton samsungRefresh;
    private Spinner pacingSize, pacingRate;
    private MaterialButton pacingApply;
    private MaterialSwitch autoApply, dexScreenOff;
    private BooleanSupplier dexScreenOffChecked;
    private Consumer<Boolean> dexScreenOffChanged;
    private TextView pacingStatus, phonePacingWarning;
    private LinearLayout confirmation;
    private TextView confirmationTime;
    private MaterialButton cancelMode, keepMode;
    private LinearLayout phoneSizeBox, scaleTopRow, bottomRightCell;
    private Spinner scaleSize, scaleRatio, scaleDensity;
    private TextView phoneRatioValue, phoneDensityValue, densityLabel;
    private MaterialButton scaleReset;
    private List<DexScaleController.AspectRatio> scaleRatioOptions = new ArrayList<>();
    private List<DexScaleController.SizeOption> scaleSizeOptions = new ArrayList<>();
    private List<DexScaleController.DensityOption> scaleDensityOptions = new ArrayList<>();
    private String scaleFingerprint = "";
    private int lastScaleRatioPos = -1;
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
                             String composerTiming, String samsungTarget, String confirmed,
                             int pacingRate, String phoneTiming, boolean legacyPacing,
                             boolean externalHighRefresh, String pacingOwnership) {}

    public DisplayPanel(Activity host) {
        this.host = host;
        this.app = DexApplication.from(host);
        this.module = app.display;
    }

    public void setHostStarted(boolean started) {
        hostStarted = started;
        updateVisibility();
    }

    public void setDexScreenOffControl(BooleanSupplier isChecked, Consumer<Boolean> onChanged) {
        this.dexScreenOffChecked = isChecked;
        this.dexScreenOffChanged = onChanged;
        if (dexScreenOff != null) {
            dexScreenOff.setVisibility(onChanged == null ? View.GONE : View.VISIBLE);
        }
        refreshDexScreenOff();
    }

    public void refreshDexScreenOff() {
        if (dexScreenOff == null || dexScreenOffChecked == null) return;
        boolean want = dexScreenOffChecked.getAsBoolean();
        if (dexScreenOff.isChecked() != want) {
            boolean wasSyncing = syncing;
            syncing = true;
            dexScreenOff.setChecked(want);
            syncing = wasSyncing;
        }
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

    public View createView(Context context, boolean dark, int accent, int onAccent, int surface, int pageIcon,
                           String virtualName, BooleanSupplier isVirtualActive,
                           BiPredicate<Integer, String> matchesInternalDex, Consumer<com.dexadvanced.bridge.VirtualDisplayControls> virtualSettings) {
        hide();
        virtualDisplayName = virtualSettings == null ? null : virtualName;
        virtualDisplayActive = isVirtualActive;
        this.matchesInternalDex = matchesInternalDex;
        virtualSelected = false;
        panelAccent = accent;
        panelOnAccent = onAccent;
        panelSurface = surface;
        Configuration configuration = new Configuration(context.getResources().getConfiguration());
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        panelContext = new ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.Theme_Dex);
        fingerprint = "";
        scaleFingerprint = "";
        scaleRatioOptions = new ArrayList<>();
        scaleSizeOptions = new ArrayList<>();
        scaleDensityOptions = new ArrayList<>();
        lastScaleRatioPos = -1;
        pacingKey = null;
        pacingScreen = "";
        pacingChoices = new ArrayList<>();
        pacingSizes = new ArrayList<>();
        pacingRates = new ArrayList<>();
        pacingActive = null;
        pacingBusy = false;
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
        Ui.heading(card, host.getString(R.string.display_device), 20).setId(R.id.display_tour_info);
        displays = spinner(card, host.getString(R.string.display_choose), this::selectDisplay);
        HoverTooltips.bind(displays, host.getString(R.string.tip_display_choose));
        Ui.text(card, host.getString(R.string.display_measured_pacing), 13);
        externalHz = Ui.heading(card, "— fps", 34);
        HoverTooltips.bind(externalHz, host.getString(R.string.tip_display_fps));
        frameProbe = new FrameProbe(panelContext, fps -> {
            localFps = fps;
            localFpsAt = android.os.SystemClock.elapsedRealtime();
        });
        card.addView(frameProbe, new LinearLayout.LayoutParams(Ui.dp(panelContext, 4), Ui.dp(panelContext, 4)));
        signalHz = Ui.text(card, host.getString(R.string.display_signal_missing), 14);
        HoverTooltips.bind(signalHz, host.getString(R.string.tip_display_signal));
        targetRateInfo = Ui.text(card, "", 14);
        targetRateInfo.setVisibility(View.GONE);
        appliedRateInfo = Ui.text(card, "", 14);
        appliedRateInfo.setVisibility(View.GONE);
        adaptiveStateInfo = Ui.text(card, "", 14);
        adaptiveStateInfo.setVisibility(View.GONE);
        externalInfo = Ui.text(card, "", 14);
        HoverTooltips.bind(externalInfo, host.getString(R.string.tip_display_info));
        highRefreshInfo = Ui.text(card, "", 14);
        highRefreshInfo.setVisibility(View.GONE);
        backendInfo = Ui.text(card, "", 14);
        backendInfo.setVisibility(View.GONE);
        HoverTooltips.bind(backendInfo, host.getString(R.string.tip_display_backend));
        capabilityInfo = Ui.text(card, "", 14);
        capabilityInfo.setVisibility(View.GONE);
        pacingSourceInfo = Ui.text(card, "", 14);
        pacingSourceInfo.setVisibility(View.GONE);
        hardwareInfo = Ui.text(card, "", 14);
        HoverTooltips.bind(hardwareInfo, host.getString(R.string.tip_display_hardware));

        LinearLayout pacingCard = Ui.card(columns.right, surface);
        Ui.heading(pacingCard, host.getString(R.string.display_app_pacing), 20);
        samsungRefresh = Ui.button(pacingCard, host.getString(R.string.display_high_refresh_on), accent, this::samsungHighRefresh);
        samsungRefresh.setVisibility(View.GONE);
        HoverTooltips.bind(samsungRefresh, host.getString(R.string.tip_display_high_refresh_btn));
        modeSelectorBox = buildModeSelector(pacingCard, accent);
        status = Ui.text(pacingCard, "", 14);
        Ui.space(pacingCard, 12);
        virtualOptions = Ui.column(panelContext);
        pacingCard.addView(virtualOptions);
        physicalOptions = Ui.column(panelContext);
        pacingCard.addView(physicalOptions);
        if (virtualSettings != null) {
            ScaleFields fields = scaleFields(virtualOptions, accent, () -> {}, () -> {}, () -> {}, () -> {}, () -> {});
            TextView feedback = Ui.text(virtualOptions, "", 14);
            virtualSettings.accept(new com.dexadvanced.bridge.VirtualDisplayControls() {
                @Override public Spinner ratio() { return fields.ratio(); }
                @Override public Spinner resolution() { return fields.resolution(); }
                @Override public Spinner density() { return fields.density(); }
                @Override public Spinner refreshRate() { return fields.refreshRate(); }
                @Override public Button apply() { return fields.apply(); }
                @Override public Button reset() { return fields.reset(); }
                @Override public TextView frameRate() { return externalHz; }
                @Override public TextView targetRate() { return signalHz; }
                @Override public TextView currentMode() { return externalInfo; }
                @Override public TextView feedback() { return feedback; }
                @Override public Runnable refreshDisplays() { return DisplayPanel.this::render; }
            });
        }
        internalDexOptions = Ui.column(panelContext);
        internalDexOptions.setVisibility(View.GONE);
        internalDexFields = scaleFields(internalDexOptions, accent, () -> {}, () -> {}, () -> {}, () -> {}, () -> {});
        internalDexFields.resolution().setEnabled(false);
        internalDexFields.ratio().setEnabled(false);
        internalDexFields.refreshRate().setEnabled(false);
        internalDexFields.density().setEnabled(false);
        internalDexFields.apply().setEnabled(false);
        internalDexFields.reset().setEnabled(false);
        pacingCard.addView(internalDexOptions);
        card = physicalOptions;
        phoneSizeBox = twoColRow();
        phoneSizeBox.setVisibility(View.GONE);
        pacingSize = spinner(twoColCell(phoneSizeBox, true), host.getString(R.string.display_resolution),
                this::updatePacingRates);
        HoverTooltips.bind(pacingSize, host.getString(R.string.tip_display_phone_resolution));
        LinearLayout phoneRatioCell = twoColCell(phoneSizeBox, false);
        TextView ratioLabel = Ui.text(phoneRatioCell,
                host.getString(R.string.display_readonly_field, host.getString(R.string.display_scale_ratio)), 13);
        phoneRatioValue = readOnlyValue(phoneRatioCell);
        ratioLabel.setLabelFor(phoneRatioValue.getId());
        card.addView(phoneSizeBox);

        ScaleFields fields = scaleFields(card, accent, this::onScaleSizeChanged, this::onScaleRatioChanged,
                () -> setPacingEnabled(app.shizuku.snapshot()), this::applyCombined, this::restoreDisplayDefaults);
        scaleTopRow = fields.topRow();
        scaleTopRow.setVisibility(View.GONE);
        refreshCell = fields.refreshCell();
        bottomRightCell = fields.densityCell();
        scaleSize = fields.resolution();
        scaleRatio = fields.ratio();
        pacingRate = fields.refreshRate();
        scaleDensity = fields.density();
        densityLabel = fields.densityLabel();
        phoneDensityValue = readOnlyValue(bottomRightCell);
        pacingApply = fields.apply();
        scaleReset = fields.reset();
        buildAdaptiveAndCustomBoxes(card, accent);
        HoverTooltips.bind(scaleSize, host.getString(R.string.tip_display_scale_size));
        HoverTooltips.bind(scaleRatio, host.getString(R.string.tip_display_scale_ratio));
        HoverTooltips.bind(pacingRate, host.getString(R.string.tip_display_pacing_rate));
        HoverTooltips.bind(scaleDensity, host.getString(R.string.tip_display_scale_density));
        HoverTooltips.bind(pacingApply, () -> host.getString(phoneSelected()
                ? R.string.tip_display_phone_modes_apply : R.string.tip_display_apply));
        HoverTooltips.bind(scaleReset, () -> host.getString(phoneSelected()
                ? R.string.tip_display_phone_default : R.string.tip_display_scale_reset));

        confirmation = Ui.column(panelContext);
        confirmation.setVisibility(View.GONE);
        pacingCard.addView(confirmation);
        confirmationTime = Ui.text(confirmation, "", 14);
        LinearLayout answers = new LinearLayout(panelContext);
        confirmation.addView(answers);
        cancelMode = Ui.button(answers, host.getString(R.string.display_cancel), accent, () -> finishMode(false));
        keepMode = Ui.button(answers, host.getString(R.string.display_keep), accent, () -> finishMode(true));
        cancelMode.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        keepMode.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        card = Ui.column(panelContext);
        pacingCard.addView(card);
        pacingStatus = Ui.text(card, host.getString(R.string.display_no_pacing), 14);
        autoApply = Ui.toggle(card, host.getString(R.string.display_auto_apply), module.autoApply(), enabled -> {
            if (enabled != module.autoApply()) module.setAutoApply(enabled);
        });
        HoverTooltips.bind(autoApply, host.getString(R.string.tip_display_auto_apply));
        boolean initDexOff = dexScreenOffChecked != null && dexScreenOffChecked.getAsBoolean();
        dexScreenOff = Ui.toggle(card, host.getString(R.string.display_dex_screen_off), initDexOff, enabled -> {
            if (!syncing && dexScreenOffChanged != null) {
                boolean current = dexScreenOffChecked != null && dexScreenOffChecked.getAsBoolean();
                if (enabled != current) {
                    dexScreenOffChanged.accept(enabled);
                    Bundle currentSnapshot = app.shizuku.snapshot();
                    if (enabled && usesPhonePanelPacing(currentSnapshot)) {
                        Toast.makeText(host, host.getString(R.string.display_phone_off_pacing_warning), Toast.LENGTH_LONG).show();
                    }
                    updatePhonePacingWarning(currentSnapshot);
                }
            }
        });
        dexScreenOff.setVisibility(dexScreenOffChanged == null ? View.GONE : View.VISIBLE);
        HoverTooltips.bind(dexScreenOff, host.getString(R.string.tip_display_dex_screen_off));
        phonePacingWarning = Ui.text(card, "", 13);
        phonePacingWarning.setTextColor(Color.parseColor("#E65100"));
        phonePacingWarning.setVisibility(View.GONE);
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

    public record VirtualControls(TextView frameRate, TextView targetRate, TextView currentMode,
                                  Spinner resolution, Spinner ratio, Spinner refreshRate, Spinner density,
                                  Button apply, Button reset, TextView feedback, Runnable refreshDisplays) {}

    private record ScaleFields(LinearLayout topRow, LinearLayout refreshCell, LinearLayout densityCell, TextView densityLabel,
                               Spinner resolution, Spinner ratio, Spinner refreshRate, Spinner density,
                               MaterialButton apply, MaterialButton reset) {}

    private ScaleFields scaleFields(LinearLayout card, int accent, Runnable changeResolution, Runnable changeRatio,
                                    Runnable changeRate, Runnable apply, Runnable reset) {
        LinearLayout top = twoColRow();
        Spinner resolution = spinner(twoColCell(top, true), host.getString(R.string.display_scale_size), changeResolution);
        Spinner ratio = spinner(twoColCell(top, false), host.getString(R.string.display_scale_ratio), changeRatio);
        card.addView(top);

        LinearLayout bottom = twoColRow();
        LinearLayout refreshCell = twoColCell(bottom, true);
        LinearLayout densityCell = twoColCell(bottom, false);
        Spinner refresh = spinner(refreshCell, host.getString(R.string.display_refresh_rate), changeRate);
        TextView densityLabel = Ui.text(densityCell, host.getString(R.string.display_scale_density), 13);
        Spinner density = spinner(densityCell, densityLabel, () -> {});
        card.addView(bottom);

        var buttons = new LinearLayout(panelContext);
        var applyButton = Ui.button(buttons, host.getString(R.string.display_apply), accent, apply);
        var resetButton = Ui.button(buttons, host.getString(R.string.display_scale_reset), accent, reset);
        applyButton.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        resetButton.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(buttons);
        return new ScaleFields(top, refreshCell, densityCell, densityLabel, resolution, ratio, refresh, density, applyButton, resetButton);
    }

    private LinearLayout twoColRow() {
        LinearLayout row = new LinearLayout(panelContext);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private LinearLayout twoColCell(LinearLayout row, boolean start) {
        LinearLayout col = Ui.column(panelContext);
        var lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (start) lp.setMarginEnd(Ui.dp(panelContext, 6));
        else lp.setMarginStart(Ui.dp(panelContext, 6));
        row.addView(col, lp);
        return col;
    }

    private Spinner spinner(LinearLayout card, String label, Runnable change) {
        return spinner(card, Ui.text(card, label, 13), change);
    }

    private Spinner spinner(LinearLayout card, TextView field, Runnable change) {
        Spinner spinner = new Spinner(panelContext, Spinner.MODE_DROPDOWN);
        spinner.setId(View.generateViewId());
        field.setLabelFor(spinner.getId());
        spinner.setMinimumHeight(Ui.dp(panelContext, 46));
        card.addView(spinner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> a, View v, int i, long id) { if (!syncing) change.run(); }
            @Override public void onNothingSelected(AdapterView<?> a) {}
        });
        return spinner;
    }

    private TextView readOnlyValue(LinearLayout cell) {
        TextView value = Ui.text(cell, "—", 16);
        value.setId(View.generateViewId());
        value.setMinHeight(Ui.dp(panelContext, 46));
        value.setGravity(Gravity.CENTER_VERTICAL);
        return value;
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
        refreshDexScreenOff();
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
        if (virtualDisplayName != null && virtualDisplayActive.getAsBoolean()) {
            Bundle virtual = new Bundle();
            virtual.putString("identity", DEX_WEB_DISPLAY);
            virtual.putString("name", virtualDisplayName);
            available.add(virtual);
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
        showDisplay(available.isEmpty() ? null : available.get(index));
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
        String message = ServiceMessageLocalizer.localize(host, state.getString("message", ""));
        String samsungMode = state.getString("samsungMode", "");
        if (!samsungMode.isEmpty()) message += (host.getString(R.string.display_samsung_mode) + " ") + samsungMode;
        status.setText(message);
        renderConfirmation();
    }

    private void selectDisplay() {
        int i = displays.getSelectedItemPosition();
        Bundle next = i >= 0 && i < available.size() ? available.get(i) : null;
        if (isVirtualDisplay(next) ? virtualSelected : !virtualSelected && selected == next) return;
        if (next != null) displayPreference = displayIdentity(next);
        showDisplay(next);
        renderExternal();
    }

    private void showDisplay(Bundle choice) {
        boolean virtual = isVirtualDisplay(choice);
        if (virtual != virtualSelected) {
            HoverTooltips.bind(externalHz, host.getString(virtual ? R.string.tip_display_virtual_fps : R.string.tip_display_fps));
            HoverTooltips.bind(signalHz, host.getString(virtual ? R.string.tip_display_virtual_signal : R.string.tip_display_signal));
            HoverTooltips.bind(externalInfo, host.getString(virtual ? R.string.tip_display_virtual_info : R.string.tip_display_info));
            if (virtual) {
                externalHz.setText("— fps");
                signalHz.setText("");
                externalInfo.setText("");
            }
        }
        virtualSelected = virtual;
        selected = virtualSelected ? null : choice;
        boolean internal = internalDexSelected();
        physicalOptions.setVisibility(virtualSelected || internal ? View.GONE : View.VISIBLE);
        virtualOptions.setVisibility(virtualSelected ? View.VISIBLE : View.GONE);
        internalDexOptions.setVisibility(internal ? View.VISIBLE : View.GONE);
    }

    private static boolean isVirtualDisplay(Bundle screen) {
        return screen != null && DEX_WEB_DISPLAY.equals(screen.getString("identity"));
    }

    private static String displayIdentity(Bundle screen) {
        String identity = screen.getString("identity", "");
        return identity.isEmpty() ? "#" + screen.getInt("id") : identity;
    }

    private String screenKey() { return selected == null ? "" : selected.getInt("id") + ":" + selected.getString("identity", ""); }

    private void renderExternal() {
        var state = app.shizuku.snapshot();
        if (selected == null && !virtualSelected) {
            signalHz.setText(host.getString(R.string.display_signal_missing));
            externalInfo.setText(host.getString(R.string.display_external_missing));
        } else if (selected != null) {
            String androidHz = RefreshRateMonitor.hz(selected.getFloat("reported")) + " Hz";
            ModeSpec composer = ModeSpec.parse(selected.getString("composerTiming", ""));
            signalHz.setText((host.getString(R.string.display_signal_prefix) + " ") + (composer == null
                    ? androidHz : RefreshRateMonitor.hz(composer.hz()) + " Hz"));
            var active = RefreshRateMonitor.active(selected);
            double max = active == null ? 0 : Arrays.stream(RefreshRateMonitor.modes(selected))
                    .filter(m -> m.getPhysicalWidth() == active.getPhysicalWidth() && m.getPhysicalHeight() == active.getPhysicalHeight())
                    .mapToDouble(Display.Mode::getRefreshRate).max().orElse(active.getRefreshRate());
            boolean wireless = selected.getInt("type") == DisplayDetectionManager.WIFI;
            float phoneHz = state.getFloat("phoneReportedHz", Float.NaN);
            if (!Float.isFinite(phoneHz)) {
                phoneHz = RefreshRateMonitor.reported(RefreshRateMonitor.display(host, Display.DEFAULT_DISPLAY));
            }
            externalInfo.setText(localizedTransport(selected) + "\n"
                    + (wireless ? (host.getString(R.string.display_virtual_mode) + " ") : (host.getString(R.string.display_physical_mode) + " ")) + RefreshRateMonitor.resolution(RefreshRateMonitor.active(selected))
                    + host.getString(R.string.display_logical_prefix) + selected.getInt("width") + " × " + selected.getInt("height")
                    + (host.getString(R.string.display_max_at_resolution) + " ") + RefreshRateMonitor.hz((float) max) + " Hz"
                    + (wireless ? host.getString(R.string.display_wireless_limit) : composer == null ? host.getString(R.string.display_android_source)
                            : "\nQualcomm · " + composer.width() + " × " + composer.height()
                                    + (host.getString(R.string.display_android_reported) + " ") + androidHz)
                    + (Float.isFinite(phoneHz) ? host.getString(R.string.display_phone_rate_prefix) + RefreshRateMonitor.hz(phoneHz) + " Hz" : ""));
        }
        if (selected != null || virtualSelected) {
            String capabilityText = state.getString("capability", "");
            String sourceName = localizedPacingSource(state.getString("pacingSource", ""),
                    state.getString("pacingOwnership", "NONE"));
            bindRateTelemetry(state);
            bindInfoRow(highRefreshInfo, host.getString(R.string.display_high_refresh_prefix), localizedHighRefreshSummary(state),
                    tooltipForHighRefresh(state));
            bindInfoRow(backendInfo, host.getString(R.string.display_high_refresh_backend_prefix), localizedHighRefreshBackend(state),
                    host.getString(R.string.tip_display_backend));
            bindInfoRow(capabilityInfo, host.getString(R.string.display_capability_prefix), capabilityText,
                    tooltipForCapability(state, capabilityText));
            bindInfoRow(pacingSourceInfo, host.getString(R.string.display_pacing_source_prefix), sourceName,
                    tooltipForPacingSource(state));
        } else {
            targetRateInfo.setVisibility(View.GONE);
            appliedRateInfo.setVisibility(View.GONE);
            adaptiveStateInfo.setVisibility(View.GONE);
            highRefreshInfo.setVisibility(View.GONE);
            backendInfo.setVisibility(View.GONE);
            capabilityInfo.setVisibility(View.GONE);
            pacingSourceInfo.setVisibility(View.GONE);
        }
        boolean activeHighRefresh = state.getBoolean("highRefreshActive")
                || "ON".equals(state.getString("highRefreshSystemState"))
                || state.getBoolean("samsungSession");
        boolean externalOwned = "EXTERNAL".equals(state.getString("highRefreshOwnership"));
        boolean legacyButton = !state.getBoolean("samsungApiSupported")
                && !"SAMSUNG_BINDER".equals(state.getString("highRefreshBackend"))
                && !"LEGACY_PROVIDER".equals(state.getString("highRefreshBackend"));
        samsungRefresh.setText(activeHighRefresh && externalOwned
                ? host.getString(R.string.display_high_refresh_off_external)
                : legacyButton
                        ? host.getString(activeHighRefresh ? R.string.display_high_refresh_legacy_off : R.string.display_high_refresh_legacy_on)
                        : host.getString(activeHighRefresh ? R.string.display_high_refresh_off : R.string.display_high_refresh_on));
        samsungRefresh.setEnabled(module.canToggle(selected));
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
        hardwareInfo.setText(localizedHardwareInfo(state));
        renderPacing(state);
    }

    private void renderMeasuredRate() {
        handler.removeCallbacks(readFrameRate);
        if (virtualSelected) return;
        int target = selected == null ? -1 : selected.getInt("id");
        long now = android.os.SystemClock.elapsedRealtime();
        double fps = target >= 0 && target == measuringId && now - localFpsAt < 1800
                ? localFps : Double.NaN;
        externalHz.setText(Double.isFinite(fps) ? RefreshRateMonitor.hz((float) fps) + " fps" : "— fps");
        if (visible) handler.postDelayed(readFrameRate, 400);
    }

    private void samsungHighRefresh() {
        Bundle state = app.shizuku.snapshot();
        boolean activeHighRefresh = state.getBoolean("highRefreshActive")
                || "ON".equals(state.getString("highRefreshSystemState"))
                || state.getBoolean("samsungSession");
        boolean externalOwned = "EXTERNAL".equals(state.getString("highRefreshOwnership"));
        if (activeHighRefresh && externalOwned) {
            String backendName = localizedBackendName(state.getString("highRefreshBackend", "UNKNOWN"));
            if ("READ_ONLY".equals(state.getString("highRefreshCapability"))) {
                new MaterialAlertDialogBuilder(panelContext)
                        .setTitle(R.string.display_high_refresh_external_confirm_title)
                        .setMessage(host.getString(R.string.display_high_refresh_readonly_notice, backendName))
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
                return;
            }
            new MaterialAlertDialogBuilder(panelContext)
                    .setTitle(R.string.display_high_refresh_external_confirm_title)
                    .setMessage(host.getString(R.string.display_high_refresh_external_confirm_body, backendName))
                    .setNegativeButton(R.string.display_cancel, null)
                    .setPositiveButton(R.string.display_high_refresh_external_confirm_action,
                            (dialog, which) -> module.toggleHighRefresh(host, selected, this::completed))
                    .show();
            return;
        }
        module.toggleHighRefresh(host, selected, this::completed);
    }

    private void renderPacing(Bundle state) {
        pacingStatus.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        if (internalDexSelected()) {
            pacingScreen = "";
            pacingKey = null;
            if (modeSelectorBox != null) modeSelectorBox.setVisibility(View.GONE);
            pacingStatus.setText(R.string.display_internal_dex_readonly);
            renderInternalDexInfo();
            updatePhonePacingWarning(state);
            return;
        }
        String screen = screenKey();
        if (!screen.equals(pacingScreen)) {
            pacingScreen = screen;
            pacingKey = null;
            setPacingChoices(List.of(), null, null);
        }
        boolean phone = phoneSelected();
        phoneSizeBox.setVisibility(phone ? View.VISIBLE : View.GONE);
        if (modeSelectorBox != null) {
            boolean showModes = selected != null && !phone && !virtualSelected
                    && selected.getInt("type") == DisplayDetectionManager.EXTERNAL;
            modeSelectorBox.setVisibility(showModes ? View.VISIBLE : View.GONE);
            if (showModes) syncSelectedUiMode(state, screen);
        }
        updateModeControlsVisibility(state);
        boolean supported = selected != null && app.shizuku.connected() && state.getBoolean("journal")
                && (phone || selected.getInt("type") == DisplayDetectionManager.EXTERNAL
                && (state.getBoolean("dex")
                || selected.getString("identity", "").equals(state.getString("samsungTarget", ""))
                || state.getBoolean("highRefreshExternal")
                || state.getBoolean("highRefreshActive")
                || state.getBoolean("legacyPacingSupported")));
        if (!supported) {
            pacingKey = null;
            if (!pacingChoices.isEmpty() || pacingRate.getAdapter() == null) {
                setPacingChoices(List.of(), null, null);
            }
            setPacingEnabled(state);
            if (selected != null && selected.getInt("type") == DisplayDetectionManager.WIFI) {
                pacingStatus.setText(host.getString(R.string.display_miracast_limited));
            } else {
                pacingStatus.setText(host.getString(phone ? R.string.display_no_pacing : R.string.display_wired_required));
            }
        } else if (windowChanging(state)) {
            pacingKey = null;
            setPacingEnabled(state);
        } else {
            PacingKey key = pacingKey(state);
            if (visible && !pacingBusy && !key.equals(pacingKey)) readPacing(key);
            else setPacingEnabled(state);
        }
        updatePhonePacingWarning(state);
        renderDexScale(state);
    }

    private String localizedPacingSource(String wireSource, String pacingOwnership) {
        boolean external = "EXTERNAL".equals(pacingOwnership);
        String base;
        if (DisplayCapability.PacingSource.EXTERNAL_MONITOR.name().equals(wireSource)) {
            base = host.getString(R.string.display_source_external);
        } else if (DisplayCapability.PacingSource.PHONE_PANEL.name().equals(wireSource)) {
            base = host.getString(R.string.display_source_phone);
        } else if (external) {
            return host.getString(R.string.display_source_another_app);
        } else if (DisplayCapability.PacingSource.NONE.name().equals(wireSource)) {
            return host.getString(R.string.display_source_none);
        } else {
            return "";
        }
        return external ? base + host.getString(R.string.display_source_another_app_suffix) : base;
    }

    private String localizedTransport(Bundle screen) {
        String key = screen.getString("transportKey", "");
        return switch (key) {
            case "HDMI" -> host.getString(R.string.display_transport_hdmi);
            case "DP" -> host.getString(R.string.display_transport_dp);
            case "USBC" -> host.getString(R.string.display_transport_usbc);
            case "WIRED_DIRECT" -> host.getString(R.string.display_transport_wired_direct);
            case "WIRED_TRANSITIVE" -> host.getString(R.string.display_transport_wired_transitive);
            case "WIRED" -> host.getString(R.string.display_transport_wired);
            case "INTERNAL" -> host.getString(R.string.display_transport_internal);
            case "WIFI" -> host.getString(R.string.display_transport_wifi);
            case "VIRTUAL" -> host.getString(R.string.display_transport_virtual);
            case "UNKNOWN" -> host.getString(R.string.display_transport_unknown);
            default -> screen.getString("transport", host.getString(R.string.display_transport_unknown));
        };
    }

    private String localizedHardwareInfo(Bundle state) {
        String soc = state.getString("cpuSoc", "");
        int cores = state.getInt("cpuCores", 0);
        long cpuMhz = state.getLong("cpuMhz", 0);
        String cpuText;
        if (!soc.isEmpty() && cores > 0) {
            cpuText = host.getString(R.string.display_cpu_cores, soc, cores)
                    + (cpuMhz > 0 ? " · " + cpuMhz + " MHz" : "");
        } else {
            cpuText = state.getString("cpu", "—");
        }
        String gpuModel = state.getString("gpuModel", "");
        long gpuMhz = state.getLong("gpuMhz", 0);
        String gpuText;
        if (state.containsKey("gpuModel")) {
            gpuText = (gpuModel.isEmpty() ? host.getString(R.string.display_gpu_unknown) : gpuModel)
                    + (gpuMhz > 0 ? " · " + gpuMhz + " MHz" : "");
        } else {
            gpuText = state.getString("gpu", "—");
        }
        return "CPU · " + cpuText + "\nGPU · " + gpuText;
    }

    private static void bindInfoRow(TextView view, String prefix, String value, String tooltip) {
        if (view == null) return;
        if (value == null || value.isEmpty()) {
            view.setVisibility(View.GONE);
            return;
        }
        String cleanPrefix = prefix.startsWith("\n") ? prefix.substring(1) : prefix;
        view.setVisibility(View.VISIBLE);
        view.setText(cleanPrefix + value);
        HoverTooltips.bind(view, tooltip);
    }

    private String tooltipForHighRefresh(Bundle state) {
        String systemState = state.getString("highRefreshSystemState", "UNKNOWN");
        String ownership = state.getString("highRefreshOwnership", "UNKNOWN");
        if ("ON".equals(systemState)) {
            return "EXTERNAL".equals(ownership)
                    ? host.getString(R.string.tip_display_hr_active_external)
                    : host.getString(R.string.tip_display_hr_active_managed);
        }
        if ("OFF".equals(systemState)) return host.getString(R.string.tip_display_hr_off);
        if ("SUPPORTED".equals(state.getString("highRefreshCapability"))) {
            return host.getString(R.string.tip_display_hr_ready);
        }
        return host.getString(R.string.tip_display_hr_unknown);
    }

    private String tooltipForCapability(Bundle state, String capabilityText) {
        if ("FULL".equals(capabilityText)) return host.getString(R.string.tip_display_cap_full);
        if ("PARTIAL".equals(capabilityText)) return host.getString(R.string.tip_display_cap_partial);
        if ("LIMITED".equals(capabilityText)) return host.getString(R.string.tip_display_cap_limited);
        if ("CONFLICT".equals(state.getString("sfOwnership"))) {
            String forced = state.getString("pacingForcedId", "");
            return host.getString(R.string.tip_display_cap_conflict, forced.isEmpty() ? "—" : forced);
        }
        return host.getString(R.string.tip_display_cap_unsupported);
    }

    private String tooltipForPacingSource(Bundle state) {
        if ("EXTERNAL".equals(state.getString("pacingOwnership"))) {
            String forced = state.getString("pacingForcedId", "");
            return host.getString(R.string.tip_display_source_foreign, forced.isEmpty() ? "—" : forced);
        }
        String source = state.getString("pacingSource", "NONE");
        if (DisplayCapability.PacingSource.EXTERNAL_MONITOR.name().equals(source)) {
            return host.getString(R.string.tip_display_source_external);
        }
        if (DisplayCapability.PacingSource.PHONE_PANEL.name().equals(source)) {
            return host.getString(R.string.tip_display_source_phone);
        }
        return host.getString(R.string.tip_display_source_none);
    }

    private String localizedHighRefreshSummary(Bundle state) {
        String systemState = state.getString("highRefreshSystemState", "UNKNOWN");
        String ownership = state.getString("highRefreshOwnership", "UNKNOWN");
        String stateText = "ON".equals(systemState)
                ? host.getString(R.string.display_high_refresh_state_on)
                : "OFF".equals(systemState)
                        ? host.getString(R.string.display_high_refresh_state_off)
                        : "SUPPORTED".equals(state.getString("highRefreshCapability"))
                                ? host.getString(R.string.display_high_refresh_state_ready)
                                : host.getString(R.string.display_high_refresh_state_unknown);
        if ("ON".equals(systemState)) {
            if ("EXTERNAL".equals(ownership)) {
                return stateText + " · " + host.getString(R.string.display_high_refresh_owner_external);
            }
            if ("MANAGED".equals(ownership)) {
                return stateText + " · " + host.getString(R.string.display_high_refresh_owner_managed);
            }
        }
        return stateText;
    }

    private String localizedHighRefreshBackend(Bundle state) {
        String backend = state.getString("highRefreshBackend", "UNKNOWN");
        String name = localizedBackendName(backend);
        if ("READ_ONLY".equals(state.getString("highRefreshCapability"))) {
            return name + host.getString(R.string.display_high_refresh_backend_readonly);
        }
        return name;
    }

    private String localizedBackendName(String backend) {
        if ("SAMSUNG_BINDER".equals(backend)) return host.getString(R.string.display_high_refresh_backend_binder);
        if ("LEGACY_PROVIDER".equals(backend)) return host.getString(R.string.display_high_refresh_backend_provider);
        return host.getString(R.string.display_high_refresh_backend_unknown);
    }

    private static boolean usesPhonePanelPacing(Bundle state) {
        if (state == null) return false;
        return DisplayCapability.PacingSource.PHONE_PANEL.name().equals(state.getString("pacingSource", ""))
                || state.getBoolean("legacyPacingSupported");
    }

    private void updatePhonePacingWarning(Bundle state) {
        if (phonePacingWarning == null) return;
        boolean panelPacing = usesPhonePanelPacing(state);
        boolean dropped = state.getBoolean("phonePanelPacingDropped")
                || (panelPacing && state.getBoolean("phonePanelOff"));
        boolean screenOffRequested = dexScreenOff != null && dexScreenOff.isChecked();
        if (dropped) {
            phonePacingWarning.setText(host.getString(R.string.display_phone_off_pacing_dropped));
            phonePacingWarning.setVisibility(View.VISIBLE);
        } else if (panelPacing && screenOffRequested) {
            phonePacingWarning.setText(host.getString(R.string.display_phone_off_pacing_warning));
            phonePacingWarning.setVisibility(View.VISIBLE);
        } else {
            phonePacingWarning.setVisibility(View.GONE);
        }
    }

    private PacingKey pacingKey(Bundle state) {
        ModeSpec androidMode = ModeSpec.of(RefreshRateMonitor.active(selected));
        return new PacingKey(screenKey(), fingerprint,
                selected.getString("pacingTiming", androidMode == null ? "" : androidMode.encode()),
                selected.getString("composerTiming", ""), state.getString("samsungTarget", ""),
                state.getString("confirmed", ""), state.getInt("pacingRate"),
                state.getString("activePhoneTiming", ""), state.getBoolean("legacyPacingSupported"),
                state.getBoolean("highRefreshExternal"), state.getString("pacingOwnership", "NONE"));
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

    private boolean phoneSelected() {
        return selected != null && selected.getInt("type") == DisplayDetectionManager.INTERNAL;
    }

    private boolean internalDexSelected() {
        return selected != null && selected.getInt("id") > Display.DEFAULT_DISPLAY
                && matchesInternalDex.test(selected.getInt("id"), selected.getString("name", ""));
    }

    private void setPacingChoices(List<ModeSpec> choices, ModeSpec active, ModeSpec draft) {
        pacingChoices = choices;
        pacingActive = DisplayOptions.pickerMode(choices, active, null);
        ModeSpec preferred = DisplayOptions.pickerMode(choices, active, draft);
        boolean phone = phoneSelected();
        if (!phone && pacingActive != null) {
            // Keep external physical monitor resolution locked to the monitor's current/native resolution.
            ModeSpec fixedSize = dimensions(pacingActive);
            pacingSizes = List.of(fixedSize);
            preferred = DisplayOptions.pickerMode(
                    choices.stream().filter(m -> dimensions(m).equals(fixedSize)).collect(java.util.stream.Collectors.toList()),
                    active, draft);
        } else {
            pacingSizes = choices.stream().map(DisplayPanel::dimensions).distinct()
                    .collect(java.util.stream.Collectors.toList());
        }
        int size = preferred == null ? 0 : Math.max(0, pacingSizes.indexOf(dimensions(preferred)));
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
        ModeSpec resolution = size >= 0 && size < pacingSizes.size() ? pacingSizes.get(size) : null;
        pacingRates = resolution == null ? List.of()
                : DisplayOptions.compatible(pacingChoices, resolution.width(), resolution.height());
        boolean phone = phoneSelected();
        int index = DisplayOptions.ratePickerIndex(pacingRates, preferred, pacingActive, phone);
        String defaultLabel = phone ? "" : host.getString(R.string.display_scale_default);
        syncing = true;
        data(pacingRate, pacingRates.stream().map(mode -> DisplayOptions.rateLabel(mode.hz(), defaultLabel))
                .collect(java.util.stream.Collectors.toList()), index);
        syncing = false;
        setPacingEnabled(app.shizuku.snapshot());
    }

    private void setPacingEnabled(Bundle state) {
        boolean ready = !pacingBusy && !windowChanging(state);
        boolean idle = ready && pacingKey != null;
        boolean phone = phoneSelected();
        pacingSize.setEnabled(phone && idle && pacingSizes.size() > 1);
        pacingRate.setEnabled(idle && pacingRates.size() > 1);
        boolean foreignPacing = !phone && selected != null
                && selected.getInt("type") == DisplayDetectionManager.EXTERNAL
                && "EXTERNAL".equals(state.getString("pacingOwnership"))
                && state.getBoolean("externalPacing");
        updateExternalPacingStatus(state, foreignPacing);
        DexScaleController.Info scale = currentExternalScaleInfo();
        boolean externalScaleAvailable = !phone && scale != null && app.shizuku.connected();
        if (pacingApply != null) {
            boolean customReady = !phone && selectedUiMode == RefreshMode.CUSTOM && app.shizuku.connected();
            boolean standardScaleOnly = !phone && selectedUiMode == RefreshMode.STANDARD && externalScaleAvailable;
            pacingApply.setEnabled((!standardScaleOnly && idle && selectedPacing() != null)
                    || (ready && externalScaleAvailable)
                    || (ready && customReady));
        }
        if (scaleSize != null) scaleSize.setEnabled(ready && externalScaleAvailable && scaleSizeOptions.size() > 1);
        if (scaleRatio != null) scaleRatio.setEnabled(ready && externalScaleAvailable && scaleRatioOptions.size() > 1);
        if (scaleDensity != null) scaleDensity.setEnabled(ready && externalScaleAvailable && scaleDensityOptions.size() > 1);
        if (scaleReset != null) {
            scaleReset.setVisibility(phone || externalScaleAvailable ? View.VISIBLE : View.GONE);
            scaleReset.setEnabled(ready && (phone ? app.shizuku.connected() && state.getBoolean("journal")
                    : externalScaleAvailable && (scale.customSize() || scale.customDpi())));
        }
    }

    private DexScaleController.Info currentExternalScaleInfo() {
        if (selected == null || phoneSelected()) return null;
        DexScaleController.Info scale = DexScaleController.fromBundle(selected);
        if (scale != null) return scale;
        var active = RefreshRateMonitor.active(selected);
        int fallbackW = active != null && active.getPhysicalWidth() > 0
                ? active.getPhysicalWidth() : selected.getInt("width", 1920);
        int fallbackH = active != null && active.getPhysicalHeight() > 0
                ? active.getPhysicalHeight() : selected.getInt("height", 1080);
        int logicW = selected.getInt("width", fallbackW);
        int logicH = selected.getInt("height", fallbackH);
        if (fallbackW <= 0 || fallbackH <= 0) return null;
        return new DexScaleController.Info(fallbackW, fallbackH, logicW, logicH, 213, 213);
    }

    private void renderDexScale(Bundle state) {
        if (scaleTopRow == null || bottomRightCell == null) return;
        boolean phone = phoneSelected();
        DexScaleController.Info scale = currentExternalScaleInfo();
        boolean visibleScale = scale != null && app.shizuku.connected();
        scaleTopRow.setVisibility(visibleScale ? View.VISIBLE : View.GONE);
        bottomRightCell.setVisibility(phone || visibleScale ? View.VISIBLE : View.GONE);
        scaleDensity.setVisibility(phone ? View.GONE : View.VISIBLE);
        phoneDensityValue.setVisibility(phone ? View.VISIBLE : View.GONE);
        String dpiTitle = host.getString(R.string.display_scale_density);
        densityLabel.setText(phone ? host.getString(R.string.display_readonly_field, dpiTitle) : dpiTitle);
        densityLabel.setLabelFor(phone ? phoneDensityValue.getId() : scaleDensity.getId());
        if (phone) renderPhoneDisplayInfo();
        if (!visibleScale) {
            setPacingEnabled(state);
            return;
        }
        String nextFingerprint = selected.getInt("id") + ":" + scale.initWidth() + "x" + scale.initHeight()
                + ":" + scale.initDpi() + ":" + scale.baseWidth() + "x" + scale.baseHeight() + ":" + scale.baseDpi();
        boolean missingAdapter = scaleRatio.getAdapter() == null
                || scaleSize.getAdapter() == null
                || scaleDensity.getAdapter() == null;
        if (missingAdapter || !nextFingerprint.equals(scaleFingerprint)) {
            scaleFingerprint = nextFingerprint;
            String def = host.getString(R.string.display_scale_default);
            scaleRatioOptions = DexScaleController.ratioOptions(scale.initWidth(), scale.initHeight());
            DexScaleController.AspectRatio activeRatio = scale.customSize()
                    ? DexScaleController.detectRatio(scale.baseWidth(), scale.baseHeight(), scale.initWidth(), scale.initHeight())
                    : DexScaleController.detectStandardRatio(scale.initWidth(), scale.initHeight());
            if (!scaleRatioOptions.contains(activeRatio)) {
                scaleRatioOptions = new ArrayList<>(scaleRatioOptions);
                scaleRatioOptions.add(0, activeRatio);
            }
            int ratioIdx = Math.max(0, scaleRatioOptions.indexOf(activeRatio));
            lastScaleRatioPos = ratioIdx;
            scaleSizeOptions = DexScaleController.sizeOptionsForRatio(scale.initWidth(), scale.initHeight(), activeRatio, def);
            int targetSizeW = scale.customSize() ? scale.baseWidth() : scale.initWidth();
            int targetSizeH = scale.customSize() ? scale.baseHeight() : scale.initHeight();
            int targetDpi = scale.customDpi() ? scale.baseDpi() : 0;
            scaleDensityOptions = DexScaleController.densityOptions(scale.initDpi(), targetSizeW, targetSizeH, targetDpi, def);
            int sizeIdx = 0;
            for (int i = 0; i < scaleSizeOptions.size(); i++) {
                var o = scaleSizeOptions.get(i);
                if (scale.customSize()
                        ? (o.width() == scale.baseWidth() && o.height() == scale.baseHeight())
                        : (o.width() == 0 && o.height() == 0)) {
                    sizeIdx = i;
                    break;
                }
            }
            int dpiIdx = DexScaleController.selectDensityIndex(scaleDensityOptions, targetDpi);
            syncing = true;
            data(scaleRatio, scaleRatioOptions.stream().map(r -> r.label(def, scale.initWidth(), scale.initHeight()))
                    .collect(java.util.stream.Collectors.toList()), ratioIdx);
            data(scaleSize, scaleSizeOptions.stream().map(DexScaleController.SizeOption::label)
                    .collect(java.util.stream.Collectors.toList()), sizeIdx);
            data(scaleDensity, scaleDensityOptions.stream().map(DexScaleController.DensityOption::label)
                    .collect(java.util.stream.Collectors.toList()), dpiIdx);
            syncing = false;
        }
        setPacingEnabled(state);
    }

    private void renderPhoneDisplayInfo() {
        ModeSpec active = ModeSpec.parse(selected.getString("pacingTiming", ""));
        if (active == null) active = ModeSpec.of(RefreshRateMonitor.active(selected));
        String ratio = active == null ? "" : DexScaleController.simplifiedRatio(active.width(), active.height());
        phoneRatioValue.setText(ratio.isEmpty() ? "—" : ratio);

        var metrics = new DisplayMetrics();
        Display display = RefreshRateMonitor.display(host.getApplicationContext(), Display.DEFAULT_DISPLAY);
        int dpi = 0;
        if (display != null && display.isValid()) {
            display.getRealMetrics(metrics);
            dpi = metrics.densityDpi;
        }
        phoneDensityValue.setText(dpi > 0 ? host.getString(R.string.display_current_dpi, dpi) : "—");
    }

    private void renderInternalDexInfo() {
        var active = RefreshRateMonitor.active(selected);
        int width = selected.getInt("width");
        int height = selected.getInt("height");
        if ((width <= 0 || height <= 0) && active != null) {
            width = active.getPhysicalWidth();
            height = active.getPhysicalHeight();
        }
        int dpi = selected.getInt("dpi");
        float rate = selected.getFloat("reported", Float.NaN);
        if ((!Float.isFinite(rate) || rate <= 0) && active != null) rate = active.getRefreshRate();
        String ratio = DexScaleController.simplifiedRatio(width, height);
        setReadOnlyValue(internalDexFields.resolution(), width > 0 && height > 0 ? width + " × " + height : "—");
        setReadOnlyValue(internalDexFields.ratio(), ratio.isEmpty() ? "—" : ratio);
        setReadOnlyValue(internalDexFields.density(), dpi > 0 ? host.getString(R.string.display_current_dpi, dpi) : "—");
        setReadOnlyValue(internalDexFields.refreshRate(), Float.isFinite(rate) && rate > 0
                ? RefreshRateMonitor.hz(rate) + " Hz" : "—");
    }

    private void setReadOnlyValue(Spinner spinner, String label) {
        var adapter = spinner.getAdapter();
        if (adapter == null || adapter.getCount() != 1 || !label.equals(adapter.getItem(0))) {
            data(spinner, List.of(label), 0);
        }
    }

    private void onScaleRatioChanged() {
        DexScaleController.Info scale = currentExternalScaleInfo();
        if (scale == null || scaleRatioOptions.isEmpty()) return;
        int ratioIdx = scaleRatio.getSelectedItemPosition();
        if (ratioIdx < 0 || ratioIdx >= scaleRatioOptions.size()) return;
        if (ratioIdx == lastScaleRatioPos) return;
        lastScaleRatioPos = ratioIdx;
        DexScaleController.AspectRatio chosenRatio = scaleRatioOptions.get(ratioIdx);
        String def = host.getString(R.string.display_scale_default);
        scaleSizeOptions = DexScaleController.sizeOptionsForRatio(scale.initWidth(), scale.initHeight(), chosenRatio, def);
        int pickIdx = 0;
        boolean foundMatch = false;
        for (int i = 0; i < scaleSizeOptions.size(); i++) {
            var o = scaleSizeOptions.get(i);
            if (scale.customSize()
                    ? (o.width() == scale.baseWidth() && o.height() == scale.baseHeight())
                    : (o.width() == 0 && o.height() == 0)) {
                pickIdx = i;
                foundMatch = true;
                break;
            }
        }
        if (!foundMatch) {
            for (int i = 0; i < scaleSizeOptions.size(); i++) {
                if (scaleSizeOptions.get(i).height() >= 1080) {
                    pickIdx = i;
                    break;
                }
            }
        }
        syncing = true;
        data(scaleSize, scaleSizeOptions.stream().map(DexScaleController.SizeOption::label)
                .collect(java.util.stream.Collectors.toList()), pickIdx);
        syncing = false;
        onScaleSizeChanged();
    }

    private void onScaleSizeChanged() {
        DexScaleController.Info scale = currentExternalScaleInfo();
        if (scale == null || scaleSizeOptions.isEmpty() || scaleDensity == null) return;
        int sIdx = scaleSize.getSelectedItemPosition();
        if (sIdx < 0 || sIdx >= scaleSizeOptions.size()) return;
        var chosenSize = scaleSizeOptions.get(sIdx);
        int targetW = chosenSize.width() > 0 ? chosenSize.width() : scale.initWidth();
        int targetH = chosenSize.height() > 0 ? chosenSize.height() : scale.initHeight();
        int selectedDpi = 0;
        int dIdx = scaleDensity.getSelectedItemPosition();
        if (dIdx >= 0 && dIdx < scaleDensityOptions.size()) {
            selectedDpi = scaleDensityOptions.get(dIdx).density();
        }
        String def = host.getString(R.string.display_scale_default);
        List<DexScaleController.DensityOption> nextOptions =
                DexScaleController.densityOptions(scale.initDpi(), targetW, targetH, selectedDpi, def);
        if (!nextOptions.equals(scaleDensityOptions)) {
            scaleDensityOptions = nextOptions;
            int nextIdx = DexScaleController.selectDensityIndex(scaleDensityOptions, selectedDpi);
            syncing = true;
            data(scaleDensity, scaleDensityOptions.stream().map(DexScaleController.DensityOption::label)
                    .collect(java.util.stream.Collectors.toList()), nextIdx);
            syncing = false;
        }
    }

    private void applyCombined() {
        if (selected == null || pacingBusy || internalDexSelected()) return;
        boolean phone = selected.getInt("type") == DisplayDetectionManager.INTERNAL;
        ModeSpec hzChoice = selectedPacing();
        if (phone) {
            if (hzChoice != null && pacingApply.isEnabled()) requestPacing(hzChoice.encode(), false, 0, 0, 0);
            return;
        }
        DexScaleController.Info curScale = currentExternalScaleInfo();
        int reqW = 0, reqH = 0, reqDpi = 0;
        int sIdx = scaleSize.getSelectedItemPosition();
        if (sIdx >= 0 && sIdx < scaleSizeOptions.size()) {
            reqW = scaleSizeOptions.get(sIdx).width();
            reqH = scaleSizeOptions.get(sIdx).height();
        }
        int dIdx = scaleDensity.getSelectedItemPosition();
        if (dIdx >= 0 && dIdx < scaleDensityOptions.size()) {
            reqDpi = scaleDensityOptions.get(dIdx).density();
        }
        boolean sizeChanged = curScale != null && ((reqW > 0 && reqH > 0)
                ? (curScale.baseWidth() != reqW || curScale.baseHeight() != reqH)
                : curScale.customSize());
        boolean dpiChanged = curScale != null && (reqDpi > 0
                ? (curScale.baseDpi() != reqDpi)
                : curScale.customDpi());
        boolean scaleChanged = sizeChanged || dpiChanged;

        if (selectedUiMode == RefreshMode.STANDARD) {
            if (scaleChanged) applyDexScale(false);
            return;
        }
        if (selectedUiMode == RefreshMode.CUSTOM) {
            int parsed = parseCustomInputHz();
            if (parsed < RenderRateCapability.CUSTOM_MIN_HZ || parsed > RenderRateCapability.CUSTOM_MAX_HZ) {
                if (customInput != null) customInput.setError(host.getString(R.string.z_display_custom_range_error));
                return;
            }
            applyExternalMode(RefreshMode.CUSTOM, null, parsed, scaleChanged, reqW, reqH, reqDpi);
            return;
        }

        boolean hzAvailable = pacingKey != null && hzChoice != null;
        boolean hzChanged = hzAvailable && !hzChoice.near(pacingActive);
        boolean needForcePacing = hzAvailable
                && (selectedUiMode == RefreshMode.ADAPTIVE || app.shizuku.snapshot().getInt("pacingRate") <= 0);
        if (hzChanged || (!scaleChanged && needForcePacing) || selectedUiMode == RefreshMode.ADAPTIVE) {
            applyExternalMode(selectedUiMode, hzChoice != null ? hzChoice.encode() : null, 0,
                    scaleChanged, reqW, reqH, reqDpi);
        } else {
            applyDexScale(false);
        }
    }

    private void restoreDisplayDefaults() {
        if (selected == null) return;
        if (phoneSelected()) requestPacing("");
        else applyDexScale(true);
    }

    private void applyDexScale(boolean reset) {
        if (selected == null || pacingBusy || internalDexSelected()) return;
        int id = selected.getInt("id");
        String identity = selected.getString("identity", "");
        if (id <= Display.DEFAULT_DISPLAY || identity.isEmpty()) return;
        int width = 0, height = 0, density = 0;
        if (!reset) {
            int sIdx = scaleSize.getSelectedItemPosition();
            if (sIdx >= 0 && sIdx < scaleSizeOptions.size()) {
                width = scaleSizeOptions.get(sIdx).width();
                height = scaleSizeOptions.get(sIdx).height();
            }
            int dIdx = scaleDensity.getSelectedItemPosition();
            if (dIdx >= 0 && dIdx < scaleDensityOptions.size()) {
                density = scaleDensityOptions.get(dIdx).density();
            }
        }
        final int reqWidth = width;
        final int reqHeight = height;
        final int reqDensity = density;
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        app.shizuku.submit(api -> api.scaleDisplay(id, identity, reqWidth, reqHeight, reqDensity), result -> {
            pacingBusy = false;
            scaleFingerprint = "";
            app.diagnostics.recordResult(DisplayModule.Operation.SCALE, result);
            if (visible && !host.isDestroyed()) {
                completed(result);
            }
            app.shizuku.refresh();
        });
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
            pacingStatus.setText(ServiceMessageLocalizer.localize(host, result.getString("message", "")));
            var values = result.getStringArrayList("choices");
            List<ModeSpec> choices = values == null ? List.of() : values.stream().map(ModeSpec::parse)
                    .collect(java.util.stream.Collectors.toList());
            ModeSpec draft = key.equals(draftKey) ? draftMode : null;
            draftMode = null;
            draftKey = null;
            setPacingChoices(choices, ModeSpec.parse(result.getString("activeTiming")), draft);
            updateExternalPacingStatus(state, "EXTERNAL".equals(state.getString("pacingOwnership")));
        });
    }

    private void updateExternalPacingStatus(Bundle state, boolean foreignPacing) {
        if (!foreignPacing || pacingStatus == null) return;
        if (selected == null || selected.getInt("type") != DisplayDetectionManager.EXTERNAL) return;
        String source = localizedPacingSource(
                state.getString("pacingSource", ""),
                state.getString("pacingOwnership", "NONE"));
        if (!source.isEmpty()) {
            pacingStatus.setText(host.getString(R.string.display_pacing_external_active, source));
        }
    }

    private void requestPacing(String timing) {
        requestPacing(timing, false, 0, 0, 0);
    }

    private void requestPacing(String timing, boolean alsoScale, int reqW, int reqH, int reqDpi) {
        if (pacingBusy || selected == null) return;
        int id = selected.getInt("id");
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
        app.shizuku.submit(api -> {
            Bundle pacingResult = api.appPacing(target, timing, false, savedPhone);
            if (alsoScale && pacingResult.getBoolean("ok")) {
                api.scaleDisplay(id, target, reqW, reqH, reqDpi);
            }
            return pacingResult;
        }, result -> {
            boolean ok = result.getBoolean("ok");
            if (timing.isEmpty() && ok) app.profiles.forgetPhoneMode(target);
            pacingBusy = false;
            if (alsoScale) scaleFingerprint = "";
            app.diagnostics.recordResult(DisplayModule.Operation.APP_PACING, result);
            if (ok) {
                pacingKey = null;
                draftMode = null;
                draftKey = null;
            }
            if (visible && !host.isDestroyed() && screen.equals(screenKey())) {
                pacingStatus.setText(ServiceMessageLocalizer.localize(host, result.getString("message", "")));
                setPacingEnabled(app.shizuku.snapshot());
            }
            app.shizuku.refresh();
        });
    }

    private void completed(Bundle result) {
        if (host.isDestroyed() || !visible) return;
        String message = ServiceMessageLocalizer.localize(host, result.getString("message", ""));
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
            if (visible && !host.isDestroyed()) pacingStatus.setText(ServiceMessageLocalizer.localize(host, result.getString("message", "")));
        });
    }

    private LinearLayout buildModeSelector(LinearLayout parent, int accent) {
        LinearLayout box = Ui.column(panelContext);
        Ui.text(box, host.getString(R.string.z_display_mode_label), 13);
        LinearLayout row1 = twoColRow();
        LinearLayout row2 = twoColRow();
        modeStandardBtn = modeButton(twoColCell(row1, true), host.getString(R.string.z_display_mode_standard),
                accent, () -> selectUiMode(RefreshMode.STANDARD));
        modeHighBtn = modeButton(twoColCell(row1, false), host.getString(R.string.z_display_mode_high),
                accent, () -> selectUiMode(RefreshMode.HIGH));
        modeAdaptiveBtn = modeButton(twoColCell(row2, true), host.getString(R.string.z_display_mode_adaptive),
                accent, () -> selectUiMode(RefreshMode.ADAPTIVE));
        modeCustomBtn = modeButton(twoColCell(row2, false), host.getString(R.string.z_display_mode_custom),
                accent, () -> selectUiMode(RefreshMode.CUSTOM));
        box.addView(row1);
        box.addView(row2);
        parent.addView(box);
        return box;
    }

    private MaterialButton modeButton(LinearLayout cell, String label, int accent, Runnable action) {
        MaterialButton btn = Ui.button(cell, label, accent, action);
        btn.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return btn;
    }

    private void buildAdaptiveAndCustomBoxes(LinearLayout card, int accent) {
        adaptiveInfoBox = Ui.column(panelContext);
        adaptiveInfoBox.setVisibility(View.GONE);
        Ui.text(adaptiveInfoBox, host.getString(R.string.z_display_adaptive_idle_hint), 13);
        adaptiveDetailText = Ui.text(adaptiveInfoBox, "", 13);
        adaptiveDetailText.setVisibility(View.GONE);
        card.addView(adaptiveInfoBox);

        customBox = Ui.column(panelContext);
        customBox.setVisibility(View.GONE);
        Ui.text(customBox, host.getString(R.string.z_display_custom_label), 13);
        TextView hint = Ui.text(customBox, host.getString(R.string.z_display_custom_hint), 12);
        hint.setAlpha(0.75f);

        LinearLayout inputRow = new LinearLayout(panelContext);
        inputRow.setOrientation(LinearLayout.HORIZONTAL);
        inputRow.setGravity(Gravity.CENTER_VERTICAL);
        customSlider = new Slider(panelContext);
        customSlider.setValueFrom(RenderRateCapability.CUSTOM_MIN_HZ);
        customSlider.setValueTo(RenderRateCapability.CUSTOM_MAX_HZ);
        customSlider.setStepSize(1f);
        customSlider.setValue(customDraftHz);
        customSlider.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        customInput = new EditText(panelContext);
        customInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        customInput.setText(String.valueOf(customDraftHz));
        customInput.setGravity(Gravity.CENTER);
        var inputLp = new LinearLayout.LayoutParams(Ui.dp(panelContext, 72), LinearLayout.LayoutParams.WRAP_CONTENT);
        inputLp.setMarginStart(Ui.dp(panelContext, 8));
        customInput.setLayoutParams(inputLp);
        customSlider.addOnChangeListener((slider, value, fromUser) -> {
            if (!fromUser || syncing) return;
            int hz = Math.round(value);
            customDraftHz = hz;
            syncing = true;
            customInput.setError(null);
            customInput.setText(String.valueOf(hz));
            customInput.setSelection(customInput.getText().length());
            syncing = false;
        });
        customInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (syncing) return;
                int parsed = parseCustomInputHz();
                if (parsed >= RenderRateCapability.CUSTOM_MIN_HZ && parsed <= RenderRateCapability.CUSTOM_MAX_HZ) {
                    customDraftHz = parsed;
                    customInput.setError(null);
                    syncing = true;
                    customSlider.setValue(parsed);
                    syncing = false;
                }
            }
        });
        inputRow.addView(customSlider);
        inputRow.addView(customInput);
        customBox.addView(inputRow);

        customSummaryText = Ui.text(customBox, "", 13);
        customFallbackBox = Ui.column(panelContext);
        customFallbackBox.setVisibility(View.GONE);
        customFallbackText = Ui.text(customFallbackBox, "", 13);
        customFallbackText.setTextColor(Color.parseColor("#E65100"));
        customNearestBtn = Ui.button(customFallbackBox, "", accent, () -> {
            if (customNearestHzCandidate >= RenderRateCapability.CUSTOM_MIN_HZ) {
                setCustomDraft(customNearestHzCandidate);
                applyExternalMode(RefreshMode.CUSTOM, null, customNearestHzCandidate, false, 0, 0, 0);
            }
        });
        customPhysicalBtn = Ui.button(customFallbackBox, "", accent, () -> {
            if (!customPhysicalCandidateSpec.isEmpty()) {
                applyExternalMode(RefreshMode.CUSTOM, customPhysicalCandidateSpec, customDraftHz, false, 0, 0, 0);
            }
        });
        customBox.addView(customFallbackBox);
        card.addView(customBox);
    }

    private int parseCustomInputHz() {
        if (customInput == null || customInput.getText() == null) return -1;
        String text = customInput.getText().toString().trim();
        if (text.isEmpty()) return -1;
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private void setCustomDraft(int hz) {
        int clamped = Math.max(RenderRateCapability.CUSTOM_MIN_HZ, Math.min(RenderRateCapability.CUSTOM_MAX_HZ, hz));
        customDraftHz = clamped;
        if (customSlider != null && customInput != null) {
            syncing = true;
            customSlider.setValue(clamped);
            customInput.setError(null);
            customInput.setText(String.valueOf(clamped));
            syncing = false;
        }
    }

    private void bindRateTelemetry(Bundle state) {
        if (targetRateInfo == null || appliedRateInfo == null || adaptiveStateInfo == null) return;
        if (virtualSelected || selected == null || phoneSelected()) {
            targetRateInfo.setVisibility(View.GONE);
            appliedRateInfo.setVisibility(View.GONE);
            adaptiveStateInfo.setVisibility(View.GONE);
            return;
        }
        int requestedHz = state.getInt("requestedHz", 0);
        int appliedHz = state.getInt("appliedHz", state.getInt("pacingRate", 0));
        String targetText = requestedHz > 0 ? requestedHz + " Hz"
                : (selectedUiMode == RefreshMode.CUSTOM ? customDraftHz + " Hz" : "—");
        String appliedText = appliedHz > 0 ? appliedHz + " Hz" : host.getString(R.string.display_source_none);
        bindInfoRow(targetRateInfo, host.getString(R.string.z_display_target_rate_prefix), targetText, "");
        bindInfoRow(appliedRateInfo, host.getString(R.string.z_display_applied_rate_prefix), appliedText, "");

        RefreshMode activeMode = RefreshMode.fromWire(state.getString("refreshMode", ""));
        if (activeMode == RefreshMode.ADAPTIVE || selectedUiMode == RefreshMode.ADAPTIVE) {
            RefreshMode.AdaptiveState aState = RefreshMode.AdaptiveState.fromWire(state.getString("adaptiveState", ""));
            String label = switch (aState) {
                case ACTIVE -> host.getString(R.string.z_display_adaptive_state_active,
                        requestedHz > 0 ? requestedHz : Math.max(60, appliedHz));
                case WAITING_IDLE -> host.getString(R.string.z_display_adaptive_state_waiting);
                case POWER_SAVING -> host.getString(R.string.z_display_adaptive_state_saving);
                case UNAVAILABLE -> host.getString(R.string.z_display_adaptive_state_unavailable,
                        state.getString("adaptiveReason", ""));
                default -> host.getString(R.string.z_display_adaptive_state_inactive);
            };
            bindInfoRow(adaptiveStateInfo, host.getString(R.string.z_display_adaptive_state_prefix), label, "");
        } else {
            adaptiveStateInfo.setVisibility(View.GONE);
        }
    }

    private void syncSelectedUiMode(Bundle state, String screen) {
        RefreshMode serviceMode = RefreshMode.parseNullable(state.getString("refreshMode", ""));
        boolean externalHigh = state.getBoolean("highRefreshActive") || state.getBoolean("samsungSession");
        if (!screen.equals(uiModeScreenKey)) {
            uiModeScreenKey = screen;
            String id = selected != null ? selected.getString("identity", "") : "";
            RefreshMode saved = app.profiles.refreshMode(id);
            selectedUiMode = serviceMode != null && serviceMode != RefreshMode.STANDARD
                    ? serviceMode
                    : (externalHigh ? RefreshMode.HIGH : saved);
            setCustomDraft(app.profiles.customHz(id));
        } else if (serviceMode != null && serviceMode != RefreshMode.STANDARD) {
            selectedUiMode = serviceMode;
        }
        styleModeButton(modeStandardBtn, selectedUiMode == RefreshMode.STANDARD);
        styleModeButton(modeHighBtn, selectedUiMode == RefreshMode.HIGH);
        styleModeButton(modeAdaptiveBtn, selectedUiMode == RefreshMode.ADAPTIVE);
        styleModeButton(modeCustomBtn, selectedUiMode == RefreshMode.CUSTOM);
        boolean toggleReady = module.canToggle(selected) || app.shizuku.connected();
        boolean notChanging = !pacingBusy && !windowChanging(state);
        if (modeStandardBtn != null) modeStandardBtn.setEnabled(toggleReady && notChanging);
        if (modeHighBtn != null) modeHighBtn.setEnabled(toggleReady && notChanging);
        if (modeAdaptiveBtn != null) modeAdaptiveBtn.setEnabled(toggleReady && notChanging);
        if (modeCustomBtn != null) modeCustomBtn.setEnabled(toggleReady && notChanging);
    }

    private void styleModeButton(MaterialButton btn, boolean active) {
        if (btn == null) return;
        btn.setBackgroundTintList(ColorStateList.valueOf(active ? panelAccent : Color.TRANSPARENT));
        btn.setTextColor(active ? panelOnAccent : panelAccent);
    }

    private void updateModeControlsVisibility(Bundle state) {
        boolean external = selected != null && !phoneSelected() && !virtualSelected
                && selected.getInt("type") == DisplayDetectionManager.EXTERNAL;
        if (!external) {
            if (refreshCell != null) refreshCell.setVisibility(View.VISIBLE);
            if (adaptiveInfoBox != null) adaptiveInfoBox.setVisibility(View.GONE);
            if (customBox != null) customBox.setVisibility(View.GONE);
            return;
        }
        if (refreshCell != null) {
            refreshCell.setVisibility(selectedUiMode == RefreshMode.HIGH || selectedUiMode == RefreshMode.ADAPTIVE
                    ? View.VISIBLE : View.GONE);
        }
        if (adaptiveInfoBox != null) {
            adaptiveInfoBox.setVisibility(selectedUiMode == RefreshMode.ADAPTIVE ? View.VISIBLE : View.GONE);
            if (selectedUiMode == RefreshMode.ADAPTIVE && adaptiveDetailText != null) {
                if (!state.getBoolean("adaptiveCapable", true)) {
                    adaptiveDetailText.setText(host.getString(R.string.z_display_adaptive_unavailable_hint));
                    adaptiveDetailText.setTextColor(Color.parseColor("#E65100"));
                    adaptiveDetailText.setVisibility(View.VISIBLE);
                } else if (state.getBoolean("adaptivePhoneOffPaused")) {
                    adaptiveDetailText.setText(host.getString(R.string.z_display_phone_off_adaptive_paused));
                    adaptiveDetailText.setTextColor(Color.parseColor("#E65100"));
                    adaptiveDetailText.setVisibility(View.VISIBLE);
                } else {
                    adaptiveDetailText.setVisibility(View.GONE);
                }
            }
        }
        if (customBox != null) {
            customBox.setVisibility(selectedUiMode == RefreshMode.CUSTOM ? View.VISIBLE : View.GONE);
            if (selectedUiMode == RefreshMode.CUSTOM) {
                int req = state.getInt("requestedHz", customDraftHz);
                int appHz = state.getInt("appliedHz", state.getInt("pacingRate", 0));
                float phys = state.getFloat("physicalSignalHz", 0f);
                customSummaryText.setText(host.getString(R.string.z_display_custom_summary,
                        (req > 0 ? req : customDraftHz) + " Hz",
                        appHz > 0 ? appHz + " Hz" : "—",
                        phys > 0 ? RefreshRateMonitor.hz(phys) + " Hz" : "—"));
                boolean exactOk = state.getBoolean("customExactSupported", true);
                customNearestHzCandidate = state.getInt("customNearestHz", 0);
                customPhysicalCandidateSpec = state.getString("customPhysicalCandidate", "");
                if (!exactOk && (customNearestHzCandidate >= 60 || !customPhysicalCandidateSpec.isEmpty())) {
                    customFallbackBox.setVisibility(View.VISIBLE);
                    customFallbackText.setText(ServiceMessageLocalizer.localize(host, state.getString("message", "")));
                    if (customNearestHzCandidate >= 60) {
                        customNearestBtn.setVisibility(View.VISIBLE);
                        customNearestBtn.setText(host.getString(R.string.z_display_custom_apply_nearest, customNearestHzCandidate));
                    } else {
                        customNearestBtn.setVisibility(View.GONE);
                    }
                    ModeSpec physSpec = ModeSpec.parse(customPhysicalCandidateSpec);
                    if (physSpec != null) {
                        customPhysicalBtn.setVisibility(View.VISIBLE);
                        customPhysicalBtn.setText(host.getString(R.string.z_display_custom_apply_physical,
                                physSpec.width() + " × " + physSpec.height() + " · " + RefreshRateMonitor.hz(physSpec.hz()) + " Hz"));
                    } else {
                        customPhysicalBtn.setVisibility(View.GONE);
                    }
                } else {
                    customFallbackBox.setVisibility(View.GONE);
                }
            }
        }
        if (selectedUiMode == RefreshMode.STANDARD && pacingStatus != null
                && !"EXTERNAL".equals(state.getString("pacingOwnership"))) {
            pacingStatus.setText(host.getString(R.string.z_display_standard_hint));
        }
    }

    private void selectUiMode(RefreshMode mode) {
        if (selected == null || phoneSelected() || pacingBusy) return;
        Bundle state = app.shizuku.snapshot();
        if (mode == RefreshMode.STANDARD) {
            boolean activeHighRefresh = state.getBoolean("highRefreshActive")
                    || "ON".equals(state.getString("highRefreshSystemState"))
                    || state.getBoolean("samsungSession");
            boolean externalOwned = "EXTERNAL".equals(state.getString("highRefreshOwnership"));
            if (activeHighRefresh && externalOwned) {
                samsungHighRefresh();
                return;
            }
            selectedUiMode = RefreshMode.STANDARD;
            applyExternalMode(RefreshMode.STANDARD, null, 0, false, 0, 0, 0);
            return;
        }
        selectedUiMode = mode;
        styleModeButton(modeStandardBtn, false);
        styleModeButton(modeHighBtn, mode == RefreshMode.HIGH);
        styleModeButton(modeAdaptiveBtn, mode == RefreshMode.ADAPTIVE);
        styleModeButton(modeCustomBtn, mode == RefreshMode.CUSTOM);
        updateModeControlsVisibility(state);
        setPacingEnabled(state);
        if (mode == RefreshMode.HIGH) {
            ModeSpec choice = selectedPacing();
            applyExternalMode(RefreshMode.HIGH, choice != null ? choice.encode() : null, 0, false, 0, 0, 0);
        } else if (mode == RefreshMode.ADAPTIVE) {
            ModeSpec choice = selectedPacing();
            applyExternalMode(RefreshMode.ADAPTIVE, choice != null ? choice.encode() : null, 0, false, 0, 0, 0);
        } else if (mode == RefreshMode.CUSTOM) {
            String identity = selected.getString("identity", "");
            int initialHz = app.profiles.customHz(identity);
            setCustomDraft(initialHz);
        }
    }

    private void applyExternalMode(RefreshMode mode, String timing, int customHz,
                                   boolean alsoScale, int reqW, int reqH, int reqDpi) {
        if (pacingBusy || selected == null) return;
        int id = selected.getInt("id");
        String target = selected.getString("identity", "");
        String name = selected.getString("name", "");
        if (target.isEmpty()) return;
        String screen = screenKey();
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        if (mode != RefreshMode.STANDARD) {
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        String savedPhone = app.profiles.savedPhoneTiming(app.shizuku.snapshot());
        app.shizuku.submit(api -> {
            Bundle modeResult = api.setRefreshMode(target, mode.name(), timing, customHz, false, savedPhone);
            if (alsoScale && modeResult.getBoolean("ok")) {
                api.scaleDisplay(id, target, reqW, reqH, reqDpi);
            }
            return modeResult;
        }, result -> {
            pacingBusy = false;
            boolean ok = result.getBoolean("ok");
            if (ok && mode != RefreshMode.STANDARD) {
                ModeSpec spec = timing != null && !timing.isEmpty() ? ModeSpec.parse(timing) : null;
                app.profiles.saveRefreshMode(target, name, mode, spec, customHz);
                pacingKey = null;
                draftMode = null;
                draftKey = null;
            } else if (ok) {
                app.profiles.saveRefreshMode(target, name, RefreshMode.STANDARD, null, 0);
                pacingKey = null;
            }
            if (alsoScale) scaleFingerprint = "";
            app.diagnostics.recordResult(DisplayModule.Operation.APP_PACING, result);
            if (visible && !host.isDestroyed() && screen.equals(screenKey())) {
                String msg = ServiceMessageLocalizer.localize(host, result.getString("message", ""));
                pacingStatus.setText(msg);
                status.setText(msg);
                if (!msg.isEmpty() && !ok) Toast.makeText(host, msg, Toast.LENGTH_LONG).show();
                setPacingEnabled(app.shizuku.snapshot());
            }
            app.shizuku.refresh();
        });
    }

    @Override public void onDisplayAdded(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayRemoved(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayChanged(int id) { app.shizuku.refresh(); render(); }
}
