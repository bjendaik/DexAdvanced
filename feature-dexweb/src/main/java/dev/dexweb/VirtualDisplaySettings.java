package dev.dexweb;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;

import com.dexadvanced.notifications.HoverTooltips;

import java.util.List;
import java.util.function.Consumer;

public final class VirtualDisplaySettings {
    private static final String SAVED_WIDTH = "virtual_width";
    private static final String SAVED_HEIGHT = "virtual_height";
    private final SharedPreferences preferences;
    private final Button ratio;
    private final Button resolution;
    private VirtualResolution selected;
    private PopupMenu menu;
    private final SharedPreferences.OnSharedPreferenceChangeListener followSettings = (settings, key) -> {
        if (SAVED_WIDTH.equals(key) || SAVED_HEIGHT.equals(key)) {
            selected = load(settings);
            render();
        }
    };

    public static void addTo(LinearLayout card) {
        new VirtualDisplaySettings(card);
    }

    private VirtualDisplaySettings(LinearLayout card) {
        Context context = card.getContext();
        preferences = context.getSharedPreferences(DexWeb.PREFERENCES, Context.MODE_PRIVATE);
        selected = load(preferences);
        PhoneUi.heading(card, context.getString(R.string.web_virtual_settings_title), 20);
        PhoneUi.text(card, context.getString(R.string.web_virtual_settings_hint), 14);

        var row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        card.addView(row, new LinearLayout.LayoutParams(-1, -2));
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
        render();
        row.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {
                preferences.registerOnSharedPreferenceChangeListener(followSettings);
                selected = load(preferences);
                render();
            }

            @Override public void onViewDetachedFromWindow(View view) {
                preferences.unregisterOnSharedPreferenceChangeListener(followSettings);
                if (menu != null) menu.dismiss();
            }
        });
    }

    static VirtualResolution load(SharedPreferences preferences) {
        return VirtualResolution.restore(
                preferences.getInt(SAVED_WIDTH, VirtualResolution.DEFAULT.width()),
                preferences.getInt(SAVED_HEIGHT, 0));
    }

    private void chooseRatio() {
        choose(ratio, List.of(VirtualResolution.Ratio.values()), selected.ratio(),
                value -> save(value.closestToHeight(selected.height())));
    }

    private void chooseResolution() {
        choose(resolution, selected.ratio().resolutions, selected, this::save);
    }

    private <T> void choose(View anchor, List<T> options, T selection, Consumer<T> listener) {
        if (menu != null) menu.dismiss();
        menu = PhoneUi.choiceMenu(anchor, options, selection, listener);
        menu.setOnDismissListener(popup -> {
            if (menu == popup) menu = null;
        });
        menu.show();
    }

    private void save(VirtualResolution size) {
        selected = size;
        preferences.edit().putInt(SAVED_WIDTH, size.width()).putInt(SAVED_HEIGHT, size.height()).apply();
        render();
    }

    private void render() {
        PhoneUi.setText(ratio, selected.ratio().toString());
        PhoneUi.setText(resolution, selected.toString());
    }
}
