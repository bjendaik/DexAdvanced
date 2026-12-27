package com.nhb.sda;

import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.util.SizeF;
import android.view.View;
import android.widget.RemoteViews;
import java.util.LinkedHashMap;

public final class TelemetryWidget extends AppWidgetProvider {
    static void updateAll(Context context) {
        var manager = AppWidgetManager.getInstance(context);
        int[] ids = manager.getAppWidgetIds(new ComponentName(context, TelemetryWidget.class));
        for (int id : ids) update(context, manager, id);
    }

    @Override public void onUpdate(Context context, AppWidgetManager manager, int[] ids) {
        for (int id : ids) update(context, manager, id);
    }

    @Override public void onAppWidgetOptionsChanged(Context context, AppWidgetManager manager, int id, Bundle options) {
        update(context, manager, id);
    }

    private static void update(Context context, AppWidgetManager manager, int id) {
        var snapshot = DexApplication.from(context).shizuku.snapshot();
        var displays = RefreshRateMonitor.screens(snapshot).stream().filter(RefreshRateMonitor::external)
                .collect(java.util.stream.Collectors.toList());
        Bundle screen = displays.size() == 1 ? displays.get(0) : null;
        ModeSpec timing = screen == null ? null : ModeSpec.tryParse(screen.getString("composerTiming", ""));
        String source = "Qualcomm";
        if (timing == null && screen != null) {
            timing = ModeSpec.of(RefreshRateMonitor.active(screen));
            source = screen.getInt("type") == DisplayDetectionManager.WIFI
                    ? context.getString(R.string.display_widget_source_miracast)
                    : context.getString(R.string.display_widget_source_android);
        } else if (screen != null && "EXTERNAL".equals(snapshot.getString("highRefreshOwnership"))) {
            source = source + " · MultiStar";
        } else if (screen != null && DisplayCapability.PacingSource.PHONE_PANEL.name().equals(snapshot.getString("pacingSource"))) {
            source = source + " · Phone Panel";
        }
        if ("EXTERNAL".equals(snapshot.getString("pacingOwnership"))) {
            source = source + context.getString(R.string.display_widget_external_app_suffix);
        }
        String rate = timing == null ? "— Hz" : RefreshRateMonitor.hz(timing.hz()) + " Hz";
        String size = timing == null
                ? (displays.isEmpty() ? context.getString(R.string.display_widget_not_connected)
                        : context.getString(R.string.display_widget_multiple_external))
                : timing.width() + " × " + timing.height();
        var layouts = new LinkedHashMap<SizeF, RemoteViews>();
        layouts.put(new SizeF(36, 36), layout(context, snapshot, rate, size, source, 0));
        layouts.put(new SizeF(92, 40), layout(context, snapshot, rate, size, source, 1));
        layouts.put(new SizeF(75, 68), layout(context, snapshot, rate, size, source, 2));
        layouts.put(new SizeF(152, 92), layout(context, snapshot, rate, size, source, 3));
        manager.updateAppWidget(id, new RemoteViews(layouts));
    }

    private static RemoteViews layout(Context context, Bundle snapshot, String rate, String size, String source, int detail) {
        var views = new RemoteViews(context.getPackageName(), R.layout.telemetry_widget);
        views.setTextViewText(R.id.widget_rate, detail == 0 ? rate.replace(" Hz", "\nHz") : rate);
        views.setTextViewTextSize(R.id.widget_rate, android.util.TypedValue.COMPLEX_UNIT_SP, detail == 0 ? 10 : 18);
        views.setTextViewText(R.id.widget_size, size);
        views.setTextViewText(R.id.widget_source, source);
        views.setTextViewText(R.id.widget_cpu, "CPU · " + snapshot.getString("cpu", "—"));
        views.setTextViewText(R.id.widget_gpu, "GPU · " + snapshot.getString("gpu", "—"));
        views.setViewVisibility(R.id.widget_size, detail > 0 ? View.VISIBLE : View.GONE);
        views.setViewVisibility(R.id.widget_source, detail == 2 && !"— Hz".equals(rate) ? View.VISIBLE : View.GONE);
        views.setViewVisibility(R.id.widget_cpu, detail == 3 ? View.VISIBLE : View.GONE);
        views.setViewVisibility(R.id.widget_gpu, detail == 3 ? View.VISIBLE : View.GONE);
        var open = DisplayModule.openPanel(context, 50);
        if (open != null) views.setOnClickPendingIntent(R.id.telemetry_root, open);
        return views;
    }
}
