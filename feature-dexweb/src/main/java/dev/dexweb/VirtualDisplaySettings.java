package dev.dexweb;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;

import com.dexadvanced.notifications.HoverTooltips;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

public final class VirtualDisplaySettings {
    private static final String SAVED_WIDTH = "virtual_width";
    private static final String SAVED_HEIGHT = "virtual_height";
    private final Context context;
    private final SharedPreferences preferences;
    private final Button ratio, resolution, apply;
    private final TextView measuredRate, currentMode, feedback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private VirtualResolution selected, pendingSize;
    private DexService session;
    private boolean edited, submitting;
    private int message;
    private PopupMenu menu;

    public static void addTo(LinearLayout summary, LinearLayout controls) {
        new VirtualDisplaySettings(summary, controls);
    }

    private VirtualDisplaySettings(LinearLayout summary, LinearLayout controls) {
        context = controls.getContext();
        preferences = context.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        selected = load(preferences);
        PhoneUi.text(summary, context.getString(R.string.web_virtual_measured_rate), 13);
        measuredRate = PhoneUi.text(summary, "", 26);
        currentMode = PhoneUi.text(summary, "", 14);

        var row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        controls.addView(row, new LinearLayout.LayoutParams(-1, -2));
        var ratioColumn = PhoneUi.column(context);
        var ratioLayout = new LinearLayout.LayoutParams(0, -2, 1f);
        ratioLayout.setMarginEnd(PhoneUi.dp(context, 10));
        row.addView(ratioColumn, ratioLayout);
        var resolutionColumn = PhoneUi.column(context);
        row.addView(resolutionColumn, new LinearLayout.LayoutParams(0, -2, 1.6f));
        ratio = PhoneUi.selector(ratioColumn, context.getString(R.string.web_virtual_ratio), this::chooseRatio);
        HoverTooltips.bind(ratio, context.getString(R.string.tip_web_ratio));
        resolution = PhoneUi.selector(resolutionColumn, context.getString(R.string.web_virtual_resolution),
                this::chooseResolution);
        HoverTooltips.bind(resolution, context.getString(R.string.tip_web_resolution));
        PhoneUi.text(controls, context.getString(R.string.web_virtual_target_refresh, VirtualCapture.FPS), 14);
        apply = PhoneUi.button(controls, context.getString(R.string.web_virtual_apply), this::apply);
        feedback = PhoneUi.text(controls, "", 14);
        render();

        Runnable update = new Runnable() {
            @Override public void run() {
                if (controls.isShown()) render();
                main.postDelayed(this, 500);
            }
        };
        controls.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { main.post(update); }
            @Override public void onViewDetachedFromWindow(View view) {
                main.removeCallbacks(update);
                if (menu != null) menu.dismiss();
            }
        });
    }

    static VirtualResolution load(SharedPreferences preferences) {
        return VirtualResolution.restore(
                preferences.getInt(SAVED_WIDTH, VirtualResolution.DEFAULT.width()),
                preferences.getInt(SAVED_HEIGHT, 0));
    }

    static void savePreset(SharedPreferences preferences, VirtualResolution size) {
        preferences.edit().putInt(SAVED_WIDTH, size.width()).putInt(SAVED_HEIGHT, size.height()).apply();
    }

    private void chooseRatio() {
        choose(ratio, List.of(VirtualResolution.Ratio.values()), selected.ratio(),
                value -> select(value.closestToHeight(selected.height())));
    }

    private void chooseResolution() {
        choose(resolution, selected.ratio().resolutions, selected, this::select);
    }

    private <T> void choose(View anchor, List<T> options, T selection, Consumer<T> listener) {
        if (menu != null) menu.dismiss();
        menu = PhoneUi.choiceMenu(anchor, options, selection, listener);
        menu.setOnDismissListener(popup -> {
            if (menu == popup) menu = null;
        });
        menu.show();
    }

    private void select(VirtualResolution size) {
        selected = size;
        edited = true;
        message = 0;
        render();
    }

    private static DexService activeVirtualSession() {
        DexService active = DexService.current;
        return active != null && active.canShare() && active.virtualResolution() != null ? active : null;
    }

    private void apply() {
        render();
        if (!apply.isEnabled()) return;
        DexService active = session;
        VirtualResolution size = selected;
        if (active == null) {
            savePreset(preferences, size);
            edited = false;
            message = R.string.web_virtual_preset_saved;
            render();
            return;
        }

        submitting = true;
        pendingSize = size;
        message = 0;
        render();
        CompletableFuture.supplyAsync(() -> active.resizeVirtual(size, true)).whenComplete((accepted, error) ->
                main.post(() -> {
                    if (session != active || pendingSize != size) return;
                    submitting = false;
                    if (error != null || !Boolean.TRUE.equals(accepted)) {
                        pendingSize = null;
                        message = R.string.web_resize_unavailable;
                    }
                    render();
                }));
    }

    private void render() {
        DexService active = activeVirtualSession();
        if (session != active) {
            session = active;
            pendingSize = null;
            edited = false;
            submitting = false;
            message = 0;
        }
        VirtualResolution saved = load(preferences);
        VirtualResolution actual = active == null ? null : active.virtualResolution();
        boolean changing = submitting || active != null && active.resizingVirtual();
        if (pendingSize != null && !changing) {
            boolean applied = pendingSize.equals(actual);
            edited = !applied;
            message = applied ? R.string.web_resize_applied : R.string.web_resize_unavailable;
            pendingSize = null;
        }
        if (!edited) selected = actual == null ? saved : actual;

        float fps = active == null ? Float.NaN : active.virtualFps();
        var locale = context.getResources().getConfiguration().getLocales().get(0);
        PhoneUi.setText(measuredRate, Float.isFinite(fps) ? String.format(locale, "%.1f fps", fps) : "— fps");
        PhoneUi.setText(currentMode, active == null ? context.getString(R.string.web_inactive)
                : context.getString(R.string.web_virtual_active_size, actual.toString()));
        PhoneUi.setText(ratio, selected.ratio().toString());
        PhoneUi.setText(resolution, selected.toString());
        boolean ready = !changing && (active == null || active.streaming());
        ratio.setEnabled(ready);
        resolution.setEnabled(ready);
        apply.setEnabled(ready && !selected.equals(actual == null ? saved : actual));
        int detail = changing ? R.string.web_virtual_resizing
                : message != 0 ? message : active == null ? R.string.web_virtual_settings_hint : 0;
        PhoneUi.setText(feedback, detail == 0 ? "" : context.getString(detail));
        feedback.setVisibility(detail == 0 ? View.GONE : View.VISIBLE);
    }
}
