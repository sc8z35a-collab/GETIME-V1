package com.getime.v1.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.AppMode
import com.getime.v1.model.AppSettings
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import com.getime.v1.ui.view.TactilePusherView

/**
 * Minimal pill widget.
 * Fixes OS-41..47:
 * - Calls engine.tick() & syncs AlarmManager so background timers never count infinitely negative
 * - Single-snapshot base calculation + negative-base static fallback (zero TOCTOU skew)
 * - Responsive RemoteViews(Map<SizeF, RemoteViews>) with compact narrow layout (zero clipping at 160dp)
 * - Dynamic accent dot tint, WCAG-safe accent text color, Interval set/total & FINISHED label, user precision/hourMode
 * - Full root click target (@android:id/background) & FLAG_RECEIVER_FOREGROUND broadcast intents
 */
class ChronoWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val views = buildResponsiveViews(context)
        for (id in appWidgetIds) {
            appWidgetManager.updateAppWidget(id, views)
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        appWidgetManager.updateAppWidget(appWidgetId, buildResponsiveViews(context))
    }

    companion object {
        fun updateAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context) ?: return
            val ids = mgr.getAppWidgetIds(ComponentName(context, ChronoWidgetProvider::class.java))
            if (ids.isEmpty()) return
            val views = buildResponsiveViews(context)
            for (id in ids) {
                mgr.updateAppWidget(id, views)
            }
        }

        private fun buildResponsiveViews(context: Context): RemoteViews {
            val app = GetimeApp.get(context)
            val settings = app.settingsStore.current
            // OS-42: Reconcile expired Timer/Interval before rendering widget
            val snap = app.engine.tick()
            ChronoAlarmScheduler.sync(context)

            val compact = buildSingleLayout(context, app, settings, snap, R.layout.widget_chrono_compact, compact = true)
            val regular = buildSingleLayout(context, app, settings, snap, R.layout.widget_chrono, compact = false)

            return RemoteViews(
                mapOf(
                    SizeF(150f, 48f) to compact,
                    SizeF(230f, 52f) to regular
                )
            )
        }

        private fun buildSingleLayout(
            context: Context,
            app: GetimeApp,
            settings: AppSettings,
            snap: ChronoSnapshot,
            layoutRes: Int,
            compact: Boolean
        ): RemoteViews {
            val rv = RemoteViews(context.packageName, layoutRes)

            val isPrestart = snap.state == RunState.PRESTART
            val isActive = snap.state == RunState.RUNNING || isPrestart
            val isPaused = snap.state == RunState.PAUSED
            val isFinished = snap.state == RunState.FINISHED
            val isCountDown = isPrestart ||
                (snap.mode == AppMode.TIMER && !snap.isOvertime) ||
                snap.mode == AppMode.INTERVAL

            // OS-46: Enforce WCAG contrast on dark pill background (#D9000000) & dynamically tint active dot
            val safeAccent = TactilePusherView.ensureReadableAgainstBg(
                settings.activeAccentColor,
                0xFF000000.toInt(),
                Color.WHITE
            )
            val dotTint = when {
                isActive && snap.mode == AppMode.INTERVAL && snap.intervalPhase == com.getime.v1.model.IntervalPhase.REST ->
                    0xFFCFD8DC.toInt()
                isActive -> safeAccent
                isFinished -> safeAccent
                else -> 0x44FFFFFF
            }
            rv.setImageViewResource(R.id.widget_dot, R.drawable.ic_widget_dot_active)
            rv.setColorStateList(R.id.widget_dot, "setImageTintList", ColorStateList.valueOf(dotTint))

            if (!compact) {
                val modeLabel = when {
                    isPrestart -> "READY"
                    isFinished -> "${snap.mode.shortLabel} · DONE"
                    snap.mode == AppMode.STOPWATCH -> if (snap.laps.isNotEmpty()) "GETIME · L${snap.laps.size}" else context.getString(R.string.app_name)
                    snap.mode == AppMode.TIMER -> if (snap.isOvertime) "TIMER · OVER" else "TIMER"
                    else -> {
                        val setStr = if (snap.intervalTotalSets > 0) "${snap.intervalCurrentSet}/${snap.intervalTotalSets}" else "#${snap.intervalCurrentSet}"
                        "${snap.intervalPhase.label} $setStr"
                    }
                }
                rv.setTextViewText(R.id.widget_mode_label, modeLabel)
            }

            // OS-43: Single-snapshot base + safe fallback when negative base (startOffset > uptime)
            val baseMs = app.engine.computeZeroElapsedRealtimeMillis(snap)
            val useLiveChrono = isActive && baseMs >= 0L

            if (useLiveChrono) {
                rv.setViewVisibility(R.id.widget_chronometer, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_static_time, View.GONE)
                rv.setChronometerCountDown(R.id.widget_chronometer, isCountDown)
                rv.setChronometer(R.id.widget_chronometer, baseMs, null, true)
            } else {
                rv.setViewVisibility(R.id.widget_chronometer, View.GONE)
                rv.setViewVisibility(R.id.widget_static_time, View.VISIBLE)
                rv.setChronometer(R.id.widget_chronometer, 0L, null, false)
                val widgetPrecision = when (settings.precisionMode) {
                    PrecisionMode.SECONDS -> PrecisionMode.SECONDS
                    PrecisionMode.TENTHS -> PrecisionMode.TENTHS
                    else -> PrecisionMode.HUNDREDTHS
                }
                rv.setTextViewText(
                    R.id.widget_static_time,
                    TimeFormatter.formatCompact(
                        snap.displayNanos,
                        widgetPrecision,
                        settings.hourDisplayMode,
                        roundUpForCountdown = isActive && isCountDown
                    )
                )
            }

            val toggleLabel = when {
                isActive -> context.getString(R.string.widget_stop)
                isPaused -> context.getString(R.string.widget_go)
                else -> context.getString(R.string.widget_start)
            }
            rv.setTextViewText(R.id.widget_btn_toggle, toggleLabel)
            rv.setTextColor(R.id.widget_btn_toggle, safeAccent)

            if (!compact) {
                if (snap.state == RunState.RUNNING && snap.mode == AppMode.STOPWATCH) {
                    rv.setViewVisibility(R.id.widget_btn_lap, View.VISIBLE)
                    rv.setTextViewText(R.id.widget_btn_lap, context.getString(R.string.widget_lap))
                    rv.setOnClickPendingIntent(
                        R.id.widget_btn_lap,
                        broadcastPi(context, ChronoActionReceiver.ACTION_LAP, 202)
                    )
                } else if (isPaused || isFinished) {
                    rv.setViewVisibility(R.id.widget_btn_lap, View.VISIBLE)
                    rv.setTextViewText(R.id.widget_btn_lap, context.getString(R.string.widget_reset))
                    rv.setOnClickPendingIntent(
                        R.id.widget_btn_lap,
                        broadcastPi(context, ChronoActionReceiver.ACTION_RESET, 203)
                    )
                } else {
                    rv.setViewVisibility(R.id.widget_btn_lap, View.GONE)
                }
            }

            rv.setOnClickPendingIntent(
                R.id.widget_btn_toggle,
                broadcastPi(context, ChronoActionReceiver.ACTION_TOGGLE, 201)
            )

            // OS-47: Bind openIntent to entire widget root (@android:id/background) so no dead zones remain
            val openIntent = PendingIntent.getActivity(
                context,
                200,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            rv.setOnClickPendingIntent(android.R.id.background, openIntent)
            rv.setOnClickPendingIntent(R.id.widget_time_area, openIntent)

            return rv
        }

        private fun broadcastPi(context: Context, action: String, code: Int): PendingIntent {
            val intent = Intent(context, ChronoActionReceiver::class.java)
                .setAction(action)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            return PendingIntent.getBroadcast(
                context,
                code,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
