package com.getime.v1.system

import android.content.ComponentName
import android.content.Context
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.getime.v1.GetimeApp
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter

/**
 * Quick Settings Tile (BUG-25 fix: handles FINISHED state cleanly and toggles accurately).
 */
class ChronoTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = GetimeApp.get(this)
        when (app.engine.currentState()) {
            RunState.IDLE -> app.engine.start()
            RunState.FINISHED -> {
                app.engine.reset(force = true)
                app.engine.start()
            }
            else -> app.engine.toggleStartPause()
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val app = GetimeApp.get(this)
        val snap = app.engine.snapshot()
        tile.label = "GETIME V1"
        when (snap.state) {
            RunState.RUNNING, RunState.PRESTART -> {
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = "${snap.mode.shortLabel} · 計測中"
            }
            RunState.PAUSED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "一時停止 ${TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS)}"
            }
            RunState.FINISHED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "完了 · タップで再計測"
            }
            RunState.IDLE -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "タップで即開始"
            }
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, ChronoTileService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
