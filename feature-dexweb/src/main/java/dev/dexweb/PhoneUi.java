package dev.dexweb;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

final class PhoneUi {
    private PhoneUi() {}

    static LinearLayout page(Activity activity) {
        ScrollView scroll = new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.rgb(245, 248, 246));
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(activity, 22), dp(activity, 18), dp(activity, 22), dp(activity, 28));
        scroll.addView(root);
        activity.setContentView(scroll);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        return root;
    }

    static int dp(Activity activity, int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    static TextView text(LinearLayout container, String value, int size) {
        TextView label = new TextView(container.getContext());
        label.setText(value);
        label.setTextSize(size);
        label.setTextColor(Color.rgb(21, 42, 37));
        label.setPadding(0, 5, 0, 5);
        container.addView(label, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return label;
    }

    static void heading(LinearLayout container, String title, int size) {
        text(container, title, size).setTypeface(Typeface.DEFAULT, Typeface.BOLD);
    }

    static Button button(LinearLayout container, String label, Runnable action) {
        Button button = new Button(container.getContext());
        button.setText(label);
        button.setAllCaps(false);
        button.setOnClickListener(view -> action.run());
        container.addView(button);
        return button;
    }
}
