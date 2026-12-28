package com.nhb.sda;

import android.content.Context;
import android.widget.LinearLayout;

/** Measures both sets of display controls against the space left by the app navigation. */
final class DisplayColumns extends LinearLayout {
    private static final int TWO_COLUMN_WIDTH_DP = 560;
    final LinearLayout left;
    final LinearLayout right;

    private boolean twoColumn;
    private java.util.function.Consumer<Boolean> modeListener;

    DisplayColumns(Context context) {
        super(context);
        setOrientation(VERTICAL);
        setBaselineAligned(false);
        left = Ui.column(context);
        right = Ui.column(context);
        addView(left, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(right, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
    }

    boolean isTwoColumn() { return twoColumn; }

    void setOnLayoutModeChanged(java.util.function.Consumer<Boolean> listener) {
        this.modeListener = listener;
        if (listener != null) listener.accept(twoColumn);
    }

    static boolean fitsSideBySide(int availableWidthPx, float density) {
        return availableWidthPx >= Math.round(TWO_COLUMN_WIDTH_DP * density);
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight();
        boolean columns = MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED
                && fitsSideBySide(width, getResources().getDisplayMetrics().density);
        int orientation = columns ? HORIZONTAL : VERTICAL;
        if (getOrientation() != orientation) {
            twoColumn = columns;
            setOrientation(orientation);
            int childWidth = columns ? 0 : LayoutParams.MATCH_PARENT;
            var first = new LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, columns ? 1 : 0);
            if (columns) first.setMarginEnd(Ui.dp(getContext(), 16));
            left.setLayoutParams(first);
            right.setLayoutParams(new LayoutParams(childWidth, LayoutParams.WRAP_CONTENT, columns ? 1.2f : 0f));
            if (modeListener != null) modeListener.accept(columns);
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }
}
