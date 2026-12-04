package com.nhb.sda;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.color.MaterialColors;
import java.util.function.Consumer;

final class Ui {
    private Ui() {}
    static int dp(Context c, float n) { return Math.round(n * c.getResources().getDisplayMetrics().density); }

    static LinearLayout column(Context c) {
        LinearLayout view = new LinearLayout(c);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    static ScrollView scroll(Context context, LinearLayout content) {
        ScrollView view = new ScrollView(context);
        view.setFillViewport(true);
        view.setClipToPadding(false);
        view.addView(content);
        return view;
    }

    static TextView text(LinearLayout parent, String label, float sp) {
        TextView view = new TextView(parent.getContext());
        view.setText(label);
        view.setTextSize(sp);
        view.setTextColor(MaterialColors.getColor(parent, com.google.android.material.R.attr.colorOnSurface));
        parent.addView(view);
        return view;
    }

    static TextView heading(LinearLayout parent, String label, float sp) {
        TextView view = text(parent, label, sp);
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    static MaterialButton button(LinearLayout parent, String label, int accent, Runnable run) {
        var button = new MaterialButton(parent.getContext(),
                null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        int[] disabled = {-android.R.attr.state_enabled};
        var originalColors = button.getTextColors();
        button.setTextColor(new ColorStateList(
                new int[][] {disabled, new int[0]},
                new int[] {originalColors.getColorForState(disabled, originalColors.getDefaultColor()), accent}));
        button.setOnClickListener(v -> run.run());
        parent.addView(button);
        return button;
    }

    static MaterialSwitch toggle(LinearLayout parent, String label, boolean checked, Consumer<Boolean> set) {
        var sw = new MaterialSwitch(parent.getContext());
        sw.setText(label);
        sw.setChecked(checked);
        sw.setMinHeight(dp(parent.getContext(), 48));
        sw.setOnCheckedChangeListener((v, value) -> set.accept(value));
        parent.addView(sw);
        return sw;
    }

    static LinearLayout card(LinearLayout parent, int surface) {
        Context context = parent.getContext();
        var card = new MaterialCardView(context);
        card.setRadius(dp(context, 25));
        card.setCardElevation(0);
        card.setStrokeWidth(dp(context, 1));
        card.setStrokeColor(ColorStateList.valueOf(MaterialColors.getColor(parent, com.google.android.material.R.attr.colorOutlineVariant)));
        card.setCardBackgroundColor(surface);
        LinearLayout body = column(context);
        int p = dp(context, 18);
        body.setPadding(p, p, p, p);
        card.addView(body);
        var layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(context, 14);
        parent.addView(card, layout);
        return body;
    }

    static void pad(LinearLayout layout, int amount) {
        int dp = dp(layout.getContext(), amount);
        layout.setPadding(dp, dp, dp, dp);
    }

    static void space(LinearLayout layout, int height) {
        layout.addView(new View(layout.getContext()), new LinearLayout.LayoutParams(1, dp(layout.getContext(), height)));
    }
}
