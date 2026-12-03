package com.getime.v1.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.getime.v1.GetimeApp
import com.getime.v1.model.TimeFormatter

/**
 * Schedules a single lightweight AlarmManager wakeup at the next engine transition boundary
 * (PRESTART end, TIMER expiry, INTERVAL phase boundary, or STOPWATCH milestone).
 * Fixes OS-24, OS-25, OS-35, OS-42 without holding a battery-draining 12-hour PARTIAL_WAKE_LOCK.
 */
object ChronoAlarmScheduler {

    private const val REQUEST_CODE_ALARM = 401

    fun sync(context: Context) {
        val app = GetimeApp.get(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarmPendingIntent(context)
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val deadlineNs = app.engine.nextDeadlineElapsedNanos(nowNs)

        if (deadlineNs == null) {
            try {
                alarmManager.cancel(pi)
            } catch (_: Exception) {
            }
            return
        }

        val triggerMs = ((deadlineNs + 500_000L) / TimeFormatter.NANOS_PER_MILLI)
            .coerceAtLeast(SystemClock.elapsedRealtime() + 1L)
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
            }
        } catch (_: SecurityException) {
            try {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            alarmManager.cancel(alarmPendingIntent(context))
        } catch (_: Exception) {
        }
    }

    private fun alarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ChronoActionReceiver::class.java)
            .setAction(ChronoActionReceiver.ACTION_ALARM_TICK)
            .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_ALARM,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
