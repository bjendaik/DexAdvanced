package com.nhb.sda;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import java.util.function.DoubleConsumer;

/** Counts rendered draws in the attached window, using monotonic time. */
final class FrameProbe extends View {
    private final Paint paint = new Paint();
    private final DoubleConsumer report;
    private final Sample sample = new Sample();
    private boolean running;
    private boolean alternate;

    FrameProbe(Context context, DoubleConsumer report) {
        super(context);
        this.report = report;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void setRunning(boolean value) {
        if (running == value) return;
        running = value;
        sample.reset();
        if (running) postInvalidateOnAnimation();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (running) postInvalidateOnAnimation();
    }

    @Override protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        sample.reset();
        if (visibility == VISIBLE && running) postInvalidateOnAnimation();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!running || getWindowVisibility() != VISIBLE || !isShown()) return;
        alternate = !alternate;
        paint.setColor(alternate ? 0xff26a69a : 0xff1976d2);
        canvas.drawRect(0, 0, getWidth(), getHeight(), paint);
        double rate = sample.onDraw(System.nanoTime());
        if (Double.isFinite(rate)) report.accept(rate);
        postInvalidateOnAnimation();
    }

    static final class Sample {
        private long first = -1, previous = -1;
        private int frames;

        void reset() { first = previous = -1; frames = 0; }

        double onDraw(long now) {
            if (previous < 0 || now <= previous || now - previous > 500_000_000L) {
                first = previous = now;
                frames = 0;
                return Double.NaN;
            }
            previous = now;
            frames++;
            long duration = now - first;
            if (duration < 1_000_000_000L) return Double.NaN;
            double rate = frames * 1_000_000_000d / duration;
            first = now;
            frames = 0;
            return rate;
        }
    }
}
