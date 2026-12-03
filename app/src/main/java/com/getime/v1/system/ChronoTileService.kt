package com.getime.v1.system

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.getime.v1.GetimeApp
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity

class ChronoTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = GetimeApp.get(this)
        val state = app.engine.currentState()
        if (state == RunState.IDLE) {
            app.engine.start()
            // Also offer instant open if preferred, or stay headless in Quick Settings
        } else {
            app.engine.toggleStartPause()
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
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = "タップで即開始"
            }
        }
        tile.updateTile()
    }

    fun openMainApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = PendingIntent.getActivity(
            this,
            401,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        startActivityAndCollapse(pi)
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
