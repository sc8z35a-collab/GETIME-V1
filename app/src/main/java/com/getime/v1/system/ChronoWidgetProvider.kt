package com.getime.v1.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.model.AppMode
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity

/**
 * Minimal pill widget (BUG-24 fix: handles PRESTART countdown & Timer Overtime direction flip immediately).
 */
class ChronoWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val views = buildViews(context)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    companion object {
        fun updateAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, ChronoWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildViews(context)
            for (id in ids) {
                mgr.updateAppWidget(id, views)
            }
        }

        private fun buildViews(context: Context): RemoteViews {
            val app = GetimeApp.get(context)
            val settings = app.settingsStore.current
            val snap = app.engine.snapshot()
            val rv = RemoteViews(context.packageName, R.layout.widget_chrono)

            val isActive = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
            val isPaused = snap.state == RunState.PAUSED
            val isCountDown = snap.state == RunState.PRESTART ||
                (snap.mode == AppMode.TIMER && !snap.isOvertime) ||
                snap.mode == AppMode.INTERVAL

            rv.setImageViewResource(
                R.id.widget_dot,
                if (isActive) R.drawable.ic_widget_dot_active else R.drawable.ic_widget_dot_idle
            )

            val modeLabel = when {
                snap.state == RunState.PRESTART -> "READY"
                snap.mode == AppMode.STOPWATCH -> if (snap.laps.isNotEmpty()) "GETIME · L${snap.laps.size}" else "GETIME V1"
                snap.mode == AppMode.TIMER -> if (snap.isOvertime) "TIMER · OVER" else "TIMER"
                else -> "${snap.intervalPhase.label} #${snap.intervalCurrentSet}"
            }
            rv.setTextViewText(R.id.widget_mode_label, modeLabel)

            if (isActive) {
                rv.setViewVisibility(R.id.widget_chronometer, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_static_time, View.GONE)
                rv.setChronometerCountDown(R.id.widget_chronometer, isCountDown)
                rv.setChronometer(
                    R.id.widget_chronometer,
                    app.engine.computeZeroElapsedRealtimeMillis(),
                    null,
                    true
                )
            } else {
                rv.setViewVisibility(R.id.widget_chronometer, View.GONE)
                rv.setViewVisibility(R.id.widget_static_time, View.VISIBLE)
                rv.setChronometer(R.id.widget_chronometer, 0L, null, false)
                rv.setTextViewText(
                    R.id.widget_static_time,
                    TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.HUNDREDTHS)
                )
            }

            rv.setTextViewText(
                R.id.widget_btn_toggle,
                when {
                    isActive -> "STOP"
                    isPaused -> "GO"
                    else -> "START"
                }
            )
            rv.setTextColor(R.id.widget_btn_toggle, settings.activeAccentColor)

            if (snap.state == RunState.RUNNING && snap.mode == AppMode.STOPWATCH) {
                rv.setViewVisibility(R.id.widget_btn_lap, View.VISIBLE)
                rv.setTextViewText(R.id.widget_btn_lap, "LAP")
                rv.setOnClickPendingIntent(
                    R.id.widget_btn_lap,
                    broadcastPi(context, ChronoActionReceiver.ACTION_LAP, 202)
                )
            } else if (isPaused || snap.state == RunState.FINISHED) {
                rv.setViewVisibility(R.id.widget_btn_lap, View.VISIBLE)
                rv.setTextViewText(R.id.widget_btn_lap, "RST")
                rv.setOnClickPendingIntent(
                    R.id.widget_btn_lap,
                    broadcastPi(context, ChronoActionReceiver.ACTION_RESET, 203)
                )
            } else {
                rv.setViewVisibility(R.id.widget_btn_lap, View.GONE)
            }

            rv.setOnClickPendingIntent(
                R.id.widget_btn_toggle,
                broadcastPi(context, ChronoActionReceiver.ACTION_TOGGLE, 201)
            )

            val openIntent = PendingIntent.getActivity(
                context,
                200,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(R.id.widget_time_area, openIntent)

            return rv
        }

        private fun broadcastPi(context: Context, action: String, code: Int): PendingIntent {
            val intent = Intent(context, ChronoActionReceiver::class.java).setAction(action)
            return PendingIntent.getBroadcast(
                context,
                code,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
