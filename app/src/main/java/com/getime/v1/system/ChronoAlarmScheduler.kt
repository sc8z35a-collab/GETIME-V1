package com.getime.v1.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.getime.v1.GetimeApp
import com.getime.v1.model.TimeFormatter

/**
 * Deduplicated, zero-WakeLock exact RTC alarm scheduler (v2.3.0).
 * - Uses USE_EXACT_ALARM (ELAPSED_REALTIME_WAKEUP) so CPU sleeps in Deep Doze until the exact millisecond boundary.
 * - Caches lastScheduledTriggerMs to eliminate redundant AlarmManager Binder IPCs.
 */
object ChronoAlarmScheduler {

    private const val REQUEST_CODE_ALARM = 401
    private const val NO_ALARM_SCHEDULED = -1L

    @Volatile
    private var lastScheduledTriggerMs: Long = NO_ALARM_SCHEDULED

    fun canScheduleExactAlarms(context: Context): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        return try {
            alarmManager.canScheduleExactAlarms()
        } catch (_: Exception) {
            false
        }
    }

    fun sync(context: Context) {
        val app = GetimeApp.get(context)
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val deadlineNs = app.engine.nextDeadlineElapsedNanos(nowNs)

        if (deadlineNs == null) {
            if (lastScheduledTriggerMs == NO_ALARM_SCHEDULED) return
            lastScheduledTriggerMs = NO_ALARM_SCHEDULED
            try {
                alarmManager.cancel(alarmPendingIntent(context))
            } catch (_: Exception) {
            }
            return
        }

        val triggerMs = ((deadlineNs + 500_000L) / TimeFormatter.NANOS_PER_MILLI)
            .coerceAtLeast(SystemClock.elapsedRealtime() + 1L)
        if (triggerMs == lastScheduledTriggerMs) return

        val pi = alarmPendingIntent(context)
        try {
            if (alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
            }
            lastScheduledTriggerMs = triggerMs
        } catch (_: SecurityException) {
            try {
                alarmManager.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerMs, pi)
                lastScheduledTriggerMs = triggerMs
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    fun cancel(context: Context) {
        if (lastScheduledTriggerMs == NO_ALARM_SCHEDULED) return
        lastScheduledTriggerMs = NO_ALARM_SCHEDULED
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
