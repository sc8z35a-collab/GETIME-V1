package com.getime.v1.system

import android.app.Notification
import android.os.Build
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.AppMode
import com.getime.v1.model.RunState
import java.time.Duration
import java.time.Instant

/**
 * Outlined Android 16.1 (BAKLAVA_1) Live Update promotion helper (OS-15, OS-16).
 * Isolated into its own class so ART AOT verification never soft-fails on Android 16.0 (API 36.0).
 */
internal object Api36_1NotificationHelper {
    fun isAvailable(): Boolean {
        return try {
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPromotedOngoing(builder: Notification.Builder) {
        try {
            builder.setRequestPromotedOngoing(true)
        } catch (_: Throwable) {
        }
    }
}

/**
 * Outlined Android 17.0+ (CINNAMON_BUN) Notification.MetricStyle helper (OS-14, OS-16, OS-18, OS-19).
 * Isolated into its own class so ART AOT verification succeeds cleanly on Android 16 (API 36).
 */
internal object Api37MetricStyleHelper {
    fun isAvailable(): Boolean {
        return try {
            Build.VERSION.SDK_INT >= 37 || Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN
        } catch (_: Throwable) {
            false
        }
    }

    fun applyMetricStyle(
        builder: Notification.Builder,
        snap: ChronoSnapshot,
        zeroElapsedMs: Long,
        wallWhenMs: Long
    ): Boolean {
        return try {
            val fmt = Notification.Metric.TimeDifference.FORMAT_CHRONOMETER
            val isPrestart = snap.state == RunState.PRESTART
            val isActive = snap.state == RunState.RUNNING || isPrestart
            val isCountDown = isPrestart ||
                (snap.mode == AppMode.TIMER && !snap.isOvertime) ||
                snap.mode == AppMode.INTERVAL

            val timeMetricVal = when {
                isActive && !isCountDown -> {
                    // OS-19: Fall back to Instant overload if startOffset > device uptime (negative elapsed base)
                    if (zeroElapsedMs >= 0L) {
                        Notification.Metric.TimeDifference.forStopwatch(zeroElapsedMs, fmt)
                    } else {
                        Notification.Metric.TimeDifference.forStopwatch(Instant.ofEpochMilli(wallWhenMs), fmt)
                    }
                }
                isActive && isCountDown -> {
                    if (zeroElapsedMs >= 0L) {
                        Notification.Metric.TimeDifference.forTimer(zeroElapsedMs, fmt)
                    } else {
                        Notification.Metric.TimeDifference.forTimer(Instant.ofEpochMilli(wallWhenMs), fmt)
                    }
                }
                !isCountDown -> {
                    // OS-19: For paused Timer Overtime, pass overtime magnitude (-displayNanos), not totalElapsed
                    val pausedNs = if (snap.mode == AppMode.TIMER && snap.isOvertime) {
                        if (snap.displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else (-snap.displayNanos).coerceAtLeast(0L)
                    } else {
                        snap.totalElapsedNanos.coerceAtLeast(0L)
                    }
                    Notification.Metric.TimeDifference.forPausedStopwatch(Duration.ofNanos(pausedNs), fmt)
                }
                else -> {
                    Notification.Metric.TimeDifference.forPausedTimer(
                        Duration.ofNanos(snap.displayNanos.coerceAtLeast(0L)), fmt
                    )
                }
            }

            val label = when {
                isPrestart -> "READY"
                snap.mode == AppMode.TIMER && snap.isOvertime -> "OVER"
                snap.mode == AppMode.INTERVAL -> snap.intervalPhase.label
                else -> snap.mode.shortLabel
            }

            val metricStyle = Notification.MetricStyle()
                .addMetric(Notification.Metric(timeMetricVal, label))
                .setCriticalMetric(0)
            builder.setStyle(metricStyle)
            true
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Android 16+ Notification.ProgressStyle helper with styled Segment & elapsed direction (OS-22).
 */
internal object ProgressStyleHelper {
    fun applyElapsedProgressStyle(
        builder: Notification.Builder,
        remainingFraction: Float,
        segmentColor: Int
    ): Boolean {
        return try {
            val elapsedPct = ((1f - remainingFraction.coerceIn(0f, 1f)) * 100f).toInt().coerceIn(0, 100)
            val segment = Notification.ProgressStyle.Segment(100)
                .setColor(segmentColor)
            val progressStyle = Notification.ProgressStyle()
                .setStyledByProgress(true)
                .addProgressSegment(segment)
                .setProgress(elapsedPct)
            builder.setStyle(progressStyle)
            true
        } catch (_: Throwable) {
            false
        }
    }
}
