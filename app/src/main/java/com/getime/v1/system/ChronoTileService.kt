package com.getime.v1.system

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter

/**
 * Quick Settings Tile.
 * Fixes OS-36..40:
 * - Registers live ChronoListener while Quick Settings shade is open
 * - Guards destructive FINISHED reset/restart on secure lockscreen with unlockAndRun()
 * - Calls engine.tick() before reading state & delegates atomically to toggleStartPause()
 * - Tracks onTileAdded()/onTileRemoved() so requestSync() skips unnecessary SystemUI IPC
 * - Accurate PRESTART/Overtime subtitles, string-resource label, and TalkBack descriptions
 */
class ChronoTileService : TileService(), ChronoListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var listening = false

    override fun onTileAdded() {
        super.onTileAdded()
        setTileAdded(this, true)
        refreshTile()
    }

    override fun onTileRemoved() {
        setTileAdded(this, false)
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        setTileAdded(this, true)
        GetimeApp.get(this).engine.addListener(this)
        refreshTile()
    }

    override fun onStopListening() {
        listening = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            GetimeApp.get(this).engine.removeListener(this)
        } catch (_: Exception) {
        }
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val app = GetimeApp.get(this)
        val snap = app.engine.tick()
        val action = Runnable {
            app.engine.toggleStartPause()
            refreshTile()
        }
        // OS-37: Protect destructive FINISHED session reset against accidental lockscreen taps
        if (isLocked && isSecure && snap.state == RunState.FINISHED) {
            unlockAndRun(action)
        } else {
            action.run()
        }
    }

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        mainHandler.post {
            if (listening) refreshTile(snapshot)
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
    }

    private fun refreshTile(providedSnap: ChronoSnapshot? = null) {
        val tile = qsTile ?: return
        val app = GetimeApp.get(this)
        val snap = providedSnap ?: app.engine.tick()
        val label = getString(R.string.app_name)
        tile.label = label

        val subtitle: String
        val stateDesc: String
        when (snap.state) {
            RunState.PRESTART -> {
                tile.state = Tile.STATE_ACTIVE
                subtitle = "${snap.mode.shortLabel} · 準備中"
                stateDesc = "準備カウントダウン中"
            }
            RunState.RUNNING -> {
                tile.state = Tile.STATE_ACTIVE
                subtitle = if (snap.isOvertime) {
                    "${snap.mode.shortLabel} · 超過計測中"
                } else {
                    "${snap.mode.shortLabel} · 計測中"
                }
                stateDesc = if (snap.isOvertime) "時間超過計測中" else "計測中"
            }
            RunState.PAUSED -> {
                tile.state = Tile.STATE_INACTIVE
                subtitle = if (snap.isOvertime) {
                    val overAbs = if (snap.displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else (-snap.displayNanos).coerceAtLeast(0L)
                    "超過一時停止 +${TimeFormatter.formatCompact(overAbs, PrecisionMode.SECONDS)}"
                } else {
                    "一時停止 ${TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS)}"
                }
                stateDesc = "一時停止中"
            }
            RunState.FINISHED -> {
                tile.state = Tile.STATE_INACTIVE
                subtitle = "完了 · タップで再計測"
                stateDesc = "計測完了"
            }
            RunState.IDLE -> {
                tile.state = Tile.STATE_INACTIVE
                subtitle = "タップで即開始"
                stateDesc = "待機中"
            }
        }
        tile.subtitle = subtitle
        tile.stateDescription = stateDesc
        tile.contentDescription = "$label $subtitle"
        tile.updateTile()
    }

    companion object {
        private const val PREF_NAME = "getime_tile_meta"
        private const val KEY_ADDED = "tile_added"

        private fun setTileAdded(context: Context, added: Boolean) {
            try {
                context.applicationContext
                    .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_ADDED, added)
                    .apply()
            } catch (_: Exception) {
            }
        }

        private fun isTileAdded(context: Context): Boolean {
            return try {
                context.applicationContext
                    .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ADDED, false)
            } catch (_: Exception) {
                false
            }
        }

        fun requestSync(context: Context) {
            if (!isTileAdded(context)) return
            try {
                requestListeningState(context, ComponentName(context, ChronoTileService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
