package com.getime.v1.system

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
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
import com.getime.v1.ui.view.TactilePusherView

/**
 * Android 16 / 17.2 Live Updates & HyperOS 3 Hyper Island background service.
 * Fixes OS-03, OS-04, OS-10..30:
 * - Strict service lifecycle state machine + latestStartId stopSelf(startId) + onDestroy handler purge
 * - Registers engine listener strictly AFTER startForeground() succeeds (eliminates DidNotStartInTime crash)
 * - Overrides onTimeout(startId, fgsType) for Android 15-17 FGS safety; uses START_NOT_STICKY while PAUSED
 * - Detaches foreground cleanly on RunState.FINISHED while keeping completion notification visible
 * - Outlined Api36_1NotificationHelper & Api37MetricStyleHelper (API 37.0 CINNAMON_BUN+)
 * - Full PRESTART, Overtime, FINISHED, and single-snapshot timestamp accuracy
 * - Strict >= 1000ms notification rate-limit cooldown & MetricStyle skip (zero rate-limit demotion)
 * - Short deadline-only WakeLock (releases while Activity is foregrounded & in plain Stopwatch)
 * - Dynamic ACTION_TIME_CHANGED / ACTION_SHUTDOWN receiver (RECEIVER_NOT_EXPORTED)
 * - Distinct action icons, explicit PAUSE/RESUME/START actions, FLAG_RECEIVER_FOREGROUND
 */
class ChronoForegroundService : Service(), ChronoListener {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var latestStartId: Int = -1
    private var destroyed: Boolean = false
    private var listenerRegistered: Boolean = false
    private var foregroundStarted: Boolean = false
    private var metricStyleActive: Boolean = false

    private var lastNotifiedSecond: Long = Long.MIN_VALUE
    private var lastNotifiedPct: Int = -1
    private var lastNotifiedOvertime: Boolean = false
    private var lastNotifyElapsedMs: Long = 0L
    @Volatile
    private var isScreenInteractive: Boolean = true

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (destroyed) return
            val app = GetimeApp.get(this@ChronoForegroundService)
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    // Screen off: cancel periodic UI progress updates; exact RTC alarm handles all deadlines in Deep Doze
                    if (ChronoAlarmScheduler.canScheduleExactAlarms(this@ChronoForegroundService)) {
                        handler.removeCallbacks(backgroundTicker)
                        releaseWakeLock()
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    val snap = app.engine.tick()
                    if (!app.isActivityInForeground && (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART)) {
                        if (!metricStyleActive) {
                            postNotificationNow(snap, force = true)
                        }
                        updateDeadlineWakeLock(app, snap)
                        scheduleNextTick(app, snap)
                    }
                }
                Intent.ACTION_TIME_CHANGED -> {
                    val snap = app.engine.snapshot()
                    if (snap.state != RunState.IDLE) {
                        postNotificationNow(snap, force = true)
                    }
                }
                Intent.ACTION_SHUTDOWN -> {
                    app.engine.persistCheckpointNow(flush = true)
                }
            }
        }
    }

    private val backgroundTicker = object : Runnable {
        override fun run() {
            if (destroyed) return
            val app = GetimeApp.get(this@ChronoForegroundService)
            // OS-10: Skip redundant background ticking while MainActivity's render loop is foregrounded
            if (app.isActivityInForeground) {
                releaseWakeLock()
                return
            }

            val snap = app.engine.tick()
            if (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART) {
                updateDeadlineWakeLock(app, snap)
                // Only update Android 16 ProgressStyle bar when screen is ON and MetricStyle is NOT active
                val needsProgressUpdate = isScreenInteractive &&
                    !metricStyleActive &&
                    snap.state != RunState.PRESTART &&
                    ((snap.mode == AppMode.TIMER && !snap.isOvertime) || snap.mode == AppMode.INTERVAL)

                if (needsProgressUpdate) {
                    val nowMs = SystemClock.elapsedRealtime()
                    val curSec = Math.floorDiv(snap.displayNanos, TimeFormatter.NANOS_PER_SECOND)
                    val curPct = (snap.dialProgressFraction * 100f).toInt().coerceIn(0, 100)
                    if (nowMs - lastNotifyElapsedMs >= PROGRESS_NOTIFY_INTERVAL_MS &&
                        (curSec != lastNotifiedSecond || kotlin.math.abs(curPct - lastNotifiedPct) >= 2 || snap.isOvertime != lastNotifiedOvertime)
                    ) {
                        lastNotifiedSecond = curSec
                        lastNotifiedPct = curPct
                        lastNotifiedOvertime = snap.isOvertime
                        postNotificationNow(snap, force = false)
                    }
                }
                scheduleNextTick(app, snap)
            } else {
                releaseWakeLock()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        activeInstance = this
        isScreenInteractive = try {
            getSystemService(PowerManager::class.java)?.isInteractive != false
        } catch (_: Exception) {
            true
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_SHUTDOWN)
        }
        try {
            registerReceiver(systemEventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        val app = GetimeApp.get(this)
        val snap = app.engine.tick()
        val settings = app.settingsStore.current

        // OS-13: On OS START_STICKY restart (intent == null), avoid flashing ghost FGS if already idle/disabled
        if (intent == null && (!settings.liveUpdatesEnabled || snap.state == RunState.IDLE || snap.state == RunState.FINISHED)) {
            markStopped()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val (notification, usedMetricStyle) = buildLiveUpdateNotification(this, snap)
        metricStyleActive = usedMetricStyle

        // Fulfill startForeground contract before checking stop conditions when started via startForegroundService
        try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            foregroundStarted = true
            serviceState = ServiceState.ACTIVE
            lastNotifyElapsedMs = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            markStopped()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // OS-12: Register ChronoListener ONLY after startForeground() succeeds
        if (!listenerRegistered) {
            app.engine.addListener(this)
            listenerRegistered = true
        }

        if (!settings.liveUpdatesEnabled || snap.state == RunState.IDLE) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
            markStopped()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (snap.state == RunState.FINISHED) {
            detachWithCompletionNotification(snap)
            return START_NOT_STICKY
        }

        val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
        updateDeadlineWakeLock(app, snap)
        scheduleTicker(active && !app.isActivityInForeground)
        // OS-26: START_NOT_STICKY while PAUSED so abandoned paused services aren't resurrected forever
        return if (active) START_STICKY else START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // OS-26: Android 15-17 mandatory FGS timeout safety — detach cleanly without crash
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        try {
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_DETACH)
                foregroundStarted = false
            }
        } catch (_: Exception) {
        }
        markStopped()
        stopSelf(startId)
    }

    override fun onDestroy() {
        destroyed = true
        // OS-11: Purge ALL callbacks & anonymous lambdas so no post-destroy wakeLock/ticker leak can occur
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        wakeLock = null
        try {
            unregisterReceiver(systemEventReceiver)
        } catch (_: Exception) {
        }
        if (listenerRegistered) {
            listenerRegistered = false
            try {
                GetimeApp.get(this).engine.removeListener(this)
            } catch (_: Exception) {
            }
        }
        if (activeInstance === this) {
            activeInstance = null
        }
        markStopped()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        handler.post {
            if (destroyed) return@post
            val app = GetimeApp.get(this)
            if (!app.settingsStore.current.liveUpdatesEnabled || snapshot.state == RunState.IDLE) {
                if (foregroundStarted) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    foregroundStarted = false
                }
                markStopped()
                stopSelf(latestStartId)
                return@post
            }
            if (snapshot.state == RunState.FINISHED) {
                detachWithCompletionNotification(snapshot)
                return@post
            }
            lastNotifiedSecond = Long.MIN_VALUE
            lastNotifiedPct = -1
            lastNotifiedOvertime = snapshot.isOvertime
            postNotificationNow(snapshot, force = true)
            val active = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
            updateDeadlineWakeLock(app, snapshot)
            scheduleTicker(active && !app.isActivityInForeground)
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        // OS-29: PHASE_CHANGE & FINISHED already trigger onStateChanged(); only MILESTONE needs an extra refresh
        if (event == ChronoEvent.MILESTONE) {
            handler.post {
                if (destroyed) return@post
                val app = GetimeApp.get(this)
                if (!app.settingsStore.current.liveUpdatesEnabled) return@post
                val snap = app.engine.snapshot()
                if (snap.state == RunState.RUNNING) {
                    postNotificationNow(snap, force = true)
                }
            }
        }
    }

    internal fun onActivityForegroundChanged(foreground: Boolean) {
        handler.post {
            if (destroyed) return@post
            val app = GetimeApp.get(this)
            val snap = app.engine.snapshot()
            val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
            if (foreground) {
                handler.removeCallbacks(backgroundTicker)
                releaseWakeLock()
            } else if (active) {
                updateDeadlineWakeLock(app, snap)
                scheduleNextTick(app, snap)
            }
        }
    }

    private fun detachWithCompletionNotification(snap: ChronoSnapshot) {
        handler.removeCallbacks(backgroundTicker)
        releaseWakeLock()
        postNotificationNow(snap, force = true)
        try {
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_DETACH)
                foregroundStarted = false
            }
        } catch (_: Exception) {
        }
        markStopped()
        stopSelf(latestStartId)
    }

    /**
     * Ultra-low-power event-driven background scheduler (v2.3.0):
     * - ZERO wakeups in STOPWATCH mode & TIMER overtime (OS Chronometer / MetricStyle ticks natively!)
     * - ZERO periodic wakeups when screen is OFF and USE_EXACT_ALARM is active (Deep Doze + hardware RTC wakeup)
     * - Single-shot exact Handler.postAtTime() directly at deadline - 10ms when screen is ON (no 1Hz polling!)
     * - Android 16 ProgressStyle bar throttled to 3s while screen is ON
     */
    private fun scheduleNextTick(app: GetimeApp, snap: ChronoSnapshot) {
        handler.removeCallbacks(backgroundTicker)
        if (destroyed || app.isActivityInForeground) return
        val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
        if (!active) return

        val exactAlarmsReady = ChronoAlarmScheduler.canScheduleExactAlarms(this)
        if (!isScreenInteractive && exactAlarmsReady) {
            // Screen OFF + USE_EXACT_ALARM active -> let SoC sleep 100% in Deep Doze
            return
        }

        val e1 = SystemClock.elapsedRealtimeNanos()
        val nowUptimeMs = SystemClock.uptimeMillis()
        val e2 = SystemClock.elapsedRealtimeNanos()
        val nowNs = e1 + ((e2 - e1) ushr 1)

        val deadlineNs = app.engine.nextDeadlineElapsedNanos(nowNs)
        val needsProgressUpdate = isScreenInteractive &&
            !metricStyleActive &&
            snap.state != RunState.PRESTART &&
            ((snap.mode == AppMode.TIMER && !snap.isOvertime) || snap.mode == AppMode.INTERVAL)

        // STOPWATCH & TIMER Overtime have no deadline and need no periodic notification refresh -> 0 wakeups!
        if (deadlineNs == null && !needsProgressUpdate) return

        val delayMs = if (deadlineNs != null) {
            val remNs = deadlineNs - nowNs
            val deadlineDelayMs = when {
                remNs <= 0L -> 1L
                remNs <= 20_000_000L -> ((remNs + 999_999L) / TimeFormatter.NANOS_PER_MILLI).coerceAtLeast(1L)
                else -> ((remNs - 10_000_000L) / TimeFormatter.NANOS_PER_MILLI).coerceAtLeast(1L)
            }
            if (needsProgressUpdate) {
                minOf(deadlineDelayMs, PROGRESS_NOTIFY_INTERVAL_MS)
            } else {
                // Single-shot sleep directly until exact deadline (zero 1s polling!)
                deadlineDelayMs
            }
        } else {
            PROGRESS_NOTIFY_INTERVAL_MS
        }
        handler.postAtTime(backgroundTicker, nowUptimeMs + delayMs)
    }

    private fun scheduleTicker(active: Boolean) {
        handler.removeCallbacks(backgroundTicker)
        if (active && !destroyed) {
            val app = GetimeApp.get(this)
            scheduleNextTick(app, app.engine.snapshot())
        }
    }

    /**
     * Zero-WakeLock Deep Doze policy (v2.3.0):
     * When USE_EXACT_ALARM is available (granted automatically on Android 16/17), NEVER hold PARTIAL_WAKE_LOCK;
     * hardware RTC ELAPSED_REALTIME_WAKEUP wakes the device at the exact millisecond out of Deep Sleep.
     * Only fall back to a brief <= 12s WakeLock if exact alarms are unavailable.
     */
    private fun updateDeadlineWakeLock(app: GetimeApp, snap: ChronoSnapshot) {
        if (destroyed || app.isActivityInForeground || ChronoAlarmScheduler.canScheduleExactAlarms(this)) {
            releaseWakeLock()
            return
        }
        val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART
        if (!active) {
            releaseWakeLock()
            return
        }
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val deadlineNs = app.engine.nextDeadlineElapsedNanos(nowNs)
        if (deadlineNs == null) {
            releaseWakeLock()
            return
        }
        val remMs = (deadlineNs - nowNs) / TimeFormatter.NANOS_PER_MILLI
        if (remMs in 0L..10_000L) {
            acquireShortWakeLock((remMs + 2_000L).coerceIn(2_000L, 12_000L))
        } else {
            releaseWakeLock()
        }
    }

    private fun acquireShortWakeLock(durationMs: Long) {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java) ?: return
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "com.getime.v1:ChronoRun").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(durationMs)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun postNotificationNow(snap: ChronoSnapshot, force: Boolean) {
        if (destroyed || !hasNotificationPermission(this)) return
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastNotifyElapsedMs < MIN_NOTIFY_INTERVAL_MS) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            val (notif, usedMetric) = buildLiveUpdateNotification(this, snap)
            metricStyleActive = usedMetric
            nm.notify(NOTIFICATION_ID, notif)
            lastNotifyElapsedMs = nowMs
        } catch (_: Exception) {
        }
    }

    private fun markStopped() {
        serviceState = ServiceState.STOPPED
    }

    private enum class ServiceState { STOPPED, STARTING, ACTIVE }

    companion object {
        const val NOTIFICATION_ID = 1001
        private const val MIN_NOTIFY_INTERVAL_MS = 1_000L
        private const val PROGRESS_NOTIFY_INTERVAL_MS = 3_000L

        @Volatile
        private var serviceState: ServiceState = ServiceState.STOPPED

        @Volatile
        private var activeInstance: ChronoForegroundService? = null

        fun isActiveNow(): Boolean = serviceState == ServiceState.ACTIVE

        fun hasNotificationPermission(context: Context): Boolean {
            return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }

        /**
         * OS-29: Accurate Live Updates promotion capability check including channel importance.
         */
        fun canPostLiveUpdates(context: Context): Boolean {
            return try {
                val nm = context.getSystemService(NotificationManager::class.java) ?: return false
                if (!nm.areNotificationsEnabled()) return false
                val ch = nm.getNotificationChannel(GetimeApp.CHANNEL_LIVE_CHRONO)
                val importanceOk = ch == null || ch.importance >= NotificationManager.IMPORTANCE_DEFAULT
                importanceOk && nm.canPostPromotedNotifications()
            } catch (_: Exception) {
                false
            }
        }

        fun onForegroundChanged(context: Context, foreground: Boolean) {
            activeInstance?.onActivityForegroundChanged(foreground)
        }

        fun sync(context: Context, allowStart: Boolean = true) {
            if (!hasNotificationPermission(context)) return
            val existing = activeInstance
            if (serviceState == ServiceState.ACTIVE && existing != null) {
                val snap = GetimeApp.get(context).engine.snapshot()
                existing.onStateChanged(snap)
                return
            }
            if (serviceState == ServiceState.STARTING || !allowStart) return
            serviceState = ServiceState.STARTING
            try {
                context.startForegroundService(Intent(context, ChronoForegroundService::class.java))
            } catch (_: Exception) {
                serviceState = ServiceState.STOPPED
                // Fallback to standard non-FGS notification if background FGS start was blocked (OS-02/35)
                val snap = GetimeApp.get(context).engine.snapshot()
                postFallbackNotification(context, snap)
            }
        }

        fun stop(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            try {
                nm?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {
            }
            if (serviceState == ServiceState.STOPPED && activeInstance == null) return
            serviceState = ServiceState.STOPPED
            try {
                context.stopService(Intent(context, ChronoForegroundService::class.java))
            } catch (_: Exception) {
            }
        }

        fun postFallbackNotification(context: Context, snap: ChronoSnapshot) {
            if (!hasNotificationPermission(context)) return
            if (snap.state == RunState.IDLE) return
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            try {
                val (notif, _) = buildLiveUpdateNotification(context, snap)
                nm.notify(NOTIFICATION_ID, notif)
            } catch (_: Exception) {
            }
        }

        fun postCompletionAndDetach(context: Context, snap: ChronoSnapshot) {
            val existing = activeInstance
            if (existing != null) {
                existing.onStateChanged(snap)
            } else {
                postFallbackNotification(context, snap)
            }
        }

        /**
         * Single-snapshot notification builder shared by FGS, fallback, and completion states.
         * Returns Pair(Notification, usedMetricStyle).
         */
        fun buildLiveUpdateNotification(context: Context, snap: ChronoSnapshot): Pair<Notification, Boolean> {
            val app = GetimeApp.get(context)
            val settings = app.settingsStore.current
            val openIntent = PendingIntent.getActivity(
                context,
                10,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val isPrestart = snap.state == RunState.PRESTART
            val isRunning = snap.state == RunState.RUNNING
            val isActive = isRunning || isPrestart
            val isPaused = snap.state == RunState.PAUSED
            val isFinished = snap.state == RunState.FINISHED
            val isCountDown = isPrestart ||
                (snap.mode == AppMode.TIMER && !snap.isOvertime) ||
                snap.mode == AppMode.INTERVAL

            val title = when {
                isPrestart -> "GETIME · 準備中"
                isFinished -> when (snap.mode) {
                    AppMode.TIMER -> "GETIME · タイマー完了"
                    AppMode.INTERVAL -> "GETIME · インターバル完了"
                    AppMode.STOPWATCH -> "GETIME · 計測完了"
                }
                snap.mode == AppMode.STOPWATCH -> if (isRunning) "GETIME · 計測中" else "GETIME · 一時停止"
                snap.mode == AppMode.TIMER -> when {
                    snap.isOvertime && isRunning -> "GETIME · 時間超過"
                    snap.isOvertime && isPaused -> "GETIME · 時間超過 (一時停止)"
                    isRunning -> "GETIME · タイマー"
                    else -> "GETIME · タイマー (一時停止)"
                }
                else -> {
                    val setInfo = if (snap.intervalTotalSets > 0) "${snap.intervalCurrentSet}/${snap.intervalTotalSets}" else "#${snap.intervalCurrentSet}"
                    val pauseSuffix = if (isPaused) " · 一時停止" else ""
                    "GETIME · ${snap.intervalPhase.label} $setInfo$pauseSuffix"
                }
            }

            val secText = TimeFormatter.formatCompact(
                snap.displayNanos,
                PrecisionMode.SECONDS,
                settings.hourDisplayMode,
                roundUpForCountdown = isActive && isCountDown
            )
            val contentText = when {
                isPrestart -> "スタートまでカウントダウン中"
                isFinished -> "タップして結果を確認 / 再スタート"
                snap.mode == AppMode.STOPWATCH -> {
                    val lapInfo = if (snap.laps.isNotEmpty()) {
                        "ラップ ${snap.laps.size} · 直前 ${TimeFormatter.formatCompact(snap.laps.last().lapNanos, PrecisionMode.HUNDREDTHS)}"
                    } else {
                        "タップしてアプリを開く"
                    }
                    if (isPaused) "$secText  |  $lapInfo" else lapInfo
                }
                snap.mode == AppMode.TIMER -> when {
                    snap.isOvertime && isRunning -> "設定時間を超過して計測中"
                    snap.isOvertime && isPaused -> {
                        val overAbs = if (snap.displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else (-snap.displayNanos).coerceAtLeast(0L)
                        "超過 +${TimeFormatter.formatCompact(overAbs, PrecisionMode.SECONDS, settings.hourDisplayMode)}"
                    }
                    isPaused -> "残り $secText"
                    else -> "カウントダウン進行中"
                }
                else -> {
                    if (isPaused) "${snap.intervalPhase.jpLabel} · 残り $secText" else "${snap.intervalPhase.jpLabel}進行中"
                }
            }

            val staticChipText = when {
                isFinished -> "DONE"
                isPaused -> "PAUSE"
                isPrestart -> "READY"
                snap.mode == AppMode.TIMER && snap.isOvertime -> "OVER"
                snap.mode == AppMode.INTERVAL -> snap.intervalPhase.label
                else -> "RUN"
            }

            // OS-30: Enforce readable accent contrast and proper category per mode
            val safeAccent = TactilePusherView.ensureReadableAgainstBg(
                settings.activeAccentColor,
                0xFF121212.toInt(),
                Color.WHITE
            )
            val category = if (snap.mode == AppMode.STOPWATCH) {
                Notification.CATEGORY_STOPWATCH
            } else {
                Notification.CATEGORY_PROGRESS
            }

            // OS-23: Derive both wallWhenMs and zeroElapsedMs from the SAME snapshot
            val wallWhenMs = app.engine.computeNotificationWhenMillis(snap)
            val zeroElapsedMs = app.engine.computeZeroElapsedRealtimeMillis(snap)

            val builder = Notification.Builder(context, GetimeApp.CHANNEL_LIVE_CHRONO)
                .setSmallIcon(R.drawable.ic_chrono_stat)
                .setContentTitle(title)
                .setContentText(contentText)
                .setContentIntent(openIntent)
                .setOngoing(!isFinished)
                .setAutoCancel(isFinished)
                .setOnlyAlertOnce(!isFinished)
                .setCategory(category)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setColor(safeAccent)

            if (isActive) {
                builder
                    .setShowWhen(true)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(isCountDown)
                    .setWhen(wallWhenMs)
            } else {
                builder
                    .setShowWhen(false)
                    .setUsesChronometer(false)
            }

            // OS-15 & OS-16: Android 16.0 extra + outlined Android 16.1+ official promotion API
            if (!isFinished) {
                builder.addExtras(Bundle().apply { putBoolean("android.requestPromotedOngoing", true) })
                if (Api36_1NotificationHelper.isAvailable()) {
                    Api36_1NotificationHelper.requestPromotedOngoing(builder)
                }
            }

            // OS-14 & OS-16: Outlined Android 17.0+ Notification.MetricStyle
            var appliedMetricStyle = false
            if (!isFinished && Api37MetricStyleHelper.isAvailable()) {
                appliedMetricStyle = Api37MetricStyleHelper.applyMetricStyle(builder, snap, zeroElapsedMs, wallWhenMs)
            }

            // OS-17: Only set shortCriticalText when NOT overridden by live Chronometer or MetricStyle
            if (!appliedMetricStyle && !isActive) {
                builder.setShortCriticalText(staticChipText)
            }

            // OS-22: Android 16 ProgressStyle fallback with elapsed direction & colored Segment (excluding PRESTART/FINISHED)
            if (!appliedMetricStyle && !isPrestart && !isFinished &&
                ((snap.mode == AppMode.TIMER && !snap.isOvertime) || snap.mode == AppMode.INTERVAL)
            ) {
                val segColor = if (snap.mode == AppMode.INTERVAL && snap.intervalPhase == com.getime.v1.model.IntervalPhase.REST) {
                    0xFF90A4AE.toInt()
                } else {
                    safeAccent
                }
                ProgressStyleHelper.applyElapsedProgressStyle(builder, snap.dialProgressFraction, segColor)
            }

            // OS-28: Explicit actions with distinct vector icons & FLAG_RECEIVER_FOREGROUND
            when {
                isPrestart -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_reset),
                            "キャンセル",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_PAUSE, 104)
                        ).build()
                    )
                }
                isRunning -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_pause),
                            "一時停止",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_PAUSE, 101)
                        ).build()
                    )
                    if (snap.mode == AppMode.STOPWATCH) {
                        builder.addAction(
                            Notification.Action.Builder(
                                Icon.createWithResource(context, R.drawable.ic_notif_lap),
                                "ラップ",
                                actionPendingIntent(context, ChronoActionReceiver.ACTION_LAP, 102)
                            ).build()
                        )
                    }
                }
                isPaused -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_play),
                            "再開",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_RESUME, 105)
                        ).build()
                    )
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_reset),
                            "リセット",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_RESET, 103)
                        ).build()
                    )
                }
                isFinished -> {
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_play),
                            "再スタート",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_START, 106)
                        ).build()
                    )
                    builder.addAction(
                        Notification.Action.Builder(
                            Icon.createWithResource(context, R.drawable.ic_notif_reset),
                            "リセット",
                            actionPendingIntent(context, ChronoActionReceiver.ACTION_RESET, 103)
                        ).build()
                    )
                }
            }

            return builder.build() to appliedMetricStyle
        }

        private fun actionPendingIntent(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, ChronoActionReceiver::class.java)
                .setAction(action)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
    }
}
