package com.chargingdisplay.display

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.chargingdisplay.data.ChargingSample

class ChargingWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        manager.updateAppWidget(ids, views(context, currentSample))
    }

    companion object {
        const val OPEN_CHARGING = "com.dexadvanced.app.OPEN_CHARGING"

        fun openPanel(context: Context, code: Int): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            launch.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(OPEN_CHARGING, true)
            return PendingIntent.getActivity(context, code, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        // The provider and test service share a process. A new process starts in the idle state.
        private var currentSample: ChargingSample? = null

        fun component(context: Context) = ComponentName(context, ChargingWidget::class.java)

        fun publish(context: Context, sample: ChargingSample?): Int {
            currentSample = sample
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(component(context))
            if (ids.isNotEmpty()) manager.updateAppWidget(ids, views(context, sample))
            return ids.size
        }

        private fun views(context: Context, sample: ChargingSample?): RemoteViews =
            RemoteViews(context.packageName, R.layout.charging_widget).apply {
                setTextViewText(R.id.widget_label, sample?.sourceLabel?.let { chargingMessage(context, it) } ?: context.getString(R.string.charging_widget_label))
                setTextViewText(R.id.widget_watts, sample?.wattText ?: "— W")
                setTextViewText(R.id.widget_details, sample?.details?.let { chargingMessage(context, it) } ?: context.getString(R.string.charging_widget_idle))
                openPanel(context, 22)?.let { setOnClickPendingIntent(R.id.widget_root, it) }
            }
    }
}
