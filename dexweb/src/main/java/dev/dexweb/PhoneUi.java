package dev.dexweb;

import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.TextUtils;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.function.Consumer;

final class PhoneUi {
    private static final int MAX_CONTENT_WIDTH_DP = 1050;
    private static final int WIDE_PADDING_BREAKPOINT_DP = 680;
    private static final int TWO_COLUMN_BREAKPOINT_DP = 610;
    private static final int CARD_CORNER_DP = 12;
    private static final int CARD_PADDING_DP = 18;
    private static final int CARD_GAP_DP = 14;
    private static final int COLUMN_GAP_DP = 24;
    private static final int ITEM_GAP_DP = 12;
    private static final int SPINNER_CORNER_DP = 10;
    private static final int TOUCH_TARGET_DP = 48;

    private static final int CARD_BORDER_LIGHT = 0xFFCBD5E1;
    private static final int CARD_BORDER_DARK = 0xFF3B4454;
    private static final int SPINNER_BG_ENABLED_LIGHT = 0xFFFFFFFF;
    private static final int SPINNER_BG_ENABLED_DARK = 0xFF1E2430;
    private static final int SPINNER_STROKE_ENABLED_LIGHT = 0xFFB0BEC5;
    private static final int SPINNER_STROKE_ENABLED_DARK = 0xFF4B5563;
    private static final int SPINNER_BG_DISABLED_LIGHT = 0xFFF1F3F5;
    private static final int SPINNER_BG_DISABLED_DARK = 0xFF161B22;
    private static final int SPINNER_STROKE_DISABLED_LIGHT = 0xFFD0D7DE;
    private static final int SPINNER_STROKE_DISABLED_DARK = 0xFF2D333B;
    private static final int CHEVRON_ENABLED_LIGHT = 0xFF475569;
    private static final int CHEVRON_ENABLED_DARK = 0xFFCBD5E1;
    private static final int CHEVRON_DISABLED_LIGHT = 0xFF94A3B8;
    private static final int CHEVRON_DISABLED_DARK = 0xFF475569;

    record Layout(ScrollView scroll, LinearLayout content, LinearLayout leftColumn, LinearLayout rightColumn) {}
    record CardWithBadge(LinearLayout card, TextView badge) {}
    record Palette(
            boolean dark,
            int primary,
            int onPrimary,
            int primaryContainer,
            int onPrimaryContainer,
            int secondaryContainer,
            int onSecondaryContainer,
            int surface,
            int onSurface,
            int surfaceContainer,
            int surfaceVariant,
            int onSurfaceVariant,
            int outline,
            int outlineVariant,
            int onBackground,
            int cardBorder
    ) {}

    enum ButtonStyle { FILLED, OUTLINED, SURFACE_OUTLINED }
    enum BadgeTone { ACTIVE, PROGRESS, NEUTRAL }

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
        boolean dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return new Palette(
                dark,
                context.getColor(com.dexadvanced.lab.R.color.dex_primary),
                context.getColor(com.dexadvanced.lab.R.color.dex_on_primary),
                context.getColor(com.dexadvanced.lab.R.color.dex_primary_container),
                context.getColor(com.dexadvanced.lab.R.color.dex_on_primary_container),
                context.getColor(com.dexadvanced.lab.R.color.dex_secondary_container),
                context.getColor(com.dexadvanced.lab.R.color.dex_on_secondary_container),
                context.getColor(com.dexadvanced.lab.R.color.dex_surface),
                context.getColor(com.dexadvanced.lab.R.color.dex_on_surface),
                context.getColor(com.dexadvanced.lab.R.color.dex_surface_container),
                context.getColor(com.dexadvanced.lab.R.color.dex_surface_variant),
                context.getColor(com.dexadvanced.lab.R.color.dex_on_surface_variant),
                context.getColor(com.dexadvanced.lab.R.color.dex_outline),
                context.getColor(com.dexadvanced.lab.R.color.dex_outline_variant),
                dark ? Color.WHITE : Color.BLACK,
                dark ? CARD_BORDER_DARK : CARD_BORDER_LIGHT
        );
    }

    static Layout layout(Context context) {
        ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);

        LinearLayout content = column(context);
        int verticalPad = dp(context, 22);
        int narrowPad = dp(context, 18);
        int widePad = dp(context, 32);
        int wideBreakpoint = dp(context, WIDE_PADDING_BREAKPOINT_DP);
        int maxContentWidth = dp(context, MAX_CONTENT_WIDTH_DP);
        content.setPadding(narrowPad, verticalPad, narrowPad, verticalPad);

        FrameLayout frame = new FrameLayout(context) {
            @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int width = MeasureSpec.getSize(widthMeasureSpec);
                if (width > 0) {
                    int horizontalPad = width >= wideBreakpoint ? widePad : narrowPad;
                    if (content.getPaddingLeft() != horizontalPad || content.getPaddingRight() != horizontalPad) {
                        content.setPadding(horizontalPad, verticalPad, horizontalPad, verticalPad);
                    }
                    content.getLayoutParams().width = Math.min(width, maxContentWidth);
                } else {
                    content.getLayoutParams().width = ViewGroup.LayoutParams.MATCH_PARENT;
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }
        };
        frame.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        scroll.addView(frame);

        LinearLayout left = column(context);
        LinearLayout right = column(context);
        ResponsiveColumnsLayout columns = new ResponsiveColumnsLayout(context, left, right);
        content.addView(columns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return new Layout(scroll, content, left, right);
    }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context context) {
        LinearLayout layout = new LinearLayout(context);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    static void hero(LinearLayout content, int drawable, String title, String subtitle) {
        Context context = content.getContext();
        Palette colors = palette(context);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        ImageView icon = new ImageView(context);
        icon.setImageResource(drawable);
        icon.setColorFilter(colors.onPrimary());
        icon.setBackground(rounded(context, colors.primary(), 24, 0));
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        int inset = dp(context, 11);
        icon.setPadding(inset, inset, inset, inset);
        var iconLayout = new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48));
        iconLayout.setMarginEnd(dp(context, 14));
        row.addView(icon, iconLayout);

        LinearLayout labels = column(context);
        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(26);
        titleView.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
        titleView.setTextColor(colors.onBackground());
        titleView.setAccessibilityHeading(true);
        labels.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subtitleView = new TextView(context);
        subtitleView.setText(subtitle);
        subtitleView.setTextSize(14);
        subtitleView.setTextColor(colors.onSurfaceVariant());
        subtitleView.setLineSpacing(0f, 1.15f);
        var subParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subParams.topMargin = dp(context, 2);
        labels.addView(subtitleView, subParams);

        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        var rowLayout = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLayout.bottomMargin = dp(context, CARD_GAP_DP);
        content.addView(row, 0, rowLayout);
    }

    static LinearLayout card(LinearLayout root, String title, boolean trailingGap) {
        Context context = root.getContext();
        LinearLayout card = createCardShell(context);
        cardTitle(card, title);
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (trailingGap) params.bottomMargin = dp(context, CARD_GAP_DP);
        root.addView(card, params);
        return card;
    }

    static CardWithBadge cardWithBadge(LinearLayout root, String title, boolean trailingGap) {
        Context context = root.getContext();
        Palette colors = palette(context);
        LinearLayout card = createCardShell(context);

        HeaderBadgeLayout header = new HeaderBadgeLayout(context, dp(context, 10), dp(context, 6));
        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setLetterSpacing(0.01f);
        titleView.setTextColor(colors.onSurface());
        titleView.setAccessibilityHeading(true);
        header.addView(titleView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView badge = new TextView(context);
        badge.setTextSize(12);
        badge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        badge.setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4));
        badge.setMaxLines(2);
        badge.setEllipsize(TextUtils.TruncateAt.END);
        styleBadge(badge, BadgeTone.NEUTRAL);
        header.addView(badge, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (trailingGap) params.bottomMargin = dp(context, CARD_GAP_DP);
        root.addView(card, params);
        return new CardWithBadge(card, badge);
    }

    static void styleBadge(TextView badge, BadgeTone tone) {
        Context context = badge.getContext();
        Palette colors = palette(context);
        int bg;
        int fg;
        switch (tone) {
            case ACTIVE -> {
                bg = colors.primaryContainer();
                fg = colors.onPrimaryContainer();
            }
            case PROGRESS -> {
                bg = colors.secondaryContainer();
                fg = colors.onSecondaryContainer();
            }
            default -> {
                bg = colors.surfaceContainer();
                fg = colors.onSurfaceVariant();
            }
        }
        badge.setTextColor(fg);
        badge.setBackground(rounded(context, bg, 16, 0));
    }

    private static LinearLayout createCardShell(Context context) {
        Palette colors = palette(context);
        LinearLayout card = column(context);
        int pad = dp(context, CARD_PADDING_DP);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(rounded(context, colors.surface(), CARD_CORNER_DP, colors.cardBorder(), 1));
        return card;
    }

    static TextView cardTitle(LinearLayout container, String title) {
        Context context = container.getContext();
        Palette colors = palette(context);
        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextSize(16);
        titleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleView.setLetterSpacing(0.01f);
        titleView.setTextColor(colors.onSurface());
        titleView.setAccessibilityHeading(true);
        container.addView(titleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return titleView;
    }

    static TextView sectionLabel(LinearLayout container, String title, int topMarginDp) {
        Context context = container.getContext();
        Palette colors = palette(context);
        TextView label = new TextView(context);
        label.setText(title);
        label.setTextSize(14);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setTextColor(colors.onSurfaceVariant());
        label.setAccessibilityHeading(true);
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
        container.addView(label, params);
        return label;
    }

    static TextView text(LinearLayout container, String value, int sizeSp, boolean muted, int topMarginDp) {
        Context context = container.getContext();
        Palette colors = palette(context);
        TextView label = new TextView(context);
        label.setText(value);
        label.setTextSize(sizeSp);
        label.setTextColor(muted ? colors.onSurfaceVariant() : colors.onSurface());
        label.setLineSpacing(0f, 1.2f);
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
        container.addView(label, params);
        return label;
    }

    static TextView callout(LinearLayout container, int topMarginDp) {
        Context context = container.getContext();
        Palette colors = palette(context);
        TextView box = new TextView(context);
        box.setTextSize(14);
        box.setTextColor(colors.onSurface());
        box.setLineSpacing(0f, 1.2f);
        int padH = dp(context, 14);
        int padV = dp(context, 10);
        box.setPadding(padH, padV, padH, padV);
        box.setBackground(rounded(context, colors.surfaceContainer(), CARD_CORNER_DP, colors.cardBorder(), 1));
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
        container.addView(box, params);
        return box;
    }

    static LinearLayout containerBox(LinearLayout container, boolean primaryContainer, int topMarginDp) {
        Context context = container.getContext();
        Palette colors = palette(context);
        LinearLayout box = column(context);
        int pad = dp(context, 14);
        box.setPadding(pad, pad, pad, pad);
        int bg = primaryContainer ? colors.primaryContainer() : colors.surfaceContainer();
        int stroke = primaryContainer ? 0 : colors.cardBorder();
        box.setBackground(rounded(context, bg, CARD_CORNER_DP, stroke, 1));
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
        container.addView(box, params);
        return box;
    }

    static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    static Button button(
            ViewGroup container,
            String label,
            ButtonStyle style,
            boolean fullWidth,
            int topMarginDp,
            Runnable action
    ) {
        Context context = container.getContext();
        Palette colors = palette(context);
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setMinimumHeight(dp(context, TOUCH_TARGET_DP));
        button.setMinHeight(dp(context, TOUCH_TARGET_DP));
        button.setStateListAnimator(null);
        button.setElevation(0f);
        button.setFocusable(true);
        button.setPadding(dp(context, 20), dp(context, 10), dp(context, 20), dp(context, 10));
        button.setTextColor(buttonTextColors(colors, style));
        button.setBackground(buttonBackground(context, colors, style));
        button.setOnClickListener(view -> action.run());

        int width = fullWidth ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
        if (container instanceof LinearLayout) {
            var params = new LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
            container.addView(button, params);
        } else {
            container.addView(button, new ViewGroup.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return button;
    }

    static Button selector(LinearLayout card, String title, Runnable openChoices) {
        Context context = card.getContext();
        Palette colors = palette(context);
        TextView label = new TextView(context);
        label.setText(title);
        label.setTextSize(13);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setTextColor(colors.onSurfaceVariant());
        var labelParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.topMargin = dp(context, ITEM_GAP_DP);
        card.addView(label, labelParams);

        Button control = new Button(context);
        control.setId(View.generateViewId());
        control.setAllCaps(false);
        control.setTextSize(15);
        control.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        control.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        control.setMinimumHeight(dp(context, TOUCH_TARGET_DP));
        control.setMinHeight(dp(context, TOUCH_TARGET_DP));
        control.setStateListAnimator(null);
        control.setElevation(0f);
        control.setFocusable(true);
        control.setMaxLines(2);
        control.setEllipsize(TextUtils.TruncateAt.END);
        control.setPadding(dp(context, 12), dp(context, 10), dp(context, 34), dp(context, 10));
        control.setTextColor(enabledDisabledColors(colors.onSurface(), withAlpha(colors.onSurface(), 0.38f)));
        control.setBackground(selectorBackground(context, colors));
        control.setOnClickListener(view -> openChoices.run());
        label.setLabelFor(control.getId());

        var controlParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        controlParams.topMargin = dp(context, 6);
        card.addView(control, controlParams);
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

    static Material3ToggleRow toggle(
            LinearLayout container,
            boolean dark,
            String label,
            String tooltip,
            boolean checked,
            Consumer<Boolean> onUserToggle
    ) {
        return DexWebMaterialControls.toggle(container, dark, label, tooltip, checked, ITEM_GAP_DP, onUserToggle);
    }

    static FlowRowLayout actionRow(LinearLayout container, int topMarginDp) {
        Context context = container.getContext();
        FlowRowLayout row = new FlowRowLayout(context, dp(context, 10), dp(context, 8));
        var params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (topMarginDp > 0) params.topMargin = dp(context, topMarginDp);
        container.addView(row, params);
        return row;
    }

    static GradientDrawable rounded(Context context, int color, int radiusDp, int strokeColor) {
        return rounded(context, color, radiusDp, strokeColor, 1);
    }

    static GradientDrawable rounded(Context context, int color, int radiusDp, int strokeColor, int strokeWidthDp) {
        GradientDrawable background = new GradientDrawable();
        background.setShape(GradientDrawable.RECTANGLE);
        background.setColor(color);
        background.setCornerRadius(dp(context, radiusDp));
        if (strokeColor != 0) background.setStroke(Math.max(1, dp(context, strokeWidthDp)), strokeColor);
        return background;
    }

    static int withAlpha(int color, float alpha) {
        int a = Math.max(0, Math.min(255, Math.round(Color.alpha(color) * alpha)));
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color));
    }

    private static ColorStateList enabledDisabledColors(int enabled, int disabled) {
        return new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{disabled, enabled}
        );
    }

    private static ColorStateList buttonTextColors(Palette colors, ButtonStyle style) {
        int disabled = withAlpha(colors.onSurface(), 0.38f);
        int enabled = style == ButtonStyle.FILLED ? colors.onPrimary() : colors.primary();
        return enabledDisabledColors(enabled, disabled);
    }

    private static Drawable buttonBackground(Context context, Palette colors, ButtonStyle style) {
        int disabledBg = style == ButtonStyle.FILLED ? withAlpha(colors.onSurface(), 0.12f) : Color.TRANSPARENT;
        int disabledStroke = style == ButtonStyle.FILLED ? 0 : withAlpha(colors.onSurface(), 0.12f);
        int normalBg = switch (style) {
            case FILLED -> colors.primary();
            case OUTLINED -> Color.TRANSPARENT;
            case SURFACE_OUTLINED -> colors.surface();
        };
        int normalStroke = switch (style) {
            case FILLED -> 0;
            case OUTLINED -> colors.outline();
            case SURFACE_OUTLINED -> colors.cardBorder();
        };
        int focusedStroke = style == ButtonStyle.FILLED ? colors.onPrimaryContainer() : colors.primary();
        int rippleColor = style == ButtonStyle.FILLED
                ? withAlpha(colors.onPrimary(), 0.18f)
                : withAlpha(colors.primary(), 0.14f);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled},
                rounded(context, disabledBg, 24, disabledStroke, 1));
        states.addState(new int[]{android.R.attr.state_focused},
                rounded(context, normalBg, 24, focusedStroke, 2));
        states.addState(new int[]{},
                rounded(context, normalBg, 24, normalStroke, 1));

        GradientDrawable mask = rounded(context, Color.WHITE, 24, 0);
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), states, mask);
    }

    /** Matches Display Control's styleSpinner() geometry, colors, and chevron indicator. */
    private static Drawable selectorBackground(Context context, Palette colors) {
        boolean dark = colors.dark();
        int enabledBg = dark ? SPINNER_BG_ENABLED_DARK : SPINNER_BG_ENABLED_LIGHT;
        int enabledStroke = dark ? SPINNER_STROKE_ENABLED_DARK : SPINNER_STROKE_ENABLED_LIGHT;
        int disabledBg = dark ? SPINNER_BG_DISABLED_DARK : SPINNER_BG_DISABLED_LIGHT;
        int disabledStroke = dark ? SPINNER_STROKE_DISABLED_DARK : SPINNER_STROKE_DISABLED_LIGHT;
        int chevronEnabledColor = dark ? CHEVRON_ENABLED_DARK : CHEVRON_ENABLED_LIGHT;
        int chevronDisabledColor = dark ? CHEVRON_DISABLED_DARK : CHEVRON_DISABLED_LIGHT;
        float chevronStroke = Math.max(1.5f, dp(context, 1.6f));
        int arrowSize = dp(context, 16);
        int arrowRight = dp(context, 10);

        Drawable enabledLayer = spinnerLayer(
                rounded(context, enabledBg, SPINNER_CORNER_DP, enabledStroke, 1),
                new ChevronDrawable(chevronEnabledColor, chevronStroke), arrowSize, arrowRight);
        Drawable focusedLayer = spinnerLayer(
                rounded(context, enabledBg, SPINNER_CORNER_DP, colors.primary(), 2),
                new ChevronDrawable(chevronEnabledColor, chevronStroke), arrowSize, arrowRight);
        Drawable disabledLayer = spinnerLayer(
                rounded(context, disabledBg, SPINNER_CORNER_DP, disabledStroke, 1),
                new ChevronDrawable(chevronDisabledColor, chevronStroke), arrowSize, arrowRight);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{-android.R.attr.state_enabled}, disabledLayer);
        states.addState(new int[]{android.R.attr.state_focused}, focusedLayer);
        states.addState(new int[]{}, enabledLayer);

        GradientDrawable mask = rounded(context, Color.WHITE, SPINNER_CORNER_DP, 0);
        return new RippleDrawable(ColorStateList.valueOf(withAlpha(colors.primary(), 0.12f)), states, mask);
    }

    private static LayerDrawable spinnerLayer(Drawable box, Drawable chevron, int arrowSize, int arrowRight) {
        LayerDrawable layer = new LayerDrawable(new Drawable[]{box, chevron});
        layer.setLayerSize(1, arrowSize, arrowSize);
        layer.setLayerGravity(1, Gravity.END | Gravity.CENTER_VERTICAL);
        layer.setLayerInsetEnd(1, arrowRight);
        return layer;
    }

    private static final class ChevronDrawable extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        ChevronDrawable(int color, float strokeWidth) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeWidth);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override public void draw(Canvas canvas) {
            Rect b = getBounds();
            float w = b.width();
            float h = b.height();
            path.reset();
            path.moveTo(b.left + w * 0.22f, b.top + h * 0.38f);
            path.lineTo(b.left + w * 0.50f, b.top + h * 0.66f);
            path.lineTo(b.left + w * 0.78f, b.top + h * 0.38f);
            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override @SuppressWarnings("deprecation") public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class ResponsiveColumnsLayout extends LinearLayout {
        private final LinearLayout left;
        private final View spacer;
        private final LinearLayout right;
        private final int breakpointPx;
        private final int horizontalGapPx;
        private final int verticalGapPx;
        private Boolean twoColumn;

        ResponsiveColumnsLayout(Context context, LinearLayout left, LinearLayout right) {
            super(context);
            this.left = left;
            this.spacer = new View(context);
            this.spacer.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            this.spacer.setFocusable(false);
            this.right = right;
            this.breakpointPx = dp(context, TWO_COLUMN_BREAKPOINT_DP);
            this.horizontalGapPx = dp(context, COLUMN_GAP_DP);
            this.verticalGapPx = dp(context, CARD_GAP_DP);
            setOrientation(VERTICAL);
            setBaselineAligned(false);
            addView(left, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            addView(spacer, new LayoutParams(1, verticalGapPx));
            addView(right, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            applyMode(false);
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int available = MeasureSpec.getSize(widthMeasureSpec);
            boolean wide = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                    && available >= breakpointPx;
            if (twoColumn == null || twoColumn != wide) {
                applyMode(wide);
            }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }

        private void applyMode(boolean wide) {
            twoColumn = wide;
            setOrientation(wide ? HORIZONTAL : VERTICAL);
            LayoutParams leftParams = (LayoutParams) left.getLayoutParams();
            LayoutParams spacerParams = (LayoutParams) spacer.getLayoutParams();
            LayoutParams rightParams = (LayoutParams) right.getLayoutParams();
            if (wide) {
                leftParams.width = 0;
                leftParams.weight = 1f;
                spacerParams.width = horizontalGapPx;
                spacerParams.height = 1;
                spacerParams.weight = 0f;
                rightParams.width = 0;
                rightParams.weight = 1f;
            } else {
                leftParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
                leftParams.weight = 0f;
                spacerParams.width = 1;
                spacerParams.height = verticalGapPx;
                spacerParams.weight = 0f;
                rightParams.width = ViewGroup.LayoutParams.MATCH_PARENT;
                rightParams.weight = 0f;
            }
        }
    }

    private static final class HeaderBadgeLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;
        private boolean stacked;

        HeaderBadgeLayout(Context context, int hGap, int vGap) {
            super(context);
            this.hGap = hGap;
            this.vGap = vGap;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxWidth = MeasureSpec.getSize(widthMeasureSpec);
            int widthMode = MeasureSpec.getMode(widthMeasureSpec);
            if (getChildCount() < 2) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                return;
            }
            View title = getChildAt(0);
            View badge = getChildAt(1);
            int contentWidth = Math.max(0, maxWidth - getPaddingLeft() - getPaddingRight());
            int childMaxSpec = widthMode == MeasureSpec.UNSPECIFIED
                    ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    : MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.AT_MOST);
            int unspecH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

            title.measure(childMaxSpec, unspecH);
            badge.measure(childMaxSpec, unspecH);

            int combined = title.getMeasuredWidth() + hGap + badge.getMeasuredWidth();
            stacked = widthMode != MeasureSpec.UNSPECIFIED && combined > contentWidth;
            int totalHeight;
            if (stacked) {
                totalHeight = title.getMeasuredHeight() + vGap + badge.getMeasuredHeight();
            } else {
                totalHeight = Math.max(title.getMeasuredHeight(), badge.getMeasuredHeight());
            }
            int finalWidth = widthMode == MeasureSpec.EXACTLY ? maxWidth
                    : Math.min(maxWidth, combined + getPaddingLeft() + getPaddingRight());
            setMeasuredDimension(finalWidth, totalHeight + getPaddingTop() + getPaddingBottom());
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            if (getChildCount() < 2) return;
            View title = getChildAt(0);
            View badge = getChildAt(1);
            int padLeft = getPaddingLeft();
            int padTop = getPaddingTop();
            int padRight = getPaddingRight();
            int width = r - l;
            if (stacked) {
                title.layout(padLeft, padTop, padLeft + title.getMeasuredWidth(), padTop + title.getMeasuredHeight());
                int badgeTop = padTop + title.getMeasuredHeight() + vGap;
                badge.layout(padLeft, badgeTop, padLeft + badge.getMeasuredWidth(), badgeTop + badge.getMeasuredHeight());
            } else {
                int contentHeight = Math.max(title.getMeasuredHeight(), badge.getMeasuredHeight());
                int titleTop = padTop + (contentHeight - title.getMeasuredHeight()) / 2;
                int badgeTop = padTop + (contentHeight - badge.getMeasuredHeight()) / 2;
                title.layout(padLeft, titleTop, padLeft + title.getMeasuredWidth(), titleTop + title.getMeasuredHeight());
                int badgeRight = width - padRight;
                badge.layout(badgeRight - badge.getMeasuredWidth(), badgeTop, badgeRight, badgeTop + badge.getMeasuredHeight());
            }
        }
    }

    static final class FlowRowLayout extends ViewGroup {
        private final int hGap;
        private final int vGap;

        FlowRowLayout(Context context, int hGap, int vGap) {
            super(context);
            this.hGap = hGap;
            this.vGap = vGap;
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int maxWidth = MeasureSpec.getSize(widthMeasureSpec);
            int widthMode = MeasureSpec.getMode(widthMeasureSpec);
            int contentWidth = Math.max(0, maxWidth - getPaddingLeft() - getPaddingRight());
            int childWSpec = widthMode == MeasureSpec.UNSPECIFIED
                    ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    : MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.AT_MOST);
            int childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);

            int visibleCount = 0;
            int totalIntrinsic = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                child.measure(childWSpec, childHSpec);
                if (visibleCount > 0) totalIntrinsic += hGap;
                totalIntrinsic += child.getMeasuredWidth();
                visibleCount++;
            }

            if (visibleCount == 2 && widthMode != MeasureSpec.UNSPECIFIED && contentWidth > hGap) {
                int half = (contentWidth - hGap) / 2;
                View first = visibleChildAt(0);
                View second = visibleChildAt(1);
                if (first.getMeasuredWidth() <= half && second.getMeasuredWidth() <= half) {
                    int exactHalf = MeasureSpec.makeMeasureSpec(half, MeasureSpec.EXACTLY);
                    first.measure(exactHalf, childHSpec);
                    second.measure(exactHalf, childHSpec);
                    int rowHeight = Math.max(first.getMeasuredHeight(), second.getMeasuredHeight());
                    setMeasuredDimension(maxWidth, rowHeight + getPaddingTop() + getPaddingBottom());
                    return;
                }
            }

            int x = 0;
            int y = 0;
            int rowHeight = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > 0 && widthMode != MeasureSpec.UNSPECIFIED && x + hGap + cw > contentWidth) {
                    y += rowHeight + vGap;
                    x = 0;
                    rowHeight = 0;
                }
                if (x == 0 && widthMode != MeasureSpec.UNSPECIFIED && totalIntrinsic > contentWidth) {
                    child.measure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY), childHSpec);
                    cw = child.getMeasuredWidth();
                    ch = child.getMeasuredHeight();
                }
                x = x == 0 ? cw : x + hGap + cw;
                rowHeight = Math.max(rowHeight, ch);
            }
            int finalHeight = y + rowHeight + getPaddingTop() + getPaddingBottom();
            int finalWidth = widthMode == MeasureSpec.EXACTLY ? maxWidth
                    : Math.min(maxWidth, Math.max(x, totalIntrinsic) + getPaddingLeft() + getPaddingRight());
            setMeasuredDimension(finalWidth, finalHeight);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int padLeft = getPaddingLeft();
            int contentWidth = (r - l) - padLeft - getPaddingRight();
            int x = 0;
            int y = getPaddingTop();
            int rowHeight = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                int cw = child.getMeasuredWidth();
                int ch = child.getMeasuredHeight();
                if (x > 0 && x + hGap + cw > contentWidth) {
                    y += rowHeight + vGap;
                    x = 0;
                    rowHeight = 0;
                }
                int left = padLeft + (x == 0 ? 0 : x + hGap);
                child.layout(left, y, left + cw, y + ch);
                x = (left - padLeft) + cw;
                rowHeight = Math.max(rowHeight, ch);
            }
        }

        private View visibleChildAt(int index) {
            int seen = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                if (seen == index) return child;
                seen++;
            }
            return getChildAt(0);
        }
    }
}
