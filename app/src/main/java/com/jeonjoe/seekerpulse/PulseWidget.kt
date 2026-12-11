package com.jeonjoe.seekerpulse

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import kotlin.concurrent.thread

/** Home-screen widget: SOL price + 24h change at a glance. Tap to refresh. */
class PulseWidget : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) updateOne(context, appWidgetManager, id)
    }

    private fun updateOne(context: Context, manager: AppWidgetManager, widgetId: Int) {
        val views = RemoteViews(context.packageName, R.layout.widget_pulse)
        val refresh = Intent(context, PulseWidget::class.java).apply {
            action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, intArrayOf(widgetId))
        }
        views.setOnClickPendingIntent(
            R.id.widgetPrice,
            PendingIntent.getBroadcast(
                context, widgetId, refresh,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        manager.updateAppWidget(widgetId, views)

        thread {
            try {
                val prefs = context.getSharedPreferences("seekerpulse", Context.MODE_PRIVATE)
                val (price, change) = Api.fetchSol(prefs.getString("cg_api_key", null))
                views.setTextViewText(R.id.widgetPrice, Fmt.price(price))
                views.setTextViewText(
                    R.id.widgetChange,
                    "24h ${Fmt.pct(change)} · Data: CoinGecko"
                )
            } catch (_: Exception) {
                views.setTextViewText(R.id.widgetChange, "offline — tap to retry")
            }
            manager.updateAppWidget(widgetId, views)
        }
    }
}
