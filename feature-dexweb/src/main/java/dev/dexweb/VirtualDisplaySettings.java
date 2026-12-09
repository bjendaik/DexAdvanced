package dev.dexweb;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Spinner;

import com.dexadvanced.notifications.HoverTooltips;
import com.nhb.sda.DisplayPanel;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

public final class VirtualDisplaySettings {
    private static final String SAVED_WIDTH = "virtual_width";
    private static final String SAVED_HEIGHT = "virtual_height";
    private static final String SAVED_DPI = "virtual_dpi";
    private static final List<VirtualResolution.Ratio> RATIOS = List.of(VirtualResolution.Ratio.values());
    private final DisplayPanel.VirtualControls views;
    private final Context context;
    private final SharedPreferences preferences;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VirtualPreset selected, pending;
    private DexService session;
    private boolean edited, submitting, updating;
    private int message;

    public static void addTo(DisplayPanel.VirtualControls controls) {
        new VirtualDisplaySettings(controls);
    }

    private VirtualDisplaySettings(DisplayPanel.VirtualControls controls) {
        views = controls;
        context = views.apply().getContext();
        preferences = context.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        selected = load(preferences);
        HoverTooltips.bind(views.ratio(), context.getString(R.string.tip_web_ratio));
        HoverTooltips.bind(views.resolution(), context.getString(R.string.tip_web_resolution));
        HoverTooltips.bind(views.density(), context.getString(R.string.tip_web_virtual_dpi));
        HoverTooltips.bind(views.refreshRate(), context.getString(R.string.tip_web_virtual_refresh));
        setOptions(views.refreshRate(), List.of(VirtualCapture.FPS + " Hz"), 0);
        views.refreshRate().setEnabled(false);
        onSelected(views.ratio(), index -> {
            if (index >= RATIOS.size()) return;
            var ratio = RATIOS.get(index);
            if (ratio != selected.resolution().ratio()) {
                select(selected.withResolution(ratio.closestToHeight(selected.height())));
            }
        });
        onSelected(views.resolution(), index -> {
            var options = selected.resolution().ratio().resolutions;
            if (index < options.size()) select(selected.withResolution(options.get(index)));
        });
        onSelected(views.density(), index -> {
            var values = VirtualPreset.densities(selected.resolution());
            if (index < values.size()) select(new VirtualPreset(selected.resolution(), values.get(index)));
        });
        views.apply().setOnClickListener(view -> apply());
        views.reset().setOnClickListener(view -> {
            select(VirtualPreset.DEFAULT);
            apply();
        });
        render();

        Runnable update = new Runnable() {
            @Override public void run() {
                if (views.apply().isShown()) render();
                main.postDelayed(this, 500);
            }
        };
        views.apply().addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { main.post(update); }
            @Override public void onViewDetachedFromWindow(View view) { main.removeCallbacks(update); }
        });
    }

    static VirtualPreset load(SharedPreferences preferences) {
        return VirtualPreset.restore(
                preferences.getInt(SAVED_WIDTH, VirtualResolution.DEFAULT.width()),
                preferences.getInt(SAVED_HEIGHT, 0),
                preferences.getInt(SAVED_DPI, VirtualPreset.DEFAULT_DPI));
    }

    static void savePreset(SharedPreferences preferences, VirtualPreset preset) {
        preferences.edit().putInt(SAVED_WIDTH, preset.width()).putInt(SAVED_HEIGHT, preset.height())
                .putInt(SAVED_DPI, preset.dpi()).apply();
    }

    private void onSelected(Spinner spinner, IntConsumer change) {
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!updating && spinner.isEnabled()) change.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
    }

    private static void setOptions(Spinner spinner, List<String> labels, int index) {
        var current = spinner.getAdapter();
        boolean same = current != null && current.getCount() == labels.size();
        for (int i = 0; same && i < labels.size(); i++) same = labels.get(i).equals(current.getItem(i));
        if (!same) {
            var adapter = new ArrayAdapter<>(spinner.getContext(), android.R.layout.simple_spinner_item, labels);
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            spinner.setAdapter(adapter);
        }
        if (spinner.getSelectedItemPosition() != index) spinner.setSelection(index, false);
    }

    private void select(VirtualPreset preset) {
        if (preset.equals(selected)) return;
        selected = preset;
        edited = true;
        message = 0;
        render();
    }

    private static DexService activeVirtualSession() {
        DexService active = DexService.current;
        return active != null && active.canShare() && active.virtualPreset() != null ? active : null;
    }

    private void apply() {
        render();
        if (!views.apply().isEnabled()) return;
        DexService active = session;
        VirtualPreset preset = selected;
        if (active == null || preset.equals(active.virtualPreset())) {
            savePreset(preferences, preset);
            edited = false;
            message = R.string.web_virtual_preset_saved;
            render();
            return;
        }

        submitting = true;
        pending = preset;
        message = 0;
        render();
        CompletableFuture.supplyAsync(() -> active.resizeVirtual(preset, true)).whenComplete((accepted, error) ->
                main.post(() -> {
                    if (session != active || pending != preset) return;
                    submitting = false;
                    if (error != null || !Boolean.TRUE.equals(accepted)) {
                        pending = null;
                        message = R.string.web_resize_unavailable;
                    }
                    render();
                }));
    }

    private void render() {
        DexService active = activeVirtualSession();
        if (session != active) {
            session = active;
            pending = null;
            edited = false;
            submitting = false;
            message = 0;
        }
        VirtualPreset saved = load(preferences);
        VirtualPreset actual = active == null ? null : active.virtualPreset();
        VirtualPreset baseline = actual == null ? saved : actual;
        boolean changing = submitting || active != null && active.resizingVirtual();
        if (pending != null && !changing) {
            boolean applied = pending.equals(actual);
            edited = !applied;
            message = applied ? R.string.web_resize_applied : R.string.web_resize_unavailable;
            pending = null;
        }
        if (!edited) selected = baseline;

        float fps = active == null ? Float.NaN : active.virtualFps();
        var locale = context.getResources().getConfiguration().getLocales().get(0);
        PhoneUi.setText(views.frameRate(), Float.isFinite(fps) ? String.format(locale, "%.1f fps", fps) : "— fps");
        PhoneUi.setText(views.targetRate(), context.getString(R.string.web_virtual_target_refresh, VirtualCapture.FPS));
        PhoneUi.setText(views.currentMode(), actual == null ? context.getString(R.string.web_inactive)
                : context.getString(R.string.web_virtual_active_preset, actual.resolution().toString(), actual.dpi()));

        var selectedRatio = selected.resolution().ratio();
        var densities = VirtualPreset.densities(selected.resolution());
        updating = true;
        setOptions(views.ratio(), RATIOS.stream().map(Object::toString).collect(Collectors.toList()), RATIOS.indexOf(selectedRatio));
        setOptions(views.resolution(), selectedRatio.resolutions.stream().map(Object::toString).collect(Collectors.toList()),
                selectedRatio.resolutions.indexOf(selected.resolution()));
        setOptions(views.density(), densities.stream().map(this::densityLabel).collect(Collectors.toList()),
                densities.indexOf(selected.dpi()));
        updating = false;

        boolean ready = !changing && (active == null || active.streaming());
        views.ratio().setEnabled(ready);
        views.resolution().setEnabled(ready && selectedRatio.resolutions.size() > 1);
        views.density().setEnabled(ready && densities.size() > 1);
        views.apply().setEnabled(ready && (!selected.equals(baseline) || !selected.equals(saved)));
        views.reset().setEnabled(ready && (!VirtualPreset.DEFAULT.equals(selected) || !VirtualPreset.DEFAULT.equals(baseline)
                || !VirtualPreset.DEFAULT.equals(saved)));
        int detail = changing ? R.string.web_virtual_resizing
                : message != 0 ? message : active == null ? R.string.web_virtual_settings_hint : 0;
        PhoneUi.setText(views.feedback(), detail == 0 ? "" : context.getString(detail));
        views.feedback().setVisibility(detail == 0 ? View.GONE : View.VISIBLE);
    }

    private String densityLabel(int dpi) {
        int percent = Math.round(dpi * 100f / VirtualPreset.DEFAULT_DPI);
        return dpi == VirtualPreset.DEFAULT_DPI ? context.getString(R.string.web_virtual_default_dpi, dpi)
                : context.getString(R.string.web_virtual_scale_dpi, percent, dpi);
    }
}
