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
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import com.dexadvanced.notifications.HoverTooltips;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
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
    private boolean panelDark;
    private ScrollView page;
    private int scrollPosition;
    private boolean hostStarted;
    private ModeSpec draftMode;
    private PacingKey draftKey;
    private ModeSpec draftRateMode;
    private String draftRateIdentity = "";
    private boolean hasDraftRateSelection;
    private TextView connectionWarning, readOnlyWarning, externalHz, externalInfo, status, signalHz;
    private FrameProbe frameProbe;
    private TextView fpsText;
    private String currentFpsText = "";
    private List<String> displayLabels = new ArrayList<>();
    private final List<ResponsiveButtonRow> actionButtonRows = new ArrayList<>();
    private double localFps = Double.NaN;
    private long localFpsAt;
    private int measuringId = -1;
    private final Runnable readFrameRate = this::renderMeasuredRate;
    private final Runnable fallbackRefresh = this::runFallbackRefresh;
    private Spinner displays;
    private LinearLayout physicalOptions, virtualOptions, internalDexOptions;
    private ScaleFields internalDexFields;
    private String virtualDisplayName;
    private BooleanSupplier virtualDisplayActive;
    private BiPredicate<Integer, String> matchesInternalDex;
    private boolean virtualSelected;
    private List<Bundle> available = new ArrayList<>();
    private MaterialSwitch samsungRefreshSwitch;
    private boolean samsungSwitchExpected;
    private boolean toggleBusy;
    private long toggleRequestToken;
    private boolean toggleDialogConfirmed;
    private Spinner pacingSize, pacingRate;
    private MaterialButton pacingApply;
    private MaterialSwitch autoApply, dexScreenOff;
    private BooleanSupplier dexScreenOffChecked;
    private Consumer<Boolean> dexScreenOffChanged;
    private TextView pacingStatus, phonePacingWarning;
    private TextView confirmationTime;
    private MaterialButton cancelMode, keepMode;
    private boolean layoutWide;
    private boolean confirmationVisible;
    private LinearLayout phoneSizeBox, scaleTopRow, bottomRightCell;
    private Spinner scaleSize, scaleRatio, scaleDensity, phoneRatioSpinner;
    private TextView densityLabel;
    private MaterialButton scaleReset;
    private List<DexScaleController.AspectRatio> scaleRatioOptions = new ArrayList<>();
    private List<DexScaleController.SizeOption> scaleSizeOptions = new ArrayList<>();
    private List<DexScaleController.DensityOption> scaleDensityOptions = new ArrayList<>();
    private String scaleFingerprint = "";
    private String scaleDisplayIdentity = "";
    private DexScaleController.ResolutionTier selectedScaleTier = DexScaleController.ResolutionTier.DEFAULT;
    private int selectedScaleDpi = 0;
    private boolean hasDraftScaleSelection = false;
    private int lastScaleRatioPos = -1;
    private final java.util.IdentityHashMap<Spinner, Integer> spinnerLastPos = new java.util.IdentityHashMap<>();
    private long viewGeneration;
    private long scaleRequestToken;
    private long pacingRequestToken;
    private String confirmationToken;
    private final Runnable updateConfirmation = this::renderConfirmation;
    private List<ModeSpec> pacingChoices = new ArrayList<>();
    private List<ModeSpec> allPhysicalModes = new ArrayList<>();
    private List<ModeSpec> pacingSizes = new ArrayList<>();
    private List<ModeSpec> pacingRates = new ArrayList<>();
    private ModeSpec pacingActive;
    private PhysicalModeMatcher.ResolutionMatch lastPhysicalMatch;
    private int selectedPhysW;
    private int selectedPhysH;
    private boolean pacingBusy;
    private PacingKey pacingKey;
    private String pacingScreen = "";
    private Bundle selected;
    private String displayPreference = "";
    private String fingerprint = "";
    private boolean syncing, visible;
    private final Runnable settledRefresh = this::runSettledRefresh;

    private void runSettledRefresh() {
        if (visible) app.shizuku.refresh();
    }

    private void runFallbackRefresh() {
        if (!visible) return;
        if (app.shizuku.connected() && !FloatingWidgetService.running) {
            app.shizuku.refresh();
        }
        handler.removeCallbacks(fallbackRefresh);
        if (visible) handler.postDelayed(fallbackRefresh, 3000L);
    }

    private record ResponsiveButtonRow(LinearLayout row, MaterialButton keep, MaterialButton cancel,
                                       View spacer, MaterialButton reset, MaterialButton apply) {}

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
        handler.removeCallbacks(fallbackRefresh);
        handler.postDelayed(fallbackRefresh, 3000L);
        render();
    }

    private void hide() {
        viewGeneration++;
        toggleBusy = false;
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
        viewGeneration++;
        virtualDisplayName = virtualSettings == null ? null : virtualName;
        virtualDisplayActive = isVirtualActive;
        this.matchesInternalDex = matchesInternalDex;
        virtualSelected = false;
        Configuration configuration = new Configuration(context.getResources().getConfiguration());
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO);
        panelContext = new ContextThemeWrapper(context.createConfigurationContext(configuration), R.style.Theme_Dex);
        panelDark = dark;
        fingerprint = "";
        scaleFingerprint = "";
        scaleDisplayIdentity = "";
        selectedScaleTier = DexScaleController.ResolutionTier.DEFAULT;
        selectedScaleDpi = 0;
        hasDraftScaleSelection = false;
        draftRateMode = null;
        draftRateIdentity = "";
        hasDraftRateSelection = false;
        spinnerLastPos.clear();
        actionButtonRows.clear();
        confirmationVisible = false;
        layoutWide = false;
        fpsText = null;
        currentFpsText = "";
        displayLabels = new ArrayList<>();
        scaleRatioOptions = new ArrayList<>();
        scaleSizeOptions = new ArrayList<>();
        scaleDensityOptions = new ArrayList<>();
        lastScaleRatioPos = -1;
        pacingKey = null;
        pacingScreen = "";
        pacingChoices = new ArrayList<>();
        allPhysicalModes = new ArrayList<>();
        lastPhysicalMatch = null;
        selectedPhysW = 0;
        selectedPhysH = 0;
        pacingSizes = new ArrayList<>();
        pacingRates = new ArrayList<>();
        pacingActive = null;
        pacingBusy = false;
        toggleBusy = false;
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
        connectionWarning = Ui.text(root, "", 13);
        connectionWarning.setTextColor(Color.parseColor("#E65100"));
        connectionWarning.setVisibility(View.GONE);
        readOnlyWarning = Ui.text(root, "", 13);
        readOnlyWarning.setTextColor(Color.parseColor("#E65100"));
        readOnlyWarning.setVisibility(View.GONE);
        phonePacingWarning = Ui.text(root, "", 13);
        phonePacingWarning.setTextColor(Color.parseColor("#E65100"));
        phonePacingWarning.setVisibility(View.GONE);
        Ui.space(root, 12);

        var columns = new DisplayColumns(panelContext);
        root.addView(columns);

        // Card 1: Display Device (heading row with right-aligned FPS + bordered Spinner + 3 switches)
        int cardBorder = dark ? Color.parseColor("#3B4454") : Color.parseColor("#CBD5E1");
        LinearLayout deviceCard = Ui.card(columns.left, surface, cardBorder);
        LinearLayout deviceHeaderRow = new LinearLayout(panelContext);
        deviceHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        deviceHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView deviceTitle = Ui.heading(deviceHeaderRow, host.getString(R.string.display_device), 20);
        deviceTitle.setId(R.id.display_tour_info);
        deviceTitle.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        HoverTooltips.bind(deviceTitle, this::supportedModesTooltip);
        fpsText = new TextView(panelContext);
        fpsText.setTextSize(14);
        fpsText.setSingleLine(true);
        fpsText.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        fpsText.setTextColor(dark ? Color.parseColor("#90CAF9") : Color.parseColor("#1565C0"));
        fpsText.setTypeface(fpsText.getTypeface(), android.graphics.Typeface.BOLD);
        fpsText.setVisibility(View.GONE);
        fpsText.setPadding(Ui.dp(panelContext, 8), 0, 0, 0);
        deviceHeaderRow.addView(fpsText, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        deviceCard.addView(deviceHeaderRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        Ui.space(deviceCard, 8);
        displays = new Spinner(panelContext, Spinner.MODE_DROPDOWN);
        displays.setId(View.generateViewId());
        displays.setMinimumHeight(Ui.dp(panelContext, 48));
        displays.setContentDescription(host.getString(R.string.display_choose));
        styleSpinner(displays, dark);
        displays.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> a, View v, int i, long id) {
                if (syncing || isProgrammaticSpinnerEcho(spinnerLastPos.get(displays), i)) return;
                spinnerLastPos.put(displays, i);
                selectDisplay();
            }
            @Override public void onNothingSelected(AdapterView<?> a) {}
        });
        deviceCard.addView(displays, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        HoverTooltips.bind(displays, host.getString(R.string.tip_display_choose));
        frameProbe = new FrameProbe(panelContext, fps -> {
            localFps = fps;
            localFpsAt = android.os.SystemClock.elapsedRealtime();
            app.diagnostics.recordFps(measuringId, fps);
        });
        deviceCard.addView(frameProbe, new LinearLayout.LayoutParams(1, 1));
        Ui.space(deviceCard, 8);
        samsungSwitchExpected = DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot());
        samsungRefreshSwitch = Ui.toggle(deviceCard, host.getString(R.string.display_high_refresh_on),
                samsungSwitchExpected, this::onSamsungSwitchChanged);
        HoverTooltips.bind(samsungRefreshSwitch, host.getString(R.string.tip_display_high_refresh_btn));
        autoApply = Ui.toggle(deviceCard, host.getString(R.string.display_auto_apply), module.autoApply(), enabled -> {
            if (enabled != module.autoApply()) module.setAutoApply(enabled);
        });
        HoverTooltips.bind(autoApply, host.getString(R.string.tip_display_auto_apply));
        boolean initDexOff = dexScreenOffChecked != null && dexScreenOffChecked.getAsBoolean();
        dexScreenOff = Ui.toggle(deviceCard, host.getString(R.string.display_dex_screen_off), initDexOff, enabled -> {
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

        // Card 2: Display Settings (heading row with right-aligned countdown + 4 pickers + unified 4-button row)
        LinearLayout settingsCard = Ui.card(columns.right, surface, cardBorder);
        String settingsTitle = isVietnameseUi() ? "Cấu hình hiển thị" : "Display Settings";
        LinearLayout settingsHeaderRow = new LinearLayout(panelContext);
        settingsHeaderRow.setOrientation(LinearLayout.HORIZONTAL);
        settingsHeaderRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView settingsTitleView = Ui.heading(settingsHeaderRow, settingsTitle, 20);
        settingsTitleView.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        confirmationTime = new TextView(panelContext);
        confirmationTime.setTextSize(13);
        confirmationTime.setSingleLine(true);
        confirmationTime.setEllipsize(android.text.TextUtils.TruncateAt.END);
        confirmationTime.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        confirmationTime.setTextColor(dark ? Color.parseColor("#FFB74D") : Color.parseColor("#E65100"));
        confirmationTime.setTypeface(confirmationTime.getTypeface(), android.graphics.Typeface.BOLD);
        confirmationTime.setVisibility(View.GONE);
        confirmationTime.setPadding(Ui.dp(panelContext, 8), 0, 0, 0);
        settingsHeaderRow.addView(confirmationTime, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        settingsCard.addView(settingsHeaderRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        Ui.space(settingsCard, 8);
        virtualOptions = Ui.column(panelContext);
        settingsCard.addView(virtualOptions);
        physicalOptions = Ui.column(panelContext);
        settingsCard.addView(physicalOptions);

        // Hidden frameRate anchor kept strictly for VirtualDisplayControls contract; mirrors DeX Web FPS into header FPS view.
        externalHz = new TextView(panelContext);
        externalHz.setVisibility(View.GONE);
        externalHz.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (virtualSelected) {
                    setSelectedFpsText(formatVirtualFps(s == null ? "" : s.toString()));
                }
            }
        });
        root.addView(externalHz);

        if (virtualSettings != null) {
            ScaleFields fields = scaleFields(virtualOptions, accent, false, () -> {}, () -> {}, () -> {}, () -> {}, () -> {}, () -> {});
            TextView feedback = Ui.text(virtualOptions, "", 13);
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
        internalDexFields = scaleFields(internalDexOptions, accent, false, () -> {}, () -> {}, () -> {}, () -> {}, () -> {}, () -> {});
        internalDexFields.apply().setEnabled(false);
        internalDexFields.reset().setEnabled(false);
        settingsCard.addView(internalDexOptions);
        LinearLayout card = physicalOptions;
        phoneSizeBox = twoColRow();
        phoneSizeBox.setVisibility(View.GONE);
        pacingSize = spinner(twoColCell(phoneSizeBox, true), host.getString(R.string.display_resolution),
                this::updatePacingRates);
        HoverTooltips.bind(pacingSize, host.getString(R.string.tip_display_phone_resolution));
        phoneRatioSpinner = spinner(twoColCell(phoneSizeBox, false),
                host.getString(R.string.display_scale_ratio), () -> {});
        card.addView(phoneSizeBox);

        ScaleFields fields = scaleFields(card, accent, true, this::onScaleSizeChanged, this::onScaleRatioChanged,
                this::onPacingRateDraftChanged, this::onScaleDensityChanged,
                this::applyCombined, this::restoreDisplayDefaults);
        scaleTopRow = fields.topRow();
        scaleTopRow.setVisibility(View.GONE);
        bottomRightCell = fields.densityCell();
        scaleSize = fields.resolution();
        scaleRatio = fields.ratio();
        pacingRate = fields.refreshRate();
        scaleDensity = fields.density();
        densityLabel = fields.densityLabel();
        pacingApply = fields.apply();
        scaleReset = fields.reset();
        keepMode = fields.keep();
        cancelMode = fields.cancel();
        HoverTooltips.bind(scaleSize, host.getString(R.string.tip_display_scale_size));
        HoverTooltips.bind(scaleRatio, host.getString(R.string.tip_display_scale_ratio));
        HoverTooltips.bind(pacingRate, host.getString(R.string.tip_display_pacing_rate));
        HoverTooltips.bind(scaleDensity, host.getString(R.string.tip_display_scale_density));
        HoverTooltips.bind(pacingApply, () -> host.getString(phoneSelected()
                ? R.string.tip_display_phone_modes_apply : R.string.tip_display_apply));
        HoverTooltips.bind(scaleReset, () -> host.getString(phoneSelected()
                ? R.string.tip_display_phone_default : R.string.tip_display_scale_reset));

        // Hidden anchors retained strictly for VirtualDisplayControls contract (diagnostics moved to Bug Report).
        status = new TextView(panelContext);
        status.setVisibility(View.GONE);
        root.addView(status);
        pacingStatus = new TextView(panelContext);
        pacingStatus.setVisibility(View.GONE);
        root.addView(pacingStatus);
        signalHz = new TextView(panelContext);
        signalHz.setVisibility(View.GONE);
        root.addView(signalHz);
        externalInfo = new TextView(panelContext);
        externalInfo.setVisibility(View.GONE);
        root.addView(externalInfo);

        columns.setOnLayoutModeChanged(this::applyResponsiveButtonMode);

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

    private void applyResponsiveButtonMode(boolean wide) {
        layoutWide = wide;
        int gap = Ui.dp(panelContext, 8);
        int compactGap = Ui.dp(panelContext, 4);
        int padWide = Ui.dp(panelContext, 18);
        int padNarrow = Ui.dp(panelContext, 12);
        int padCompact = Ui.dp(panelContext, 6);
        int radiusWide = Ui.dp(panelContext, 20);
        int radiusNarrow = Ui.dp(panelContext, 12);
        for (ResponsiveButtonRow entry : actionButtonRows) {
            LinearLayout row = entry.row();
            MaterialButton keep = entry.keep();
            MaterialButton cancel = entry.cancel();
            View spacer = entry.spacer();
            MaterialButton reset = entry.reset();
            MaterialButton apply = entry.apply();
            boolean showConfirm = keep != null && cancel != null && confirmationVisible;
            if (keep != null) keep.setVisibility(showConfirm ? View.VISIBLE : View.GONE);
            if (cancel != null) cancel.setVisibility(showConfirm ? View.VISIBLE : View.GONE);

            if (wide) {
                row.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                if (spacer != null) {
                    spacer.setVisibility(showConfirm ? View.VISIBLE : View.GONE);
                    spacer.setLayoutParams(new LinearLayout.LayoutParams(0, 1, 1f));
                }
                if (showConfirm) {
                    styleActionButton(keep, padWide, radiusWide, 14f, gap, 0, false, 0f);
                    styleActionButton(cancel, padWide, radiusWide, 14f, 0, 0, false, 0f);
                }
                styleActionButton(reset, padWide, radiusWide, 14f, gap, 0, false, 0f);
                styleActionButton(apply, padWide, radiusWide, 14f, 0, 0, false, 0f);
            } else {
                row.setGravity(Gravity.CENTER_VERTICAL);
                if (spacer != null) spacer.setVisibility(View.GONE);
                if (showConfirm) {
                    styleActionButton(keep, padCompact, radiusNarrow, 12.5f, compactGap, 0, true, 1f);
                    styleActionButton(cancel, padCompact, radiusNarrow, 12.5f, compactGap, 0, true, 1f);
                    styleActionButton(reset, padCompact, radiusNarrow, 12.5f, compactGap, 0, true, 1f);
                    styleActionButton(apply, padCompact, radiusNarrow, 12.5f, 0, 0, true, 1f);
                } else {
                    styleActionButton(reset, padNarrow, radiusNarrow, 14f, gap / 2, 0, true, 1f);
                    styleActionButton(apply, padNarrow, radiusNarrow, 14f, 0, gap / 2, true, 1f);
                }
            }
        }
    }

    private void styleActionButton(MaterialButton button, int padH, int cornerRadius, float textSp,
                                   int marginEnd, int marginStart, boolean weighted, float weight) {
        LinearLayout.LayoutParams lp = weighted
                ? new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
                : new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(marginStart);
        lp.setMarginEnd(marginEnd);
        button.setLayoutParams(lp);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMaxLines(1);
        button.setSingleLine(true);
        button.setEllipsize(android.text.TextUtils.TruncateAt.END);
        button.setTextSize(textSp);
        button.setPadding(padH, button.getPaddingTop(), padH, button.getPaddingBottom());
        button.setCornerRadius(cornerRadius);
    }

    public record VirtualControls(TextView frameRate, TextView targetRate, TextView currentMode,
                                  Spinner resolution, Spinner ratio, Spinner refreshRate, Spinner density,
                                  Button apply, Button reset, TextView feedback, Runnable refreshDisplays) {}

    private record ScaleFields(LinearLayout topRow, LinearLayout densityCell, TextView densityLabel,
                               Spinner resolution, Spinner ratio, Spinner refreshRate, Spinner density,
                               MaterialButton keep, MaterialButton cancel,
                               MaterialButton apply, MaterialButton reset) {}

    private ScaleFields scaleFields(LinearLayout card, int accent, boolean includeConfirmation,
                                    Runnable changeResolution, Runnable changeRatio,
                                    Runnable changeRate, Runnable changeDensity, Runnable apply, Runnable reset) {
        LinearLayout top = twoColRow();
        Spinner resolution = spinner(twoColCell(top, true), host.getString(R.string.display_scale_size), changeResolution);
        Spinner ratio = spinner(twoColCell(top, false), host.getString(R.string.display_scale_ratio), changeRatio);
        card.addView(top);

        LinearLayout bottom = twoColRow();
        var bottomLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = Ui.dp(panelContext, 8);
        LinearLayout refreshCell = twoColCell(bottom, true);
        LinearLayout densityCell = twoColCell(bottom, false);
        Spinner refresh = spinner(refreshCell, host.getString(R.string.display_refresh_rate), changeRate);
        TextView densityLabel = Ui.text(densityCell, host.getString(R.string.display_scale_density), 13);
        Spinner density = spinner(densityCell, densityLabel, changeDensity);
        card.addView(bottom, bottomLp);

        Ui.space(card, 10);
        var buttons = new LinearLayout(panelContext);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);
        MaterialButton keepButton = null;
        MaterialButton cancelButton = null;
        View spacer = null;
        if (includeConfirmation) {
            keepButton = Ui.button(buttons, host.getString(R.string.display_keep), accent, () -> finishMode(true));
            cancelButton = Ui.button(buttons, host.getString(R.string.display_cancel), accent, () -> finishMode(false));
            keepButton.setMinHeight(Ui.dp(panelContext, 44));
            cancelButton.setMinHeight(Ui.dp(panelContext, 44));
            keepButton.setAllCaps(false);
            cancelButton.setAllCaps(false);
            keepButton.setVisibility(View.GONE);
            cancelButton.setVisibility(View.GONE);
            spacer = new View(panelContext);
            spacer.setVisibility(View.GONE);
            buttons.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        }
        var resetButton = Ui.button(buttons, host.getString(R.string.display_scale_reset), accent, reset);
        var applyButton = Ui.button(buttons, host.getString(R.string.display_apply), accent, apply);
        resetButton.setMinHeight(Ui.dp(panelContext, 44));
        applyButton.setMinHeight(Ui.dp(panelContext, 44));
        resetButton.setAllCaps(false);
        applyButton.setAllCaps(false);
        actionButtonRows.add(new ResponsiveButtonRow(buttons, keepButton, cancelButton, spacer, resetButton, applyButton));
        card.addView(buttons, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        applyResponsiveButtonMode(layoutWide);
        return new ScaleFields(top, densityCell, densityLabel, resolution, ratio, refresh, density,
                keepButton, cancelButton, applyButton, resetButton);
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

    static boolean isProgrammaticSpinnerEcho(Integer expectedPos, int reportedPos) {
        return expectedPos != null && expectedPos == reportedPos;
    }

    private void styleSpinner(Spinner spinner, boolean dark) {
        int strokePx = Math.max(1, Ui.dp(panelContext, 1));
        float radius = Ui.dp(panelContext, 10);
        var enabledBox = new GradientDrawable();
        enabledBox.setShape(GradientDrawable.RECTANGLE);
        enabledBox.setCornerRadius(radius);
        enabledBox.setColor(dark ? Color.parseColor("#1E2430") : Color.parseColor("#FFFFFF"));
        enabledBox.setStroke(strokePx, dark ? Color.parseColor("#4B5563") : Color.parseColor("#B0BEC5"));

        var disabledBox = new GradientDrawable();
        disabledBox.setShape(GradientDrawable.RECTANGLE);
        disabledBox.setCornerRadius(radius);
        disabledBox.setColor(dark ? Color.parseColor("#161B22") : Color.parseColor("#F1F3F5"));
        disabledBox.setStroke(strokePx, dark ? Color.parseColor("#2D333B") : Color.parseColor("#D0D7DE"));

        var chevronEnabled = new ChevronDrawable(dark ? Color.parseColor("#CBD5E1") : Color.parseColor("#475569"),
                Ui.dp(panelContext, 1.6f));
        var chevronDisabled = new ChevronDrawable(dark ? Color.parseColor("#475569") : Color.parseColor("#94A3B8"),
                Ui.dp(panelContext, 1.6f));

        var enabledLayer = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{enabledBox, chevronEnabled});
        int arrowSize = Ui.dp(panelContext, 16);
        int arrowRight = Ui.dp(panelContext, 10);
        enabledLayer.setLayerSize(1, arrowSize, arrowSize);
        enabledLayer.setLayerGravity(1, Gravity.END | Gravity.CENTER_VERTICAL);
        enabledLayer.setLayerInsetEnd(1, arrowRight);

        var disabledLayer = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{disabledBox, chevronDisabled});
        disabledLayer.setLayerSize(1, arrowSize, arrowSize);
        disabledLayer.setLayerGravity(1, Gravity.END | Gravity.CENTER_VERTICAL);
        disabledLayer.setLayerInsetEnd(1, arrowRight);

        var states = new android.graphics.drawable.StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, disabledLayer);
        states.addState(new int[0], enabledLayer);
        spinner.setBackground(states);
        spinner.setPadding(Ui.dp(panelContext, 10), Ui.dp(panelContext, 2), Ui.dp(panelContext, 30), Ui.dp(panelContext, 2));
    }

    private static final class ChevronDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();

        ChevronDrawable(int color, float strokeWidth) {
            paint.setColor(color);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(strokeWidth);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
        }

        @Override public void draw(android.graphics.Canvas canvas) {
            var b = getBounds();
            float w = b.width();
            float h = b.height();
            path.reset();
            path.moveTo(b.left + w * 0.22f, b.top + h * 0.38f);
            path.lineTo(b.left + w * 0.50f, b.top + h * 0.66f);
            path.lineTo(b.left + w * 0.78f, b.top + h * 0.38f);
            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private Spinner spinner(LinearLayout card, TextView field, Runnable change) {
        var labelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        labelLp.bottomMargin = Ui.dp(panelContext, 6);
        field.setLayoutParams(labelLp);
        Spinner spinner = new Spinner(panelContext, Spinner.MODE_DROPDOWN);
        spinner.setId(View.generateViewId());
        field.setLabelFor(spinner.getId());
        spinner.setMinimumHeight(Ui.dp(panelContext, 46));
        styleSpinner(spinner, panelDark);
        card.addView(spinner, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> a, View v, int i, long id) {
                if (syncing || isProgrammaticSpinnerEcho(spinnerLastPos.get(spinner), i)) return;
                spinnerLastPos.put(spinner, i);
                change.run();
            }
            @Override public void onNothingSelected(AdapterView<?> a) {}
        });
        return spinner;
    }

    private void data(Spinner spinner, List<String> labels, int index) {
        ArrayAdapter<String> adapter = new ArrayAdapter<>(panelContext, android.R.layout.simple_spinner_item,
                labels.isEmpty() ? java.util.Collections.singletonList("—") : labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        int clamped = labels.isEmpty() ? 0 : Math.max(0, Math.min(index, labels.size() - 1));
        spinnerLastPos.put(spinner, clamped);
        spinner.setAdapter(adapter);
        if (!labels.isEmpty()) spinner.setSelection(clamped, false);
    }

    private List<Bundle> lastNonEmptyAvailable = new ArrayList<>();
    private boolean displayReconnecting;

    private String supportedModesTooltip() {
        if (virtualSelected || selected == null) return "";
        String name = selected.getString("name", "");
        String ident = displayIdentity(selected);
        boolean hasQualcomm = !selected.getString("composerTiming", "").isEmpty();
        var modes = new ArrayList<ModeSpec>();
        var sourceList = !allPhysicalModes.isEmpty() ? allPhysicalModes : pacingChoices;
        if (hasQualcomm && !sourceList.isEmpty() && ident.equals(pacingScreen)) {
            modes.addAll(sourceList);
        } else {
            for (Display.Mode m : RefreshRateMonitor.modes(selected)) {
                ModeSpec spec = ModeSpec.of(m);
                if (spec != null && spec.isValid()) modes.add(spec);
            }
            if (modes.isEmpty() && !sourceList.isEmpty() && ident.equals(pacingScreen)) {
                modes.addAll(sourceList);
            }
        }
        return formatSupportedModesTooltip(name, modes, isVietnameseUi());
    }

    static String formatSupportedModesTooltip(String displayName, List<ModeSpec> modes, boolean vietnamese) {
        if (modes == null || modes.isEmpty()) return "";
        var grouped = new java.util.TreeMap<Long, List<Float>>((a, b) -> {
            int aw = (int) (a >>> 32), ah = (int) (a & 0xFFFFFFFFL);
            int bw = (int) (b >>> 32), bh = (int) (b & 0xFFFFFFFFL);
            int byArea = Long.compare((long) bw * bh, (long) aw * ah);
            if (byArea != 0) return byArea;
            int byW = Integer.compare(bw, aw);
            return byW != 0 ? byW : Integer.compare(bh, ah);
        });
        for (ModeSpec mode : modes) {
            if (mode == null || mode.width() <= 0 || mode.height() <= 0
                    || !Float.isFinite(mode.hz()) || mode.hz() <= 0f) continue;
            long key = (((long) mode.width()) << 32) | (mode.height() & 0xFFFFFFFFL);
            var rates = grouped.computeIfAbsent(key, k -> new ArrayList<>());
            boolean dup = false;
            for (float existing : rates) {
                if (Math.abs(existing - mode.hz()) < 0.05f) {
                    dup = true;
                    break;
                }
            }
            if (!dup) rates.add(mode.hz());
        }
        if (grouped.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        String title = displayName == null ? "" : displayName.trim();
        if (!title.isEmpty()) sb.append(title).append("\n\n");
        sb.append(vietnamese ? "Chế độ màn hình hỗ trợ" : "Supported display modes").append("\n\n");
        boolean firstLine = true;
        for (var entry : grouped.entrySet()) {
            long key = entry.getKey();
            int w = (int) (key >>> 32);
            int h = (int) (key & 0xFFFFFFFFL);
            var rates = entry.getValue();
            java.util.Collections.sort(rates);
            if (!firstLine) sb.append('\n');
            firstLine = false;
            sb.append(w).append(" × ").append(h).append(": ");
            for (int i = 0; i < rates.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(RefreshRateMonitor.hz(rates.get(i)));
            }
            sb.append(" Hz");
        }
        return sb.toString();
    }

    private void render() {
        if (host.isFinishing() || host.isDestroyed() || displays == null) return;
        Bundle state = app.shizuku.snapshot();
        autoApply.setChecked(module.autoApply());
        refreshDexScreenOff();

        Display[] androidDisplays;
        try {
            androidDisplays = host.getSystemService(DisplayManager.class).getDisplays();
        } catch (Exception ignored) {
            androidDisplays = new Display[0];
        }
        var shizukuScreens = RefreshRateMonitor.screens(state);
        var shizukuIdsSeen = new java.util.HashSet<Integer>();

        available = new ArrayList<>();
        for (Bundle screen : shizukuScreens) {
            int sid = screen.getInt("id", -1);
            shizukuIdsSeen.add(sid);
            if (RefreshRateMonitor.external(screen) || screen.getInt("type") == DisplayDetectionManager.VIRTUAL) {
                available.add(screen);
            }
        }
        // Include displays reported by Android DisplayManager that Shizuku has not enumerated yet (read-only).
        if (androidDisplays != null) {
            for (Display d : androidDisplays) {
                if (d == null || !d.isValid() || d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
                if (!shizukuIdsSeen.contains(d.getDisplayId())) {
                    available.add(RefreshRateMonitor.androidReadOnlyBundle(d));
                }
            }
        }
        for (Bundle screen : shizukuScreens) {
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
        boolean inventoryTransientEmpty = available.isEmpty() && !lastNonEmptyAvailable.isEmpty()
                && app.shizuku.connected();
        displayReconnecting = inventoryTransientEmpty || state.getBoolean("recovering");
        if (inventoryTransientEmpty) {
            available = new ArrayList<>(lastNonEmptyAvailable);
        } else if (!available.isEmpty()) {
            lastNonEmptyAvailable = new ArrayList<>(available);
        }
        var keys = new ArrayList<String>(available.size());
        for (Bundle b : available) keys.add(displayIdentity(b));
        int index = Math.max(0, RefreshRateMonitor.resolvePreferredIndex(keys, displayPreference));
        String newFingerprint = available.stream()
                .map(b -> displayIdentity(b) + "/" + b.getInt("id") + "/" + b.getString("name") + "/" + b.getString("source", ""))
                .collect(java.util.stream.Collectors.joining(";"));
        showDisplay(available.isEmpty() ? null : available.get(index));
        if (!fingerprint.equals(newFingerprint) || displays.getAdapter() == null) {
            fingerprint = newFingerprint;
            syncing = true;
            var labels = available.stream().map(b -> {
                String n = b.getString("name", "");
                if ("ANDROID_READONLY".equals(b.getString("source"))) {
                    return n + (isVietnameseUi() ? " (chỉ đọc)" : " (read-only)");
                }
                return n;
            }).collect(java.util.stream.Collectors.toList());
            bindDisplaySpinner(labels, index);
            syncing = false;
        }
        renderExternal();
        var warnings = new ArrayList<String>();
        if (!FloatingWidgetService.running) {
            warnings.add(host.getString(R.string.display_background_stopped));
        }
        if (!app.shizuku.connected() || !state.getBoolean("journal")) {
            warnings.add(app.shizuku.label());
        } else if (displayReconnecting) {
            warnings.add(host.getString(R.string.display_reconnecting));
        }
        if (warnings.isEmpty()) {
            connectionWarning.setVisibility(View.GONE);
            connectionWarning.setText("");
        } else {
            connectionWarning.setText(String.join(" · ", warnings));
            connectionWarning.setVisibility(View.VISIBLE);
        }
        if (status != null) {
            status.setText("");
            status.setVisibility(View.GONE);
        }
        renderConfirmation();
    }

    private void bindDisplaySpinner(List<String> labels, int index) {
        displayLabels = labels.isEmpty() ? java.util.Collections.singletonList("—") : new ArrayList<>(labels);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(panelContext, android.R.layout.simple_spinner_item, displayLabels) {
            @Override public View getView(int position, View convertView, android.view.ViewGroup parent) {
                View view = super.getView(position, convertView, parent);
                if (view instanceof TextView tv) {
                    tv.setTextSize(16);
                    tv.setSingleLine(true);
                    tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    tv.setTextColor(panelDark ? Color.WHITE : Color.BLACK);
                    tv.setPadding(Ui.dp(panelContext, 2), Ui.dp(panelContext, 8),
                            Ui.dp(panelContext, 2), Ui.dp(panelContext, 8));
                }
                return view;
            }

            @Override public View getDropDownView(int position, View convertView, android.view.ViewGroup parent) {
                View view = super.getDropDownView(position, convertView, parent);
                if (view instanceof TextView tv) {
                    tv.setPadding(Ui.dp(panelContext, 14), Ui.dp(panelContext, 12),
                            Ui.dp(panelContext, 14), Ui.dp(panelContext, 12));
                }
                return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        int clamped = displayLabels.isEmpty() ? 0 : Math.max(0, Math.min(index, displayLabels.size() - 1));
        spinnerLastPos.put(displays, clamped);
        displays.setAdapter(adapter);
        displays.setSelection(clamped, false);
    }

    static boolean isValidFpsText(String raw) {
        if (raw == null) return false;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || "--".equals(trimmed) || "—".equals(trimmed)
                || trimmed.startsWith("--") || trimmed.startsWith("—")) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isDigit(trimmed.charAt(i))) return true;
        }
        return false;
    }

    private void setSelectedFpsText(String text) {
        String safe = isValidFpsText(text) ? text.trim() : "";
        currentFpsText = safe;
        if (fpsText == null) return;
        if (safe.isEmpty()) {
            if (fpsText.getVisibility() != View.GONE) fpsText.setVisibility(View.GONE);
            if (fpsText.getText().length() > 0) fpsText.setText("");
        } else {
            if (!safe.equals(fpsText.getText().toString())) fpsText.setText(safe);
            if (fpsText.getVisibility() != View.VISIBLE) fpsText.setVisibility(View.VISIBLE);
        }
    }

    static int roundDisplayFps(double fps) {
        if (!Double.isFinite(fps) || fps <= 0) return 0;
        double base = Math.floor(fps);
        double frac = fps - base;
        return (int) (frac > 0.6 + 1e-6 ? base + 1.0 : base);
    }

    static String formatVirtualFps(String raw) {
        if (!isValidFpsText(raw)) return "";
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("([0-9]+(?:[.,][0-9]+)?)").matcher(raw.trim());
        if (!matcher.find()) return "";
        try {
            double val = Double.parseDouble(matcher.group(1).replace(',', '.'));
            int rounded = roundDisplayFps(val);
            return rounded > 0 ? rounded + " FPS" : "";
        } catch (NumberFormatException ignored) {
            return "";
        }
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
        String prevIdentity = currentSelectedIdentity();
        boolean prevVirtual = virtualSelected;
        String nextIdentity = choice == null ? "" : displayIdentity(choice);
        boolean switched = (virtual != prevVirtual) || (!virtual && !prevIdentity.equals(nextIdentity));
        if (switched) {
            localFps = Double.NaN;
            localFpsAt = 0;
            measuringId = -1;
            app.diagnostics.clearFps();
            setSelectedFpsText("");
        }
        if (virtual != virtualSelected) {
            if (virtual) {
                externalHz.setText("");
                setSelectedFpsText("");
                signalHz.setText("");
                externalInfo.setText("");
            }
        }
        virtualSelected = virtual;
        selected = virtualSelected ? null : choice;
        app.diagnostics.recordSelected(selected == null ? (virtualSelected ? DEX_WEB_DISPLAY : "") : displayIdentity(selected));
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

    private void renderExternal() {
        var state = app.shizuku.snapshot();
        if (readOnlyWarning != null) {
            if (selected != null && !selected.getBoolean("identityVerified", true)) {
                readOnlyWarning.setText((isVietnameseUi() ? "Chế độ chỉ đọc · " : "Read-only · ")
                        + selected.getString("identityReason", "Unverified identity"));
                readOnlyWarning.setVisibility(View.VISIBLE);
            } else {
                readOnlyWarning.setVisibility(View.GONE);
                readOnlyWarning.setText("");
            }
        }
        if (selected == null && !virtualSelected) {
            signalHz.setText(host.getString(R.string.display_signal_missing));
            externalInfo.setText(host.getString(R.string.display_external_missing));
        } else if (selected != null) {
            String androidHz = RefreshRateMonitor.hz(selected.getFloat("reported")) + " Hz";
            ModeSpec composer = ModeSpec.tryParse(selected.getString("composerTiming", ""));
            ModeSpec sfTiming = ModeSpec.tryParse(selected.getString("pacingTiming", ""));
            ModeSpec physicalSignal = composer != null ? composer : sfTiming;
            signalHz.setText((host.getString(R.string.display_signal_prefix) + " ") + (physicalSignal == null
                    ? androidHz : RefreshRateMonitor.hz(physicalSignal.hz()) + " Hz"));
            boolean wireless = selected.getInt("type") == DisplayDetectionManager.WIFI;
            String modeLabel = wireless
                    ? (host.getString(R.string.display_virtual_mode) + " ")
                    : (physicalSignal != null
                            ? (isVietnameseUi() ? "Tín hiệu vật lý · " : "Physical signal · ")
                            : (isVietnameseUi() ? "Mode Android · " : "Android mode · "));
            String activeModeText = physicalSignal != null
                    ? physicalSignal.width() + " × " + physicalSignal.height() + " @ " + RefreshRateMonitor.hz(physicalSignal.hz()) + " Hz"
                    : RefreshRateMonitor.resolution(RefreshRateMonitor.active(selected));
            externalInfo.setText(localizedTransport(selected) + "\n"
                    + modeLabel + activeModeText
                    + host.getString(R.string.display_logical_prefix) + selected.getInt("width") + " × " + selected.getInt("height"));
        }
        boolean activeHighRefresh = DisplayModule.isHighRefreshToggleOn(state);
        boolean hideHighRefreshSwitch = virtualSelected || internalDexSelected() || phoneSelected()
                || (selected != null && selected.getInt("type") == DisplayDetectionManager.WIFI);
        if (samsungRefreshSwitch != null) {
            samsungRefreshSwitch.setVisibility(hideHighRefreshSwitch ? View.GONE : View.VISIBLE);
            setSamsungSwitchChecked(activeHighRefresh);
            samsungRefreshSwitch.setEnabled(!toggleBusy && !displayReconnecting && module.canToggle(selected));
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
        renderPacing(state);
    }

    private void setSamsungSwitchChecked(boolean checked) {
        samsungSwitchExpected = checked;
        if (samsungRefreshSwitch == null || samsungRefreshSwitch.isChecked() == checked) return;
        boolean wasSyncing = syncing;
        syncing = true;
        samsungRefreshSwitch.setChecked(checked);
        syncing = wasSyncing;
    }

    private boolean isVietnameseUi() {
        var locale = com.dexadvanced.notifications.AppLocales.localizedContext(host)
                .getResources().getConfiguration().getLocales().get(0);
        return locale != null && "vi".equalsIgnoreCase(locale.getLanguage());
    }

    private void renderMeasuredRate() {
        handler.removeCallbacks(readFrameRate);
        if (virtualSelected) {
            setSelectedFpsText(formatVirtualFps(externalHz == null ? "" : externalHz.getText().toString()));
            return;
        }
        int target = selected == null ? -1 : selected.getInt("id");
        long now = android.os.SystemClock.elapsedRealtime();
        double fps = target >= 0 && target == measuringId && now - localFpsAt < 1800
                ? localFps : Double.NaN;
        int rounded = Double.isFinite(fps) && fps > 0 ? roundDisplayFps(fps) : 0;
        String text = rounded > 0 ? rounded + " FPS" : "";
        externalHz.setText(text);
        setSelectedFpsText(text);
        if (visible) handler.postDelayed(readFrameRate, 400);
    }

    private boolean canShowDialog(long expectedViewGen) {
        if (expectedViewGen != viewGeneration || !visible) return false;
        if (host.isFinishing() || host.isDestroyed()) return false;
        if (page == null || !page.isAttachedToWindow() || page.getWindowToken() == null) return false;
        Display d = host.getDisplay();
        return d != null && d.isValid();
    }

    private Context dialogContext() {
        return new ContextThemeWrapper(host, R.style.Theme_Dex);
    }

    private void showSafeDialog(MaterialAlertDialogBuilder builder, long expectedViewGen, Runnable onUnavailable) {
        if (!canShowDialog(expectedViewGen)) {
            onUnavailable.run();
            return;
        }
        try {
            builder.show();
        } catch (android.view.WindowManager.BadTokenException | android.view.WindowManager.InvalidDisplayException e) {
            app.diagnostics.log("dialog.show failed · " + e.getClass().getSimpleName());
            onUnavailable.run();
            if (visible && !host.isDestroyed() && !host.isFinishing()) {
                Toast.makeText(host, isVietnameseUi()
                        ? "Không thể mở hộp thoại xác nhận; hãy thử lại"
                        : "Unable to open confirmation dialog; please try again", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void onSamsungSwitchChanged(boolean desired) {
        if (syncing || desired == samsungSwitchExpected) return;
        Bundle state = app.shizuku.snapshot();
        boolean currentActive = DisplayModule.isHighRefreshToggleOn(state);
        if (toggleBusy || displayReconnecting || !module.canToggle(selected)) {
            setSamsungSwitchChecked(currentActive);
            return;
        }
        boolean externalOwned = "EXTERNAL".equals(state.getString("highRefreshOwnership"));
        final long vGen = viewGeneration;
        if (!desired && currentActive && externalOwned) {
            String backendName = localizedBackendName(state.getString("highRefreshBackend", "UNKNOWN"));
            if ("READ_ONLY".equals(state.getString("highRefreshCapability"))) {
                setSamsungSwitchChecked(true);
                showSafeDialog(new MaterialAlertDialogBuilder(dialogContext())
                        .setTitle(R.string.display_high_refresh_external_confirm_title)
                        .setMessage(host.getString(R.string.display_high_refresh_readonly_notice, backendName))
                        .setPositiveButton(android.R.string.ok, null), vGen,
                        () -> setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot())));
                return;
            }
            toggleDialogConfirmed = false;
            setSamsungSwitchChecked(true);
            showSafeDialog(new MaterialAlertDialogBuilder(dialogContext())
                    .setTitle(R.string.display_high_refresh_external_confirm_title)
                    .setMessage(host.getString(R.string.display_high_refresh_external_confirm_body, backendName))
                    .setNegativeButton(R.string.display_cancel, (d, w) -> setSamsungSwitchChecked(
                            DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot())))
                    .setPositiveButton(R.string.display_high_refresh_external_confirm_action, (dialog, which) -> {
                        toggleDialogConfirmed = true;
                        if (vGen == viewGeneration && visible && !host.isDestroyed()) {
                            executeSamsungToggle(false);
                        } else {
                            setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot()));
                        }
                    })
                    .setOnDismissListener(d -> {
                        if (!toggleDialogConfirmed && !toggleBusy) {
                            setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot()));
                        }
                    }), vGen,
                    () -> setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot())));
            return;
        }
        executeSamsungToggle(desired);
    }

    private void executeSamsungToggle(boolean desiredEnabled) {
        if (toggleBusy) {
            setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot()));
            return;
        }
        final long vGen = viewGeneration;
        final long token = ++toggleRequestToken;
        toggleBusy = true;
        if (samsungRefreshSwitch != null) samsungRefreshSwitch.setEnabled(false);
        module.setHighRefresh(host, selected, desiredEnabled, result -> {
            if (token == toggleRequestToken) toggleBusy = false;
            if (vGen != viewGeneration || !visible || host.isDestroyed()) return;
            setSamsungSwitchChecked(DisplayModule.isHighRefreshToggleOn(app.shizuku.snapshot()));
            if (!result.getBoolean("noop") && !result.getBoolean("ok")) {
                completed(result);
            }
            render();
        });
    }

    private void renderPacing(Bundle state) {
        if (pacingStatus != null) {
            pacingStatus.setText("");
            pacingStatus.setVisibility(View.GONE);
        }
        if (internalDexSelected()) {
            pacingScreen = "";
            pacingKey = null;
            allPhysicalModes = new ArrayList<>();
            lastPhysicalMatch = null;
            selectedPhysW = 0;
            selectedPhysH = 0;
            renderInternalDexInfo();
            updatePhonePacingWarning(state);
            return;
        }
        String screen = selected == null ? "" : displayIdentity(selected);
        if (!screen.equals(pacingScreen)) {
            pacingScreen = screen;
            pacingKey = null;
            allPhysicalModes = new ArrayList<>();
            lastPhysicalMatch = null;
            selectedPhysW = 0;
            selectedPhysH = 0;
            draftRateMode = null;
            draftRateIdentity = "";
            hasDraftRateSelection = false;
            setPacingChoices(List.of(), null, null);
        }
        boolean phone = phoneSelected();
        phoneSizeBox.setVisibility(phone ? View.VISIBLE : View.GONE);
        boolean verifiedExternal = selected != null && (phone
                || (selected.getBoolean("identityVerified", true)
                && !selected.getBoolean("isVirtual", false)
                && !"ANDROID_READONLY".equals(selected.getString("source"))));
        boolean supported = selected != null && !displayReconnecting && verifiedExternal
                && app.shizuku.connected() && state.getBoolean("journal")
                && (phone || selected.getInt("type") == DisplayDetectionManager.EXTERNAL
                && (state.getBoolean("dex")
                || selected.getString("identity", "").equals(state.getString("samsungTarget", ""))
                || state.getBoolean("highRefreshExternal")
                || DisplayModule.isHighRefreshToggleOn(state)
                || state.getBoolean("legacyPacingSupported")));
        if (!supported) {
            pacingKey = null;
            if (!pacingChoices.isEmpty() || pacingRate.getAdapter() == null) {
                setPacingChoices(List.of(), null, null);
            }
            setPacingEnabled(state);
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
        return new PacingKey(selected == null ? "" : displayIdentity(selected), fingerprint,
                selected.getString("pacingTiming", androidMode == null ? "" : androidMode.encode()),
                selected.getString("composerTiming", ""), state.getString("samsungTarget", ""),
                state.getString("confirmed", ""), state.getInt("pacingRate"),
                state.getString("activePhoneTiming", ""), state.getBoolean("legacyPacingSupported"),
                state.getBoolean("highRefreshExternal"), state.getString("pacingOwnership", "NONE"));
    }

    private void onPacingRateDraftChanged() {
        ModeSpec picked = selectedPacing();
        String ident = currentSelectedIdentity();
        if (picked != null && !ident.isEmpty()) {
            draftRateMode = picked;
            draftRateIdentity = ident;
            hasDraftRateSelection = true;
        }
        setPacingEnabled(app.shizuku.snapshot());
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
        List<ModeSpec> safeChoices = choices == null ? List.of() : choices;
        pacingChoices = safeChoices;
        pacingActive = DisplayOptions.pickerMode(safeChoices, active, null);
        boolean phone = phoneSelected();
        if (!phone) {
            allPhysicalModes = safeChoices.isEmpty() ? new ArrayList<>() : new ArrayList<>(safeChoices);
            if (safeChoices.isEmpty() || internalDexSelected()) {
                pacingSizes = List.of();
                pacingRates = List.of();
                lastPhysicalMatch = null;
                selectedPhysW = 0;
                selectedPhysH = 0;
                syncing = true;
                data(pacingSize, List.of(), 0);
                data(pacingRate, List.of(), 0);
                syncing = false;
                setPacingEnabled(app.shizuku.snapshot());
                return;
            }
            ModeSpec fixedSize = pacingActive != null ? dimensions(pacingActive) : dimensions(safeChoices.get(0));
            pacingSizes = List.of(fixedSize);
            syncing = true;
            data(pacingSize, List.of(fixedSize.width() + " × " + fixedSize.height()), 0);
            syncing = false;
            boolean keepDraft = draft != null || (hasDraftRateSelection && currentSelectedIdentity().equals(draftRateIdentity));
            syncRateChoicesForSelectedScale(keepDraft, draft);
            return;
        }
        ModeSpec preferred = DisplayOptions.pickerMode(safeChoices, active, draft);
        pacingSizes = safeChoices.stream().map(DisplayPanel::dimensions).distinct()
                .collect(java.util.stream.Collectors.toList());
        int size = preferred == null ? 0 : Math.max(0, pacingSizes.indexOf(dimensions(preferred)));
        syncing = true;
        data(pacingSize, pacingSizes.stream().map(m -> m.width() + " × " + m.height())
                .collect(java.util.stream.Collectors.toList()), size);
        syncing = false;
        updatePacingRates(preferred);
    }

    private void syncRateChoicesForSelectedScale(boolean preserveDraftHz, ModeSpec explicitDraft) {
        if (phoneSelected() || internalDexSelected() || allPhysicalModes.isEmpty()) return;
        DexScaleController.Info curScale = currentExternalScaleInfo();
        int rawReqW = 0, rawReqH = 0;
        if (scaleSize != null) {
            int sIdx = scaleSize.getSelectedItemPosition();
            if (sIdx >= 0 && sIdx < scaleSizeOptions.size()) {
                rawReqW = scaleSizeOptions.get(sIdx).width();
                rawReqH = scaleSizeOptions.get(sIdx).height();
            }
        }
        ModeSpec curTiming = pacingActive;
        if (curTiming == null && selected != null) {
            curTiming = ModeSpec.tryParse(selected.getString("pacingTiming", ""));
            if (curTiming == null) curTiming = ModeSpec.tryParse(selected.getString("composerTiming", ""));
        }
        int curPhysW = curTiming != null ? curTiming.width() : 0;
        int curPhysH = curTiming != null ? curTiming.height() : 0;
        int initW = curScale != null && curScale.initWidth() > 0 ? curScale.initWidth() : curPhysW;
        int initH = curScale != null && curScale.initHeight() > 0 ? curScale.initHeight() : curPhysH;
        // When scaleSizeOptions has not been populated yet, reflect current logical base size if customized.
        if (rawReqW <= 0 && rawReqH <= 0 && curScale != null && curScale.customSize() && scaleSizeOptions.isEmpty()) {
            rawReqW = curScale.baseWidth();
            rawReqH = curScale.baseHeight();
        }
        int[] effectiveLogical = PhysicalModeMatcher.resolveLogicalSize(rawReqW, rawReqH, curPhysW, curPhysH, initW, initH);
        PhysicalModeMatcher.ResolutionMatch match = PhysicalModeMatcher.resolve(
                effectiveLogical[0], effectiveLogical[1], curPhysW, curPhysH, initW, initH, allPhysicalModes);
        lastPhysicalMatch = match;
        selectedPhysW = match.physicalWidth();
        selectedPhysH = match.physicalHeight();
        app.diagnostics.recordMatch(effectiveLogical[0], effectiveLogical[1], match);

        pacingRates = PhysicalModeMatcher.ratesForPhysical(allPhysicalModes, selectedPhysW, selectedPhysH);
        ModeSpec preferredHz = null;
        if (explicitDraft != null) {
            preferredHz = explicitDraft;
        } else if (preserveDraftHz && hasDraftRateSelection && currentSelectedIdentity().equals(draftRateIdentity)) {
            preferredHz = draftRateMode;
        } else if (preserveDraftHz) {
            preferredHz = selectedPacing();
        } else if (pacingActive != null && selectedPhysW == pacingActive.width() && selectedPhysH == pacingActive.height()) {
            // Preserve the currently active physical Hz on initial load when matched physical equals active physical.
            preferredHz = pacingActive;
        }
        ModeSpec picked = PhysicalModeMatcher.chooseRate(pacingRates, preferredHz, pacingActive);
        int index = picked == null ? 0 : Math.max(0, pacingRates.indexOf(picked));
        String defaultLabel = host.getString(R.string.display_scale_default);
        syncing = true;
        data(pacingRate, pacingRates.stream().map(mode -> DisplayOptions.rateLabel(mode.hz(), defaultLabel))
                .collect(java.util.stream.Collectors.toList()), index);
        syncing = false;
        setPacingEnabled(app.shizuku.snapshot());
    }

    private void updatePacingRates() {
        ModeSpec prev = selectedPacing();
        updatePacingRates(prev);
        if (phoneSelected()) {
            onPacingRateDraftChanged();
        }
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
        boolean ready = !pacingBusy && !confirmationVisible && !windowChanging(state) && !displayReconnecting;
        boolean verifiedExternal = selected != null
                && selected.getBoolean("identityVerified", true)
                && !selected.getBoolean("isVirtual", false)
                && !"ANDROID_READONLY".equals(selected.getString("source"));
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
        boolean externalScaleAvailable = !phone && verifiedExternal && scale != null && app.shizuku.connected();
        if (pacingApply != null) {
            pacingApply.setEnabled((idle && selectedPacing() != null) || (ready && externalScaleAvailable));
        }
        if (scaleSize != null) scaleSize.setEnabled(ready && externalScaleAvailable && scaleSizeOptions.size() > 1);
        if (scaleRatio != null) scaleRatio.setEnabled(ready && externalScaleAvailable && scaleRatioOptions.size() > 1);
        if (scaleDensity != null) {
            scaleDensity.setEnabled(phone || (ready && externalScaleAvailable && scaleDensityOptions.size() > 1));
        }
        if (phoneRatioSpinner != null) {
            phoneRatioSpinner.setEnabled(phone);
        }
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
        scaleDensity.setVisibility(View.VISIBLE);
        densityLabel.setText(host.getString(R.string.display_scale_density));
        densityLabel.setLabelFor(scaleDensity.getId());
        if (phone) {
            scaleFingerprint = "";
            hasDraftScaleSelection = false;
            renderPhoneDisplayInfo();
            setPacingEnabled(state);
            return;
        }
        if (!visibleScale) {
            setPacingEnabled(state);
            return;
        }
        String identity = selected.getString("identity", "");
        String stableKey = identity.isEmpty() ? String.valueOf(selected.getInt("id")) : identity;
        boolean switchedDisplay = !stableKey.equals(scaleDisplayIdentity);
        if (switchedDisplay) {
            scaleDisplayIdentity = stableKey;
            hasDraftScaleSelection = false;
            scaleFingerprint = "";
        }
        String nextFingerprint = stableKey + ":" + scale.initWidth() + "x" + scale.initHeight()
                + ":" + scale.initDpi() + ":" + scale.baseWidth() + "x" + scale.baseHeight() + ":" + scale.baseDpi();
        boolean missingAdapter = scaleRatio.getAdapter() == null
                || scaleSize.getAdapter() == null
                || scaleDensity.getAdapter() == null;
        if (missingAdapter || (!hasDraftScaleSelection && !nextFingerprint.equals(scaleFingerprint))) {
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
            int customW = scale.customSize() ? scale.baseWidth() : 0;
            int customH = scale.customSize() ? scale.baseHeight() : 0;
            scaleSizeOptions = DexScaleController.sizeOptionsForRatio(
                    scale.initWidth(), scale.initHeight(), activeRatio, def, customW, customH);
            int targetSizeW = customW;
            int targetSizeH = customH;
            int targetDpi = scale.customDpi() ? scale.baseDpi() : 0;
            scaleDensityOptions = DexScaleController.densityOptions(
                    scale.initDpi(), targetSizeW, targetSizeH, targetDpi, def);
            int sizeIdx = DexScaleController.selectSizeIndex(
                    scaleSizeOptions,
                    DexScaleController.detectTier(scale.baseWidth(), scale.baseHeight(), scale.initWidth(), scale.initHeight()),
                    targetSizeW, targetSizeH, scale.initWidth(), scale.initHeight());
            selectedScaleTier = scaleSizeOptions.get(sizeIdx).tier();
            int dpiIdx = DexScaleController.selectDensityIndex(scaleDensityOptions, targetDpi);
            selectedScaleDpi = scaleDensityOptions.get(dpiIdx).density();
            syncing = true;
            data(scaleRatio, scaleRatioOptions.stream().map(r -> r.label(def, scale.initWidth(), scale.initHeight()))
                    .collect(java.util.stream.Collectors.toList()), ratioIdx);
            data(scaleSize, scaleSizeOptions.stream().map(DexScaleController.SizeOption::label)
                    .collect(java.util.stream.Collectors.toList()), sizeIdx);
            data(scaleDensity, scaleDensityOptions.stream().map(DexScaleController.DensityOption::label)
                    .collect(java.util.stream.Collectors.toList()), dpiIdx);
            syncing = false;
            if (!allPhysicalModes.isEmpty() && !internalDexSelected()) {
                syncRateChoicesForSelectedScale(true, null);
                return;
            }
        }
        setPacingEnabled(state);
    }

    private void renderPhoneDisplayInfo() {
        ModeSpec active = ModeSpec.parse(selected.getString("pacingTiming", ""));
        if (active == null) active = ModeSpec.of(RefreshRateMonitor.active(selected));
        String ratio = active == null ? "" : DexScaleController.simplifiedRatio(active.width(), active.height());
        if (phoneRatioSpinner != null) {
            setReadOnlyValue(phoneRatioSpinner, ratio.isEmpty() ? "—" : ratio);
        }

        var metrics = new DisplayMetrics();
        Display display = RefreshRateMonitor.display(host.getApplicationContext(), Display.DEFAULT_DISPLAY);
        int dpi = 0;
        if (display != null && display.isValid()) {
            display.getRealMetrics(metrics);
            dpi = metrics.densityDpi;
        }
        if (scaleDensity != null) {
            setReadOnlyValue(scaleDensity, dpi > 0 ? host.getString(R.string.display_current_dpi, dpi) : "—");
        }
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
            boolean wasSyncing = syncing;
            syncing = true;
            data(spinner, List.of(label), 0);
            syncing = wasSyncing;
        }
    }

    private void onScaleRatioChanged() {
        DexScaleController.Info scale = currentExternalScaleInfo();
        if (scale == null || scaleRatioOptions.isEmpty()) return;
        int ratioIdx = scaleRatio.getSelectedItemPosition();
        if (ratioIdx < 0 || ratioIdx >= scaleRatioOptions.size()) return;
        if (ratioIdx == lastScaleRatioPos) return;
        lastScaleRatioPos = ratioIdx;
        hasDraftScaleSelection = true;

        DexScaleController.AspectRatio chosenRatio = scaleRatioOptions.get(ratioIdx);
        String def = host.getString(R.string.display_scale_default);
        scaleSizeOptions = DexScaleController.sizeOptionsForRatio(
                scale.initWidth(), scale.initHeight(), chosenRatio, def, 0, 0);
        int pickIdx = DexScaleController.selectSizeIndex(
                scaleSizeOptions, selectedScaleTier, -1, -1, scale.initWidth(), scale.initHeight());
        DexScaleController.SizeOption picked = scaleSizeOptions.get(pickIdx);
        if (picked.tier() != DexScaleController.ResolutionTier.DEFAULT
                && picked.tier() != DexScaleController.ResolutionTier.CUSTOM) {
            selectedScaleTier = picked.tier();
        }
        // Preserve the user's selected DPI unchanged when switching aspect ratio.
        syncing = true;
        data(scaleSize, scaleSizeOptions.stream().map(DexScaleController.SizeOption::label)
                .collect(java.util.stream.Collectors.toList()), pickIdx);
        syncing = false;
        syncRateChoicesForSelectedScale(true, null);
    }

    private void onScaleSizeChanged() {
        if (scaleSizeOptions.isEmpty()) return;
        int sIdx = scaleSize.getSelectedItemPosition();
        if (sIdx < 0 || sIdx >= scaleSizeOptions.size()) return;
        hasDraftScaleSelection = true;
        selectedScaleTier = scaleSizeOptions.get(sIdx).tier();
        // DPI list is unified across all resolutions; do not alter ratio or DPI when changing resolution.
        syncRateChoicesForSelectedScale(true, null);
    }

    private void onScaleDensityChanged() {
        if (phoneSelected() || scaleDensityOptions.isEmpty() || scaleDensity == null) return;
        int dIdx = scaleDensity.getSelectedItemPosition();
        if (dIdx < 0 || dIdx >= scaleDensityOptions.size()) return;
        hasDraftScaleSelection = true;
        selectedScaleDpi = scaleDensityOptions.get(dIdx).density();
        // Do not alter resolution or ratio when changing DPI.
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
        int rawReqW = 0, rawReqH = 0, reqDpi = 0;
        int sIdx = scaleSize.getSelectedItemPosition();
        if (sIdx >= 0 && sIdx < scaleSizeOptions.size()) {
            rawReqW = scaleSizeOptions.get(sIdx).width();
            rawReqH = scaleSizeOptions.get(sIdx).height();
        }
        int dIdx = scaleDensity.getSelectedItemPosition();
        if (dIdx >= 0 && dIdx < scaleDensityOptions.size()) {
            reqDpi = scaleDensityOptions.get(dIdx).density();
        }
        boolean sizeChanged = curScale != null && ((rawReqW > 0 && rawReqH > 0)
                ? (curScale.baseWidth() != rawReqW || curScale.baseHeight() != rawReqH)
                : curScale.customSize());
        boolean dpiChanged = curScale != null && (reqDpi > 0
                ? (curScale.baseDpi() != reqDpi)
                : curScale.customDpi());
        boolean scaleChanged = sizeChanged || dpiChanged;

        boolean hzAvailable = pacingKey != null && hzChoice != null;
        if (!hzAvailable || pacingActive == null || allPhysicalModes.isEmpty()) {
            boolean hzChangedLegacy = hzAvailable && !hzChoice.near(pacingActive);
            boolean needForceLegacy = hzAvailable && app.shizuku.snapshot().getInt("pacingRate") <= 0;
            if (hzChangedLegacy || (!scaleChanged && needForceLegacy)) {
                app.diagnostics.recordTransaction("legacy-pacing mode=" + hzChoice.encode()
                        + " scaleChanged=" + scaleChanged + " req=" + rawReqW + "x" + rawReqH + " dpi=" + reqDpi);
                requestPacing(hzChoice.encode(), scaleChanged, rawReqW, rawReqH, reqDpi);
            } else {
                app.diagnostics.recordTransaction("legacy-scale-only req=" + rawReqW + "x" + rawReqH + " dpi=" + reqDpi);
                applyDexScale(false);
            }
            return;
        }

        // Wired DeX with verified physical mode list: link physical timing and logical scaling.
        int curPhysW = pacingActive.width();
        int curPhysH = pacingActive.height();
        int initW = curScale != null ? curScale.initWidth() : curPhysW;
        int initH = curScale != null ? curScale.initHeight() : curPhysH;
        int[] effectiveLogical = PhysicalModeMatcher.resolveLogicalSize(rawReqW, rawReqH, curPhysW, curPhysH, initW, initH);
        int effectiveLogW = effectiveLogical[0];
        int effectiveLogH = effectiveLogical[1];
        PhysicalModeMatcher.ResolutionMatch match = PhysicalModeMatcher.resolve(
                effectiveLogW, effectiveLogH, curPhysW, curPhysH, initW, initH, allPhysicalModes);
        lastPhysicalMatch = match;
        selectedPhysW = match.physicalWidth();
        selectedPhysH = match.physicalHeight();
        app.diagnostics.recordMatch(effectiveLogW, effectiveLogH, match);

        boolean physResChanged = hzChoice.width() != curPhysW || hzChoice.height() != curPhysH;
        boolean hzChanged = Math.abs(hzChoice.hz() - pacingActive.hz()) >= 0.05f;
        boolean physicalModeChanged = physResChanged || hzChanged;
        boolean needForcePacing = app.shizuku.snapshot().getInt("pacingRate") <= 0;

        if (!physicalModeChanged && !(!scaleChanged && needForcePacing)) {
            // DPI-only or logical-only (matched physical mode unchanged): avoid Qualcomm reconnect.
            app.diagnostics.recordTransaction("scale-only phys=" + curPhysW + "x" + curPhysH
                    + "@" + pacingActive.hz() + " log=" + effectiveLogW + "x" + effectiveLogH
                    + " dpi=" + reqDpi + " dpiChanged=" + dpiChanged + " sizeChanged=" + sizeChanged);
            applyDexScale(false);
            return;
        }

        if (hzChanged && !physResChanged && !sizeChanged && !dpiChanged) {
            // Hz-only: preserve logical size, aspect ratio and DPI untouched.
            app.diagnostics.recordTransaction("hz-only mode=" + hzChoice.encode());
            requestPacing(hzChoice.encode(), false, 0, 0, 0);
            return;
        }

        // Physical resolution changed (even at same Hz) or combined physical + logical/DPI.
        // Clear WM forced size override (0, 0) when logical equals matched physical so DeX never shrinks.
        boolean exactMatch = match.matchesLogical(effectiveLogW, effectiveLogH);
        int scaleW = exactMatch ? 0 : effectiveLogW;
        int scaleH = exactMatch ? 0 : effectiveLogH;
        boolean alsoScale = dpiChanged || !exactMatch || (curScale != null && curScale.customSize());
        app.diagnostics.recordTransaction("combined mode=" + hzChoice.encode()
                + " physResChanged=" + physResChanged + " hzChanged=" + hzChanged
                + " log=" + effectiveLogW + "x" + effectiveLogH + " exact=" + exactMatch
                + " alsoScale=" + alsoScale + " scaleReq=" + scaleW + "x" + scaleH + " dpi=" + reqDpi);
        requestPacing(hzChoice.encode(), alsoScale, scaleW, scaleH, reqDpi);
    }

    private void restoreDisplayDefaults() {
        if (selected == null) return;
        if (phoneSelected()) requestPacing("");
        else applyDexScale(true);
    }

    private String currentSelectedIdentity() {
        return selected == null ? "" : selected.getString("identity", "");
    }

    static int resolveDisplayIdByIdentity(Bundle statusSnapshot, String identity) {
        if (statusSnapshot == null || identity == null || identity.isEmpty()) return 0;
        for (Bundle screen : RefreshRateMonitor.screens(statusSnapshot)) {
            if (identity.equals(screen.getString("identity", ""))) {
                int id = screen.getInt("id", 0);
                if (id > Display.DEFAULT_DISPLAY) return id;
            }
        }
        return 0;
    }

    static Bundle combinePacingAndScaleResult(Bundle pacingResult, Bundle scaleResult) {
        Bundle combined = pacingResult == null ? new Bundle() : new Bundle(pacingResult);
        boolean pacingOk = pacingResult != null && pacingResult.getBoolean("ok");
        boolean scaleOk = scaleResult != null && scaleResult.getBoolean("ok");
        combined.putBoolean("pacingOk", pacingOk);
        combined.putBoolean("scaleOk", scaleOk);
        if (scaleResult != null) {
            for (String key : new String[]{"initWidth", "initHeight", "baseWidth", "baseHeight", "initDpi", "baseDpi"}) {
                if (scaleResult.containsKey(key)) combined.putInt(key, scaleResult.getInt(key));
            }
        }
        String pMsg = pacingResult == null ? "" : pacingResult.getString("message", "");
        String sMsg = scaleResult == null ? "" : scaleResult.getString("message", "");
        if (!sMsg.isEmpty()) {
            combined.putString("message", pMsg.isEmpty() ? sMsg : pMsg + "\n" + sMsg);
        }
        if (pacingOk && !scaleOk) {
            combined.putBoolean("ok", false);
            combined.putBoolean("partialSuccess", true);
        } else {
            combined.putBoolean("ok", pacingOk && scaleOk);
        }
        return combined;
    }

    private void scheduleSettledRefresh() {
        handler.removeCallbacks(settledRefresh);
        if (visible) handler.postDelayed(settledRefresh, 700L);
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
        final String targetIdentity = identity;
        final long vGen = viewGeneration;
        final long token = ++scaleRequestToken;
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        app.shizuku.submitWithReadback(api -> api.scaleDisplay(id, targetIdentity, reqWidth, reqHeight, reqDensity), result -> {
            if (token == scaleRequestToken) pacingBusy = false;
            app.diagnostics.recordResult(DisplayModule.Operation.SCALE, result);
            app.diagnostics.log("scale.sync ok=" + result.getBoolean("ok")
                    + " rev=" + app.shizuku.snapshotRevision()
                    + " stale=" + app.shizuku.snapshotStale());
            if (vGen != viewGeneration || !visible || host.isDestroyed()) return;
            if (targetIdentity.equals(currentSelectedIdentity())) {
                scaleFingerprint = "";
                hasDraftScaleSelection = false;
                completed(result);
                render();
                if (app.shizuku.snapshotStale()) scheduleSettledRefresh();
            }
        });
    }

    private void readPacing(PacingKey key) {
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        pacingKey = key;
        final long vGen = viewGeneration;
        final long token = ++pacingRequestToken;
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        app.shizuku.submit(api -> api.appPacing(target, null, false, ""), result -> {
            if (token == pacingRequestToken) pacingBusy = false;
            if (vGen != viewGeneration || host.isDestroyed() || !visible) {
                if (token == pacingRequestToken && key.equals(pacingKey)) pacingKey = null;
                return;
            }
            Bundle state = app.shizuku.snapshot();
            if (!key.equals(pacingKey) || selected == null || !key.equals(pacingKey(state))) {
                renderPacing(state);
                return;
            }
            boolean readOk = result.getBoolean("ok");
            String readMsg = result.getString("message", "");
            if (!readMsg.isEmpty()) app.diagnostics.log("modes.read ok=" + readOk + " " + readMsg);
            var values = result.getStringArrayList("choices");
            List<ModeSpec> choices = values == null ? List.of() : values.stream()
                    .map(ModeSpec::tryParse).filter(java.util.Objects::nonNull)
                    .collect(java.util.stream.Collectors.toList());
            if (!readOk || (choices.isEmpty() && !pacingChoices.isEmpty() && target.equals(pacingScreen))) {
                if (!readOk) completed(result);
                setPacingEnabled(state);
                return;
            }
            ModeSpec draft = hasDraftRateSelection && target.equals(draftRateIdentity)
                    ? draftRateMode : (key.equals(draftKey) ? draftMode : null);
            draftMode = null;
            draftKey = null;
            setPacingChoices(choices, ModeSpec.tryParse(result.getString("activeTiming")), draft);
            updateExternalPacingStatus(state, "EXTERNAL".equals(state.getString("pacingOwnership")));
        });
    }

    private void updateExternalPacingStatus(Bundle state, boolean foreignPacing) {
        if (pacingStatus != null) {
            pacingStatus.setText("");
            pacingStatus.setVisibility(View.GONE);
        }
    }

    private void requestPacing(String timing) {
        requestPacing(timing, false, 0, 0, 0);
    }

    private void requestPacing(String timing, boolean alsoScale, int reqW, int reqH, int reqDpi) {
        if (pacingBusy || selected == null) return;
        String target = selected.getString("identity", "");
        if (target.isEmpty()) return;
        final String targetIdentity = target;
        final long vGen = viewGeneration;
        final long token = ++pacingRequestToken;
        final Context wakeCtx = host.getApplicationContext();
        final boolean guardWired = !timing.isEmpty() && !targetIdentity.startsWith("phone:");
        pacingBusy = true;
        setPacingEnabled(app.shizuku.snapshot());
        if (!timing.isEmpty()) {
            FloatingWidgetService.start(host, FloatingWidgetService.MANUAL);
        }
        String savedPhone = app.profiles.savedPhoneTiming(app.shizuku.snapshot());
        app.shizuku.submitWithReadback(api -> {
            PhoneScreenWakeGuard.WakeResult wake = null;
            if (guardWired) {
                wake = PhoneScreenWakeGuard.INSTANCE.beginAndWake(wakeCtx);
            }
            try {
                Bundle pacingResult = api.appPacing(targetIdentity, timing, false, savedPhone);
                Bundle out;
                if (!alsoScale || !pacingResult.getBoolean("ok")) {
                    out = pacingResult;
                } else {
                    // Re-resolve logical Display ID by stable identity after pacing/reconnect before scaling.
                    int resolvedId = 0;
                    for (int attempt = 0; attempt < 10; attempt++) {
                        try {
                            resolvedId = resolveDisplayIdByIdentity(api.status(false), targetIdentity);
                        } catch (Exception ignored) {
                            resolvedId = 0;
                        }
                        if (resolvedId > Display.DEFAULT_DISPLAY) break;
                        try {
                            Thread.sleep(150L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    Bundle scaleResult = api.scaleDisplay(resolvedId, targetIdentity, reqW, reqH, reqDpi);
                    out = combinePacingAndScaleResult(pacingResult, scaleResult);
                    out.putInt("resolvedDisplayId", resolvedId);
                }
                if (wake != null && !wake.getAwake() && !wake.getWarning().isEmpty()) {
                    String cur = out.getString("message", "");
                    out.putString("message", cur.isEmpty() ? wake.getWarning() : cur + "\n" + wake.getWarning());
                }
                return out;
            } finally {
                if (guardWired) {
                    try {
                        Bundle after = api.status(false);
                        boolean activeTrial = after != null
                                && (!after.getString("token", "").isEmpty() || after.getBoolean("recovering"));
                        if (activeTrial) {
                            PhoneScreenWakeGuard.INSTANCE.updateTrialHold(wakeCtx, true);
                        }
                    } catch (Exception ignored) { }
                    PhoneScreenWakeGuard.INSTANCE.endTransaction(wakeCtx);
                }
            }
        }, result -> {
            boolean pacingOk = result.getBoolean("pacingOk", result.getBoolean("ok"));
            boolean ok = result.getBoolean("ok");
            if (timing.isEmpty() && pacingOk) app.profiles.forgetPhoneMode(targetIdentity);
            if (token == pacingRequestToken) pacingBusy = false;
            if (alsoScale && result.containsKey("scaleOk")) {
                Bundle scaleDiag = new Bundle();
                scaleDiag.putBoolean("ok", result.getBoolean("scaleOk"));
                scaleDiag.putString("message", result.getString("message", ""));
                app.diagnostics.recordResult(DisplayModule.Operation.SCALE, scaleDiag);
            }
            app.diagnostics.recordResult(DisplayModule.Operation.APP_PACING, result);
            String txOutcome = "done mode=" + timing + " ok=" + ok + " pacingOk=" + pacingOk
                    + (result.containsKey("scaleOk") ? " scaleOk=" + result.getBoolean("scaleOk") : "")
                    + (result.containsKey("resolvedDisplayId") ? " resolvedId=" + result.getInt("resolvedDisplayId") : "")
                    + " rev=" + app.shizuku.snapshotRevision()
                    + " stale=" + app.shizuku.snapshotStale();
            app.diagnostics.recordTransaction(txOutcome);
            app.diagnostics.log("pacing.sync " + txOutcome);
            if (vGen != viewGeneration || !visible || host.isDestroyed()) return;
            // Compare stable identity rather than logical Display ID so reconnect ID churn still updates UI.
            if (targetIdentity.equals(currentSelectedIdentity())) {
                if (alsoScale) {
                    scaleFingerprint = "";
                    hasDraftScaleSelection = false;
                }
                if (pacingOk) {
                    pacingKey = null;
                    draftMode = null;
                    draftKey = null;
                    if (!timing.isEmpty()) {
                        draftRateMode = null;
                        draftRateIdentity = "";
                        hasDraftRateSelection = false;
                    }
                }
                if (!ok || result.getBoolean("partialSuccess")) completed(result);
                render();
                if (pacingOk && (app.shizuku.snapshotStale() || !timing.isEmpty())) {
                    scheduleSettledRefresh();
                }
            }
        });
    }

    private void completed(Bundle result) {
        if (host.isDestroyed() || !visible || result == null) return;
        if (status != null) {
            status.setText("");
            status.setVisibility(View.GONE);
        }
        if (pacingStatus != null) {
            pacingStatus.setText("");
            pacingStatus.setVisibility(View.GONE);
        }
        boolean ok = result.getBoolean("ok");
        boolean partial = result.getBoolean("partialSuccess");
        if (ok && !partial) return;
        String message = ServiceMessageLocalizer.localize(host, result.getString("message", ""));
        if (!message.isEmpty()) Toast.makeText(host, message, Toast.LENGTH_LONG).show();
    }

    static String formatRevertCountdown(long seconds, boolean vietnamese) {
        long clamped = Math.max(0L, seconds);
        return vietnamese ? "Hoàn tác sau " + clamped + " giây" : "Reverting in " + clamped + "s";
    }

    private void renderConfirmation() {
        handler.removeCallbacks(updateConfirmation);
        var trial = module.trial();
        long now = SystemClock.elapsedRealtime();
        long left = trial == null ? 0 : trial.deadline() - now;
        if (left <= 0) {
            confirmationToken = null;
            boolean changed = confirmationVisible;
            confirmationVisible = false;
            if (confirmationTime != null) {
                confirmationTime.setVisibility(View.GONE);
                confirmationTime.setText("");
            }
            if (changed) {
                applyResponsiveButtonMode(layoutWide);
                setPacingEnabled(app.shizuku.snapshot());
            }
            return;
        }
        confirmationToken = trial.token();
        boolean changed = !confirmationVisible;
        confirmationVisible = true;
        if (changed) {
            applyResponsiveButtonMode(layoutWide);
            setPacingEnabled(app.shizuku.snapshot());
        }
        if (keepMode != null) keepMode.setEnabled(trial.canAnswer(now));
        if (cancelMode != null) cancelMode.setEnabled(trial.canAnswer(now));
        if (confirmationTime != null) {
            long seconds = (left + 999) / 1000;
            confirmationTime.setText(formatRevertCountdown(seconds, isVietnameseUi()));
            if (confirmationTime.getVisibility() != View.VISIBLE) {
                confirmationTime.setVisibility(View.VISIBLE);
            }
        }
        if (visible) handler.postDelayed(updateConfirmation, Math.min(left, 250));
    }

    private void finishMode(boolean keep) {
        if (confirmationToken == null) return;
        final long vGen = viewGeneration;
        module.finishTrial(confirmationToken, keep, result -> {
            if (vGen == viewGeneration && visible && !host.isDestroyed() && !result.getBoolean("ok")) {
                completed(result);
            }
        });
    }

    @Override public void onDisplayAdded(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayRemoved(int id) { app.shizuku.refresh(); render(); }
    @Override public void onDisplayChanged(int id) { app.shizuku.refresh(); render(); }
}
