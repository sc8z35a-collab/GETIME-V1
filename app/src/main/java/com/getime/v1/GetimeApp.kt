package com.getime.v1

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.getime.v1.data.HistoryDatabase
import com.getime.v1.data.SettingsStore
import com.getime.v1.data.StateCheckpointStore
import com.getime.v1.engine.ChronoEngine
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.hardware.HapticEngine
import com.getime.v1.model.RunState
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.system.ChronoTileService
import com.getime.v1.system.ChronoWidgetProvider
import com.getime.v1.system.FloatingOverlayService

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

    @Volatile
    var isActivityInForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        instance = this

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
        val wasRunning = engine.restoreFromCheckpoint()
        if (wasRunning && settingsStore.current.liveUpdatesEnabled) {
            ChronoForegroundService.sync(this)
        }
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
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
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(ch)
    }

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        // Dispatch OS binder/service interactions safely onto the main thread (BUG-07/08 guard)
        mainHandler.post {
            ChronoWidgetProvider.updateAll(this)
            ChronoTileService.requestSync(this)

            val settings = settingsStore.current
            val needService = settings.liveUpdatesEnabled &&
                (snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART || snapshot.state == RunState.PAUSED)
            if (needService) {
                ChronoForegroundService.sync(this)
            } else {
                ChronoForegroundService.stop(this)
            }
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        val settings = settingsStore.current
        when (event) {
            ChronoEvent.START -> hapticEngine.playStartStop(settings, isStarting = true)
            ChronoEvent.PAUSE -> hapticEngine.playStartStop(settings, isStarting = false)
            ChronoEvent.LAP -> hapticEngine.playLap(settings)
            ChronoEvent.RESET -> hapticEngine.playReset(settings)
            ChronoEvent.MILESTONE -> hapticEngine.playMilestone(settings)
            ChronoEvent.PHASE_CHANGE -> hapticEngine.playPhaseOrFinish(settings, isFinalFinish = false)
            ChronoEvent.FINISHED -> {
                hapticEngine.playPhaseOrFinish(settings, isFinalFinish = true)
                // BUG-24 fix: immediately refresh widget on timer finish/overtime transition
                mainHandler.post { ChronoWidgetProvider.updateAll(this) }
            }
            ChronoEvent.PRESTART_TICK -> hapticEngine.playPrestartTick(settings)
        }
    }

    fun isFloatingOverlayRunning(): Boolean = FloatingOverlayService.isRunning

    fun toggleFloatingOverlay(enable: Boolean) {
        if (enable) {
            if (!FloatingOverlayService.isRunning) {
                try {
                    startService(Intent(this, FloatingOverlayService::class.java))
                } catch (_: Throwable) {
                }
            }
        } else {
            stopService(Intent(this, FloatingOverlayService::class.java))
        }
    }

    companion object {
        const val CHANNEL_LIVE_CHRONO = "getime_live_chrono"

        @Volatile
        lateinit var instance: GetimeApp
            private set

        fun get(context: Context): GetimeApp = context.applicationContext as GetimeApp
    }
}
