package dev.dexweb;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.List;
import java.util.function.Consumer;

final class PhoneUi {
    record Layout(ScrollView scroll, LinearLayout content) {}
    record Palette(int page, int panel, int stroke, int ink, int muted, int accent, int onAccent, int tint) {}

    private static final Palette LIGHT = new Palette(
            0xFFEFF3FA, 0xFFFFFFFF, 0xFFD7E0EF, 0xFF121827, 0xFF46546A, 0xFF2857BA, 0xFFFFFFFF, 0xFFDAE6FF);
    private static final Palette DARK = new Palette(
            0xFF0C1019, 0xFF111722, 0xFF344259, 0xFFE7ECF5, 0xFFB4C0D5, 0xFFADC6FF, 0xFF0B192B, 0xFF253D63);

    private PhoneUi() {}

    static int theme(boolean dark) {
        return dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar;
    }

    static Context themed(Context context, boolean dark) {
        Configuration configuration = new Configuration(context.getResources().getConfiguration());
        int night = dark ? Configuration.UI_MODE_NIGHT_YES : Configuration.UI_MODE_NIGHT_NO;
        configuration.uiMode = (configuration.uiMode & ~Configuration.UI_MODE_NIGHT_MASK) | night;
        return new ContextThemeWrapper(context.createConfigurationContext(configuration), theme(dark));
    }

    static Palette palette(Context context) {
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES ? DARK : LIGHT;
    }

    static Layout layout(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        LinearLayout content = column(context);
        FrameLayout frame = new FrameLayout(context) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int width = MeasureSpec.getSize(widthMeasureSpec);
                content.getLayoutParams().width = width > 0 ? Math.min(width, dp(context, 780)) : -1;
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        content.setPadding(dp(context, 20), dp(context, 18), dp(context, 20), dp(context, 28));
        frame.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        scroll.addView(frame);
        return new Layout(scroll, content);
    }

    static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static void hero(LinearLayout root, int drawable, String title, String subtitle) {
        Context context = root.getContext();
        Palette colors = palette(context);
        LinearLayout row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(context);
        icon.setImageResource(drawable);
        icon.setColorFilter(colors.onAccent());
        icon.setBackground(rounded(context, colors.accent(), 26, 0));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int inset = dp(context, 12);
        icon.setPadding(inset, inset, inset, inset);
        var iconLayout = new LinearLayout.LayoutParams(dp(context, 52), dp(context, 52));
        iconLayout.setMarginEnd(dp(context, 14));
        row.addView(icon, iconLayout);
        LinearLayout labels = column(context);
        heading(labels, title, 26);
        text(labels, subtitle, 14).setTextColor(colors.muted());
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1f));
        var rowLayout = new LinearLayout.LayoutParams(-1, -2);
        rowLayout.bottomMargin = dp(context, 18);
        root.addView(row, rowLayout);
    }

    static LinearLayout card(LinearLayout root, String title) {
        Context context = root.getContext();
        Palette colors = palette(context);
        LinearLayout card = column(context);
        card.setPadding(dp(context, 16), dp(context, 13), dp(context, 16), dp(context, 15));
        card.setBackground(rounded(context, colors.panel(), 18, colors.stroke()));
        heading(card, title, 19);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(context, 14);
        root.addView(card, params);
        return card;
    }

    static TextView text(LinearLayout container, String value, int size) {
        Context context = container.getContext();
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(palette(context).ink());
        label.setPadding(0, dp(context, 3), 0, dp(context, 3));
        container.addView(label, new LinearLayout.LayoutParams(-1, -2));
        return label;
    }

    static void heading(LinearLayout container, String title, int size) {
        TextView titleView = text(container, title, size);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setAccessibilityHeading(true);
    }

    static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    static Button button(LinearLayout container, String label, Runnable action) {
        return button(container, label, false, action);
    }

    static Button button(LinearLayout container, String label, boolean primary, Runnable action) {
        Context context = container.getContext();
        Palette colors = palette(context);
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setMinimumHeight(dp(context, 48));
        button.setTextColor(primary ? colors.onAccent() : colors.ink());
        button.setBackground(new RippleDrawable(
                ColorStateList.valueOf(primary ? colors.stroke() : colors.tint()),
                rounded(context, primary ? colors.accent() : colors.panel(), 11, primary ? 0 : colors.stroke()),
                null));
        button.setPadding(dp(context, 14), dp(context, 7), dp(context, 14), dp(context, 7));
        button.setOnClickListener(view -> action.run());
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(context, 6);
        container.addView(button, params);
        return button;
    }

    static Button selector(LinearLayout card, String title, Runnable openChoices) {
        TextView label = text(card, title, 14);
        Button control = button(card, "", openChoices);
        control.setId(View.generateViewId());
        control.setSingleLine(true);
        control.setEllipsize(TextUtils.TruncateAt.END);
        label.setLabelFor(control.getId());
        return control;
    }

    static <T> PopupMenu choiceMenu(View anchor, List<T> options, T selection, Consumer<T> choose) {
        var menu = new PopupMenu(anchor.getContext(), anchor);
        for (int i = 0; i < options.size(); i++) {
            T option = options.get(i);
            menu.getMenu().add(0, i, i, option.toString()).setCheckable(true).setChecked(option.equals(selection));
        }
        menu.setOnMenuItemClickListener(item -> {
            choose.accept(options.get(item.getItemId()));
            return true;
        });
        return menu;
    }

    static Switch toggle(LinearLayout container, int label, boolean checked) {
        Context context = container.getContext();
        Palette colors = palette(context);
        Switch toggle = new Switch(context);
        toggle.setText(label);
        toggle.setTextColor(colors.ink());
        toggle.setMinHeight(dp(context, 48));
        toggle.setChecked(checked);
        toggle.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{colors.accent(), colors.muted()}));
        container.addView(toggle);
        return toggle;
    }

    static GradientDrawable rounded(Context context, int color, int radius, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(context, radius));
        if (stroke != 0) background.setStroke(dp(context, 1), stroke);
        return background;
    }
}
