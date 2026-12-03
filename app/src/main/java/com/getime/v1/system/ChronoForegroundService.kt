package com.getime.v1.system

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.AppMode
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import java.time.Duration

/**
 * Android 16 / 17.2 Live Updates & HyperOS 3 Hyper Island background service.
 * Fixes:
 * - BUG-07: Always calls startForeground() in onStartCommand() before stopSelf() to avoid
 *   ForegroundServiceDidNotStartInTimeException, and avoids redundant startForegroundService() calls.
 * - BUG-22: Throttles NotificationManager.notify() to <= 1 Hz on actual progress/second changes
 *   so Android 16/17 notification rate limiting never drops Live Updates.
 * - BUG-23: Uses Android 17.2 Notification.MetricStyle + Metric.TimeDifference.forStopwatch/forTimer
 *   when on CINNAMON_BUN_2+, with safe fallback to Chronometer + ProgressStyle + shortCriticalText.
 */
class ChronoForegroundService : Service(), ChronoListener {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifiedSecond: Long = Long.MIN_VALUE
    private var lastNotifiedPct: Int = -1

    private val backgroundTicker = object : Runnable {
        override fun run() {
            val app = GetimeApp.get(this@ChronoForegroundService)
            val snap = app.engine.tick()
            if (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART) {
                // BUG-22 fix: throttle notification updates to only when integer percent/second changes
                if (snap.mode != AppMode.STOPWATCH) {
                    val curSec = snap.displayNanos / TimeFormatter.NANOS_PER_SECOND
                    val curPct = (snap.dialProgressFraction * 100f).toInt().coerceIn(0, 100)
                    if (curSec != lastNotifiedSecond || curPct != lastNotifiedPct) {
                        lastNotifiedSecond = curSec
                        lastNotifiedPct = curPct
                        postNotification(snap)
                    }
                }
                handler.postDelayed(this, 250L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        GetimeApp.get(this).engine.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = GetimeApp.get(this)
        val snap = app.engine.snapshot()
        val notification = buildLiveUpdateNotification(snap)

        // BUG-07 fix: always fulfill startForeground contract cleanly before deciding to stop
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            isServiceActive = true
        } catch (_: Throwable) {
            isServiceActive = false
            stopSelf()
            return START_NOT_STICKY
        }

        if (!app.settingsStore.current.liveUpdatesEnabled || snap.state == RunState.IDLE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            isServiceActive = false
            stopSelf()
            return START_NOT_STICKY
        }

        val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
        manageWakeLock(active)
        scheduleTicker(active)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(backgroundTicker)
        releaseWakeLock()
        try {
            GetimeApp.get(this).engine.removeListener(this)
        } catch (_: Throwable) {
        }
        isServiceActive = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        handler.post {
            val app = GetimeApp.get(this)
            if (!app.settingsStore.current.liveUpdatesEnabled || snapshot.state == RunState.IDLE) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                isServiceActive = false
                stopSelf()
                return@post
            }
            lastNotifiedSecond = Long.MIN_VALUE
            lastNotifiedPct = -1
            postNotification(snapshot)
            val active = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
            manageWakeLock(active)
            scheduleTicker(active)
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        if (event == ChronoEvent.PHASE_CHANGE || event == ChronoEvent.FINISHED || event == ChronoEvent.MILESTONE) {
            handler.post {
                postNotification(GetimeApp.get(this).engine.snapshot())
            }
        }
    }

    private fun scheduleTicker(active: Boolean) {
        handler.removeCallbacks(backgroundTicker)
        if (active) {
            handler.postDelayed(backgroundTicker, 250L)
        }
    }

    private fun manageWakeLock(acquire: Boolean) {
        if (acquire) {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GETIME:ChronoRun").apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
    }

    private fun postNotification(snap: ChronoSnapshot) {
        if (!isServiceActive) return
        val nm = getSystemService(NotificationManager::class.java)
        try {
            nm.notify(NOTIFICATION_ID, buildLiveUpdateNotification(snap))
        } catch (_: Throwable) {
        }
    }

    private fun buildLiveUpdateNotification(snap: ChronoSnapshot): Notification {
        val app = GetimeApp.get(this)
        val settings = app.settingsStore.current
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isRunning = snap.state == RunState.RUNNING
        val isPaused = snap.state == RunState.PAUSED
        val isCountDown = (snap.mode == AppMode.TIMER && !snap.isOvertime) || snap.mode == AppMode.INTERVAL

        val title = when (snap.mode) {
            AppMode.STOPWATCH -> if (isRunning) "GETIME · 計測中" else if (isPaused) "GETIME · 一時停止" else "GETIME"
            AppMode.TIMER -> if (snap.isOvertime) "GETIME · 時間超過" else if (isRunning) "GETIME · タイマー" else "GETIME · 一時停止"
            AppMode.INTERVAL -> {
                val setInfo = if (snap.intervalTotalSets > 0) "${snap.intervalCurrentSet}/${snap.intervalTotalSets}" else "#${snap.intervalCurrentSet}"
                "GETIME · ${snap.intervalPhase.label} $setInfo"
            }
        }

        val timeText = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.HUNDREDTHS)
        val contentText = when (snap.mode) {
            AppMode.STOPWATCH -> {
                val lapInfo = if (snap.laps.isNotEmpty()) "ラップ ${snap.laps.size} · 直前 ${TimeFormatter.formatCompact(snap.laps.last().lapNanos, PrecisionMode.HUNDREDTHS)}" else "タップしてアプリを開く"
                if (isPaused) "$timeText  |  $lapInfo" else lapInfo
            }
            AppMode.TIMER -> if (isPaused) "残り $timeText" else "カウントダウン進行中"
            AppMode.INTERVAL -> "${snap.intervalPhase.jpLabel} · $timeText"
        }

        val chipText = when {
            isPaused -> "PAUSE"
            snap.mode == AppMode.INTERVAL -> snap.intervalPhase.label
            snap.mode == AppMode.TIMER && snap.isOvertime -> "OVER"
            snap.laps.isNotEmpty() -> "L${snap.laps.size}"
            else -> "RUN"
        }

        val builder = Notification.Builder(this, GetimeApp.CHANNEL_LIVE_CHRONO)
            .setSmallIcon(R.drawable.ic_chrono_stat)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STOPWATCH)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setColor(settings.activeAccentColor)

        if (isRunning) {
            builder
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(isCountDown)
                .setWhen(app.engine.computeNotificationWhenMillis())
                .setShortCriticalText(chipText)
        } else {
            builder
                .setShowWhen(false)
                .setUsesChronometer(false)
                .setShortCriticalText(chipText)
        }

        // Request Android 16/17 Live Update promotion
        builder.addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                builder.setRequestPromotedOngoing(true)
            } catch (_: Throwable) {
            }
        }

        // BUG-23 & 5-1: Android 17.2 Notification.MetricStyle (native stopwatch/timer live metric chip)
        var appliedMetricStyle = false
        if (isAndroid17_2OrHigher()) {
            try {
                val fmt = Notification.Metric.TimeDifference.FORMAT_CHRONOMETER
                val zeroElapsedMs = app.engine.computeZeroElapsedRealtimeMillis()
                val timeMetricVal = when {
                    isRunning && !isCountDown -> Notification.Metric.TimeDifference.forStopwatch(zeroElapsedMs, fmt)
                    isRunning && isCountDown -> Notification.Metric.TimeDifference.forTimer(zeroElapsedMs, fmt)
                    !isCountDown -> Notification.Metric.TimeDifference.forPausedStopwatch(
                        Duration.ofNanos(snap.totalElapsedNanos.coerceAtLeast(0L)), fmt
                    )
                    else -> Notification.Metric.TimeDifference.forPausedTimer(
                        Duration.ofNanos(snap.displayNanos.coerceAtLeast(0L)), fmt
                    )
                }
                val metricStyle = Notification.MetricStyle()
                    .addMetric(Notification.Metric(timeMetricVal, snap.mode.shortLabel))
                    .setCriticalMetric(0)
                builder.setStyle(metricStyle)
                appliedMetricStyle = true
            } catch (_: Throwable) {
            }
        }

        // Fallback ProgressStyle on Android 16..17.1 for Timer/Interval
        if (!appliedMetricStyle && ((snap.mode == AppMode.TIMER && !snap.isOvertime) || snap.mode == AppMode.INTERVAL)) {
            try {
                val pct = (snap.dialProgressFraction * 100f).toInt().coerceIn(0, 100)
                val progressStyle = Notification.ProgressStyle()
                    .setStyledByProgress(true)
                    .setProgress(pct)
                builder.setStyle(progressStyle)
            } catch (_: Throwable) {
            }
        }

        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_chrono_stat),
            if (isRunning) "一時停止" else "再開",
            actionPendingIntent(ChronoActionReceiver.ACTION_TOGGLE, 101)
        ).build()
        builder.addAction(toggleAction)

        if (isRunning && snap.mode == AppMode.STOPWATCH) {
            val lapAction = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_chrono_stat),
                "ラップ",
                actionPendingIntent(ChronoActionReceiver.ACTION_LAP, 102)
            ).build()
            builder.addAction(lapAction)
        } else if (isPaused || snap.state == RunState.FINISHED) {
            val resetAction = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_chrono_stat),
                "リセット",
                actionPendingIntent(ChronoActionReceiver.ACTION_RESET, 103)
            ).build()
            builder.addAction(resetAction)
        }

        return builder.build()
    }

    private fun isAndroid17_2OrHigher(): Boolean {
        return try {
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2
        } catch (_: Throwable) {
            false
        }
    }

    private fun actionPendingIntent(action: String, reqCode: Int): PendingIntent {
        val intent = Intent(this, ChronoActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            this,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        const val NOTIFICATION_ID = 1001

        @Volatile
        private var isServiceActive: Boolean = false

        fun hasNotificationPermission(context: Context): Boolean {
            return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

        fun canPostLiveUpdates(context: Context): Boolean {
            return try {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm.canPostPromotedNotifications()
            } catch (_: Throwable) {
                false
            }
        }

        fun sync(context: Context) {
            if (!hasNotificationPermission(context)) return
            // BUG-07 fix: if already running, listener updates notification directly without redundant startForegroundService
            if (isServiceActive) return
            try {
                context.startForegroundService(Intent(context, ChronoForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            if (!isServiceActive) return
            try {
                context.stopService(Intent(context, ChronoForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
