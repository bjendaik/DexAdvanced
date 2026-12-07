package com.dexadvanced.notifications;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;
import android.widget.TextView;

/** Shared hover-tooltip preference and 1-second non-blocking View tooltip presenter. */
public final class HoverTooltips {
    public static final String PREFS_NAME = "appearance";
    public static final String KEY_ENABLED = "hover_tooltips";
    public static final long HOVER_DELAY_MS = 1_000L;

    @FunctionalInterface
    public interface TextSupplier {
        CharSequence get();
    }

    @FunctionalInterface
    public interface EnabledListener {
        void onChanged(boolean enabled);
    }

    private HoverTooltips() {}

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, true);
    }

    public static void setEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
    }

    public static AutoCloseable observe(Context context, EnabledListener listener) {
        SharedPreferences sp = prefs(context);
        SharedPreferences.OnSharedPreferenceChangeListener callback = (shared, key) -> {
            if (key == null || KEY_ENABLED.equals(key)) {
                listener.onChanged(shared.getBoolean(KEY_ENABLED, true));
            }
        };
        sp.registerOnSharedPreferenceChangeListener(callback);
        return () -> sp.unregisterOnSharedPreferenceChangeListener(callback);
    }

    public static void bind(View view, CharSequence text) {
        bind(view, () -> text);
    }

    public static void bind(View view, TextSupplier supplier) {
        if (view == null) return;
        view.setTooltipText(null);
        Object existing = view.getTag(R.id.tag_hover_tooltip_controller);
        if (existing instanceof Controller controller) {
            controller.updateSupplier(supplier);
            return;
        }
        Controller controller = new Controller(view, supplier);
        view.setTag(R.id.tag_hover_tooltip_controller, controller);
        controller.install();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static boolean isDarkTheme(Context context) {
        String theme = prefs(context).getString("theme", null);
        if ("DARK".equals(theme) || "AMOLED".equals(theme)) return true;
        if ("LIGHT".equals(theme)) return false;
        int night = context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return night == Configuration.UI_MODE_NIGHT_YES;
    }

    private static final class Controller {
        private final View anchor;
        private TextSupplier supplier;
        private PopupWindow popup;
        private TextView popupText;
        private boolean installed;

        private final Runnable showRunnable = new Runnable() {
            @Override
            public void run() {
                if (!anchor.isAttachedToWindow() || !anchor.isShown() || !isEnabled(anchor.getContext())) return;
                CharSequence tip = supplier != null ? supplier.get() : null;
                if (TextUtils.isEmpty(tip)) return;
                show(tip);
            }
        };

        Controller(View anchor, TextSupplier supplier) {
            this.anchor = anchor;
            this.supplier = supplier;
        }

        void updateSupplier(TextSupplier next) {
            this.supplier = next;
            if (popup != null && popup.isShowing() && popupText != null) {
                CharSequence tip = next != null ? next.get() : null;
                if (TextUtils.isEmpty(tip) || !isEnabled(anchor.getContext())) {
                    dismiss();
                } else {
                    popupText.setText(tip);
                }
            }
        }

        @SuppressLint("ClickableViewAccessibility") // Touch listener only dismisses tooltip without consuming events.
        void install() {
            if (installed) return;
            installed = true;
            anchor.setOnHoverListener((v, event) -> {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_HOVER_ENTER -> schedule();
                    case MotionEvent.ACTION_HOVER_EXIT -> cancelAndDismiss();
                    default -> {
                    }
                }
                return false;
            });
            anchor.setOnTouchListener((v, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    cancelAndDismiss();
                }
                return false;
            });
            anchor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) {}

                @Override public void onViewDetachedFromWindow(View v) {
                    cancelAndDismiss();
                }
            });
        }

        private void schedule() {
            cancelAndDismiss();
            if (!isEnabled(anchor.getContext()) || !anchor.isAttachedToWindow()) return;
            CharSequence tip = supplier != null ? supplier.get() : null;
            if (TextUtils.isEmpty(tip)) return;
            anchor.postDelayed(showRunnable, HOVER_DELAY_MS);
        }

        private void cancelAndDismiss() {
            anchor.removeCallbacks(showRunnable);
            dismiss();
        }

        private void dismiss() {
            if (popup != null) {
                try {
                    if (popup.isShowing()) popup.dismiss();
                } catch (RuntimeException ignored) {
                }
                popup = null;
                popupText = null;
            }
        }

        private void show(CharSequence tip) {
            dismiss();
            Context ctx = anchor.getContext();
            boolean dark = isDarkTheme(ctx);
            int bg = dark ? Color.parseColor("#E6E1E5") : Color.parseColor("#313033");
            int fg = dark ? Color.parseColor("#1C1B1F") : Color.parseColor("#F4EFF4");

            TextView tv = new TextView(ctx);
            tv.setText(tip);
            tv.setTextColor(fg);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tv.setMaxWidth(dp(ctx, 260));
            tv.setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6));
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(bg);
            shape.setCornerRadius(dp(ctx, 8));
            tv.setBackground(shape);

            Rect frame = new Rect();
            anchor.getWindowVisibleDisplayFrame(frame);
            int margin = dp(ctx, 8);
            int maxMeasureW = Math.max(dp(ctx, 120), Math.min(dp(ctx, 260), frame.width() - margin * 2));
            tv.measure(
                    View.MeasureSpec.makeMeasureSpec(maxMeasureW, View.MeasureSpec.AT_MOST),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            );
            int tipW = tv.getMeasuredWidth();
            int tipH = tv.getMeasuredHeight();

            int[] loc = new int[2];
            anchor.getLocationInWindow(loc);
            int gap = dp(ctx, 6);
            int x = loc[0] + (anchor.getWidth() - tipW) / 2;
            int minX = frame.left + margin;
            int maxX = Math.max(minX, frame.right - margin - tipW);
            x = Math.max(minX, Math.min(x, maxX));

            int aboveY = loc[1] - tipH - gap;
            int belowY = loc[1] + anchor.getHeight() + gap;
            int minY = frame.top + margin;
            int maxY = Math.max(minY, frame.bottom - margin - tipH);
            int y = aboveY >= minY ? aboveY : Math.min(belowY, maxY);

            PopupWindow window = new PopupWindow(
                    tv,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    false
            );
            window.setTouchable(false);
            window.setFocusable(false);
            window.setOutsideTouchable(false);
            window.setClippingEnabled(true);
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setElevation(dp(ctx, 4));
            try {
                window.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
                popup = window;
                popupText = tv;
            } catch (RuntimeException ignored) {
            }
        }

        private static int dp(Context context, int value) {
            return Math.round(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
        }
    }
}
