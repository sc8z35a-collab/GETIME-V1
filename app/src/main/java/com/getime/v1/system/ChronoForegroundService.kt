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

/**
 * Background survival + Android 16/17 Live Updates & HyperOS 3 Hyper Island notification service.
 * Strictly respects user's zero-permission-popup-on-first-launch policy: starts gracefully only when
 * notifications are permitted or updates silently without crashing.
 */
class ChronoForegroundService : Service(), ChronoListener {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var isForegroundStarted = false

    private val backgroundTicker = object : Runnable {
        override fun run() {
            val app = GetimeApp.get(this@ChronoForegroundService)
            val snap = app.engine.tick()
            if (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART) {
                // Keep ProgressStyle / critical text fresh every 1s for Timer/Interval
                if (snap.mode != AppMode.STOPWATCH) {
                    postNotification(snap)
                }
                handler.postDelayed(this, 200L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = GetimeApp.get(this)
        app.engine.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = GetimeApp.get(this)
        val snap = app.engine.snapshot()
        if (!app.settingsStore.current.liveUpdatesEnabled || snap.state == RunState.IDLE) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildLiveUpdateNotification(snap)
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            isForegroundStarted = true
        } catch (_: Throwable) {
            // Gracefully handle foreground restriction without crashing
            stopSelf()
            return START_NOT_STICKY
        }

        manageWakeLock(snap.state == RunState.RUNNING || snap.state == RunState.PRESTART)
        scheduleTicker(snap.state == RunState.RUNNING || snap.state == RunState.PRESTART)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(backgroundTicker)
        releaseWakeLock()
        try {
            GetimeApp.get(this).engine.removeListener(this)
        } catch (_: Throwable) {
        }
        isForegroundStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        val app = GetimeApp.get(this)
        if (!app.settingsStore.current.liveUpdatesEnabled || snapshot.state == RunState.IDLE) {
            stopSelf()
            return
        }
        postNotification(snapshot)
        val active = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
        manageWakeLock(active)
        scheduleTicker(active)
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        if (event == ChronoEvent.PHASE_CHANGE || event == ChronoEvent.FINISHED || event == ChronoEvent.MILESTONE) {
            postNotification(GetimeApp.get(this).engine.snapshot())
        }
    }

    private fun scheduleTicker(active: Boolean) {
        handler.removeCallbacks(backgroundTicker)
        if (active) {
            handler.postDelayed(backgroundTicker, 200L)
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
                // Refresh partial wakelock cleanly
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
        if (!isForegroundStarted) return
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
            AppMode.STOPWATCH -> if (isRunning) "GETIME · 計測中" else if (isPaused) "GETIME · 一時停止" else "GETIME · 準備中"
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
            snap.mode == AppMode.INTERVAL -> "${snap.intervalPhase.label}"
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
        } else {
            builder
                .setShowWhen(false)
                .setUsesChronometer(false)
                .setShortCriticalText(chipText)
        }

        // Request Android 16/17 Live Update promotion (status bar chip + lockscreen + Hyper Island)
        val extras = Bundle().apply {
            putBoolean("android.requestPromotedOngoing", true)
        }
        builder.addExtras(extras)
        if (Build.VERSION.SDK_INT >= 37) {
            try {
                builder.setRequestPromotedOngoing(true)
            } catch (_: Throwable) {
            }
        }

        // ProgressStyle for Timer / Interval (qualifies directly for Android 16/17 Live Updates)
        if (snap.mode == AppMode.TIMER && !snap.isOvertime || snap.mode == AppMode.INTERVAL) {
            try {
                val pct = (snap.dialProgressFraction * 100f).toInt().coerceIn(0, 100)
                val progressStyle = Notification.ProgressStyle()
                    .setStyledByProgress(true)
                    .setProgress(pct)
                builder.setStyle(progressStyle)
            } catch (_: Throwable) {
            }
        }

        // Action 1: Pause / Resume
        val toggleAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_chrono_stat),
            if (isRunning) "一時停止" else "再開",
            actionPendingIntent(ChronoActionReceiver.ACTION_TOGGLE, 101)
        ).build()
        builder.addAction(toggleAction)

        // Action 2: Lap (when running in stopwatch) or Reset (when paused)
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
            val intent = Intent(context, ChronoForegroundService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (_: Throwable) {
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, ChronoForegroundService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
