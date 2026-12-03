package com.getime.v1.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.getime.v1.GetimeApp
import com.getime.v1.model.RunState
import java.util.concurrent.Executors

/**
 * Internal non-exported BroadcastReceiver for widget, notification, and alarm actions.
 * Fixes OS-28d, OS-31, OS-33, OS-34:
 * - android:exported="false" isolates internal actions from external broadcasts
 * - Supports explicit ACTION_PAUSE / ACTION_RESUME / ACTION_START in addition to ACTION_TOGGLE
 * - Uses goAsync() + flushCheckpoint() so App Freezer cannot drop writes before fsync completes
 */
class ChronoActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val app = GetimeApp.get(context)

        when (action) {
            ACTION_TOGGLE -> app.engine.toggleStartPause()
            ACTION_PAUSE -> {
                val st = app.engine.currentState()
                if (st == RunState.RUNNING || st == RunState.PRESTART) {
                    app.engine.pause()
                }
            }
            ACTION_RESUME -> {
                if (app.engine.currentState() == RunState.PAUSED) {
                    app.engine.resume()
                }
            }
            ACTION_START -> {
                val st = app.engine.currentState()
                if (st == RunState.IDLE || st == RunState.FINISHED) {
                    app.engine.start()
                }
            }
            ACTION_LAP -> app.engine.recordLap()
            ACTION_RESET -> app.engine.reset()
            ACTION_ALARM_TICK -> {
                app.engine.tick()
                val nowNs = android.os.SystemClock.elapsedRealtimeNanos()
                val nextDeadline = app.engine.nextDeadlineElapsedNanos(nowNs)
                val earlyRemNs = if (nextDeadline != null) nextDeadline - nowNs else -1L
                if (earlyRemNs in 1L..25_000_000L) {
                    val pending = goAsync()
                    flushExecutor.execute {
                        try {
                            val sleepMs = (earlyRemNs + 999_999L) / 1_000_000L
                            Thread.sleep(sleepMs)
                            app.engine.tick()
                            ChronoWidgetProvider.updateAll(context)
                            ChronoAlarmScheduler.sync(context)
                            app.engine.flushCheckpoint(timeoutMs = 1_500L)
                        } catch (_: Exception) {
                        } finally {
                            pending.finish()
                        }
                    }
                    return
                }
                ChronoWidgetProvider.updateAll(context)
                ChronoAlarmScheduler.sync(context)
            }
            else -> return
        }

        // OS-33: Keep process alive until checkpoint fsync finishes before returning from onReceive()
        val pending = goAsync()
        flushExecutor.execute {
            try {
                app.engine.flushCheckpoint(timeoutMs = 1_500L)
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.getime.v1.action.TOGGLE"
        const val ACTION_PAUSE = "com.getime.v1.action.PAUSE"
        const val ACTION_RESUME = "com.getime.v1.action.RESUME"
        const val ACTION_START = "com.getime.v1.action.START"
        const val ACTION_LAP = "com.getime.v1.action.LAP"
        const val ACTION_RESET = "com.getime.v1.action.RESET"
        const val ACTION_ALARM_TICK = "com.getime.v1.action.ALARM_TICK"

        private val flushExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "getime-receiver-flush").apply { isDaemon = false }
        }
    }
}
