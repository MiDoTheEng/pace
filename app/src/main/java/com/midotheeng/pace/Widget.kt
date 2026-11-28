package com.midotheeng.pace

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/** Home-screen widget: watch battery, connection and today's steps. */
class BatteryWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context)

    companion object {
        fun update(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, BatteryWidget::class.java))
            if (ids.isEmpty()) return
            val p = Prefs(ctx)
            val steps = try { Db.get(ctx).today()[0] } catch (_: Exception) { 0L }
            val status = when {
                p.address == null -> "Not paired"
                Live.state == LinkState.READY -> if (p.charging) "Charging" else "Connected"
                Live.state == LinkState.OFF -> "Disconnected"
                else -> "Connecting…"
            }
            val v = RemoteViews(ctx.packageName, R.layout.widget_battery)
            v.setTextViewText(R.id.w_battery, if (p.battery >= 0) "${p.battery}%" else "—")
            v.setTextViewText(R.id.w_name, p.watchName?.substringBefore("-") ?: "CMF Watch Pro 2")
            v.setTextViewText(R.id.w_status, status)
            v.setTextViewText(R.id.w_steps, "%,d steps".format(steps))
            v.setProgressBar(R.id.w_bar, 100, p.battery.coerceIn(0, 100), false)
            v.setOnClickPendingIntent(
                R.id.w_root,
                PendingIntent.getActivity(ctx, 10, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            mgr.updateAppWidget(ids, v)
        }
    }
}
