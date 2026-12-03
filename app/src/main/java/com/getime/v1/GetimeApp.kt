package com.getime.v1

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.getime.v1.data.HistoryDatabase
import com.getime.v1.data.SettingsStore
import com.getime.v1.data.StateCheckpointStore
import com.getime.v1.engine.ChronoEngine
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.hardware.HapticEngine
import com.getime.v1.model.AppMode
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState
import com.getime.v1.system.ChronoAlarmScheduler
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.system.ChronoTileService
import com.getime.v1.system.ChronoWidgetProvider
import com.getime.v1.system.FloatingOverlayService
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Application orchestrator.
 * Fixes OS-01..10:
 * - Never starts FGS unconditionally on non-exempt background cold starts (OS-02)
 * - Registers SettingsStore listener to sync engine, FGS, widgets, alarms, and overlays (OS-05)
 * - Coalesces onStateChanged Binder IPC bursts on mainHandler (OS-04, OS-09)
 * - Preserves FINISHED completion notification instead of immediately cancelling FGS (OS-03)
 * - Notifies ChronoForegroundService when Activity enters/leaves foreground (OS-10)
 * - Safe toggleFloatingOverlay() with status result, concurrent start guard, and state observers (OS-08)
 */
class GetimeApp : Application(), ChronoListener {

    lateinit var settingsStore: SettingsStore
        private set
    lateinit var checkpointStore: StateCheckpointStore
        private set
    lateinit var historyDb: HistoryDatabase
        private set
    lateinit var hapticEngine: HapticEngine
        private set
    lateinit var fontManager: FontManager
        private set
    lateinit var engine: ChronoEngine
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val overlayListeners = CopyOnWriteArraySet<(Boolean) -> Unit>()
    private val overlayStartInFlight = AtomicBoolean(false)

    @Volatile
    var isActivityInForeground: Boolean = false
        private set

    private var lastTileState: RunState? = null
    private var lastTileMode: AppMode? = null
    private var lastTileOvertime: Boolean? = null

    private val coalescedStateSyncRunnable = Runnable {
        performCoalescedOsSync(allowFgsStart = isActivityInForeground)
    }

    override fun onCreate() {
        super.onCreate()

        settingsStore = SettingsStore(this)
        checkpointStore = StateCheckpointStore(this)
        historyDb = HistoryDatabase(this)
        hapticEngine = HapticEngine(this)
        fontManager = FontManager(assets)
        engine = ChronoEngine(
            settingsProvider = { settingsStore.current },
            checkpointStore = checkpointStore,
            historyDb = historyDb
        )

        createNotificationChannel()
        engine.addListener(this)
        settingsStore.addListener(::onSettingsUpdated)

        // Restore idempotently without starting FGS from non-exempt background cold start (OS-02)
        engine.restoreFromCheckpoint()
        ChronoAlarmScheduler.sync(this)
    }

    fun setActivityForeground(foreground: Boolean) {
        if (isActivityInForeground == foreground) return
        isActivityInForeground = foreground
        ChronoForegroundService.onForegroundChanged(this, foreground)
        if (foreground) {
            // Now in foreground (FGS-exempt): reconcile FGS if running/paused & Live Updates enabled
            reconcileLiveUpdateService(allowFgsStart = true)
        }
    }

    /**
     * Called from BootRecoveryReceiver (BOOT_COMPLETED / MY_PACKAGE_REPLACED, which is FGS-exempt).
     */
    fun reconcileAfterBootOrUpgrade() {
        engine.restoreFromCheckpoint()
        mainHandler.post {
            performCoalescedOsSync(allowFgsStart = true)
        }
    }

    fun reconcileLiveUpdateService(allowFgsStart: Boolean = isActivityInForeground) {
        val settings = settingsStore.current
        val snap = engine.snapshot()
        val needOngoingService = settings.liveUpdatesEnabled &&
            (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART || snap.state == RunState.PAUSED)

        if (needOngoingService) {
            if (allowFgsStart || ChronoForegroundService.isActiveNow()) {
                ChronoForegroundService.sync(this, allowStart = allowFgsStart)
            } else {
                // Non-exempt background context: post/update standard notification without FGS crash
                ChronoForegroundService.postFallbackNotification(this, snap)
            }
        } else if (snap.state == RunState.FINISHED && settings.liveUpdatesEnabled) {
            // OS-03: Detach FGS if active and leave completion notification with Restart/Reset visible
            ChronoForegroundService.postCompletionAndDetach(this, snap)
        } else {
            ChronoForegroundService.stop(this)
        }
    }

    private var lastOsSyncedSettings: AppSettings? = null

    private fun onSettingsUpdated(newSettings: AppSettings) {
        engine.onSettingsChanged(newSettings)
        val prev = lastOsSyncedSettings
        // Skip OS-level Widget/Alarm/Notification Binder IPCs when only local UI sliders changed
        val affectsOs = prev == null ||
            prev.activeAccentColor != newSettings.activeAccentColor ||
            prev.liveUpdatesEnabled != newSettings.liveUpdatesEnabled ||
            prev.precisionMode != newSettings.precisionMode ||
            prev.timerDurationSeconds != newSettings.timerDurationSeconds ||
            prev.timerAllowOvertime != newSettings.timerAllowOvertime ||
            prev.intervalConfig != newSettings.intervalConfig ||
            prev.milestone != newSettings.milestone
        if (!affectsOs) return
        lastOsSyncedSettings = newSettings
        mainHandler.removeCallbacks(coalescedStateSyncRunnable)
        mainHandler.postDelayed(coalescedStateSyncRunnable, 120L)
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_LIVE_CHRONO,
            "計測ステータス (Live Updates)",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "バックグラウンド計測およびステータスバー・Hyper Islandへのリアルタイム表示"
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        // OS-04 & OS-09: Coalesce rapid state updates on mainHandler
        mainHandler.removeCallbacks(coalescedStateSyncRunnable)
        mainHandler.post(coalescedStateSyncRunnable)
    }

    private fun performCoalescedOsSync(allowFgsStart: Boolean) {
        val snap = engine.snapshot()
        ChronoWidgetProvider.updateAll(this)
        ChronoAlarmScheduler.sync(this)

        // OS-39: Only request QS Tile sync when tile-visible state actually changed
        if (snap.state != lastTileState || snap.mode != lastTileMode || snap.isOvertime != lastTileOvertime) {
            lastTileState = snap.state
            lastTileMode = snap.mode
            lastTileOvertime = snap.isOvertime
            ChronoTileService.requestSync(this)
        }

        reconcileLiveUpdateService(allowFgsStart = allowFgsStart)
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        val settings = settingsStore.current
        // OS-06: HapticEngine dispatches on its own HandlerThread — zero render-thread Binder stall
        when (event) {
            ChronoEvent.START -> hapticEngine.playStartStop(settings, isStarting = true)
            ChronoEvent.PAUSE -> hapticEngine.playStartStop(settings, isStarting = false)
            ChronoEvent.LAP -> hapticEngine.playLap(settings)
            ChronoEvent.RESET -> hapticEngine.playReset(settings)
            ChronoEvent.MILESTONE -> hapticEngine.playMilestone(settings)
            ChronoEvent.PHASE_CHANGE -> hapticEngine.playPhaseOrFinish(settings, isFinalFinish = false)
            ChronoEvent.FINISHED -> hapticEngine.playPhaseOrFinish(settings, isFinalFinish = true)
            ChronoEvent.PRESTART_TICK -> hapticEngine.playPrestartTick(settings)
        }
    }

    fun isFloatingOverlayRunning(): Boolean = FloatingOverlayService.isRunning

    fun addOverlayStateListener(listener: (Boolean) -> Unit) {
        overlayListeners.add(listener)
    }

    fun removeOverlayStateListener(listener: (Boolean) -> Unit) {
        overlayListeners.remove(listener)
    }

    internal fun notifyOverlayRunningChanged(running: Boolean) {
        overlayStartInFlight.set(false)
        mainHandler.post {
            for (l in overlayListeners) {
                try {
                    l(running)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Starts or stops FloatingOverlayService safely with concurrent-start guard and boolean feedback (OS-08, OS-50).
     */
    fun toggleFloatingOverlay(enable: Boolean): Boolean {
        return if (enable) {
            if (!Settings.canDrawOverlays(this)) return false
            if (FloatingOverlayService.isRunning) return true
            if (!overlayStartInFlight.compareAndSet(false, true)) return true
            try {
                val intent = Intent(this, FloatingOverlayService::class.java)
                if (ChronoForegroundService.hasNotificationPermission(this)) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                true
            } catch (_: Exception) {
                overlayStartInFlight.set(false)
                false
            }
        } else {
            overlayStartInFlight.set(false)
            try {
                stopService(Intent(this, FloatingOverlayService::class.java))
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    companion object {
        const val CHANNEL_LIVE_CHRONO = "getime_live_chrono"

        fun get(context: Context): GetimeApp = context.applicationContext as GetimeApp
    }
}
