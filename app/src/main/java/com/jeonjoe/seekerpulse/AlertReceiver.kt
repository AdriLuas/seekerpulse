package com.jeonjoe.seekerpulse

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Local price-move alert check, woken by AlarmManager roughly every 15 minutes.
 * Fetches SOL from CoinGecko; if the 24h move crosses the user's threshold,
 * posts a notification. De-duplicated to at most one alert per 6 hours.
 */
class AlertReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences("seekerpulse", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("alert_enabled", false)) return
        val threshold = prefs.getFloat("alert_pct", 5f).toDouble()
        val lastAlert = prefs.getLong("alert_last_ms", 0L)
        if (System.currentTimeMillis() - lastAlert < 6 * 60 * 60 * 1000L) return

        val pending = goAsync()
        thread {
            try {
                val apiKey = prefs.getString("cg_api_key", null)
                val (price, change) = Api.fetchSol(apiKey)
                if (price != null && change != null && abs(change) >= threshold) {
                    notify(context, price, change)
                    prefs.edit().putLong("alert_last_ms", System.currentTimeMillis()).apply()
                }
            } catch (_: Exception) {
                // Silent: next alarm will retry.
            } finally {
                pending.finish()
            }
        }
    }

    private fun notify(context: Context, price: Double, change: Double) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(
                    "price_alerts",
                    "Price alerts",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = android.app.Notification.Builder(context, "price_alerts")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("SOL moved ${Fmt.pct(change)} in 24h")
            .setContentText("SOL is ${Fmt.price(price)}. " + Fmt.plainMove("SOL", change))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(1001, notification)
        } catch (_: SecurityException) {
            // Notification permission not granted; nothing to do.
        }
    }
}
