package com.getime.v1.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.getime.v1.GetimeApp

class ChronoActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = GetimeApp.get(context)
        when (intent.action) {
            ACTION_TOGGLE -> app.engine.toggleStartPause()
            ACTION_LAP -> app.engine.recordLap()
            ACTION_RESET -> app.engine.reset()
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val wasRunning = app.engine.restoreFromCheckpoint()
                if (wasRunning && app.settingsStore.current.liveUpdatesEnabled) {
                    ChronoForegroundService.sync(context)
                }
                ChronoWidgetProvider.updateAll(context)
                ChronoTileService.requestSync(context)
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.getime.v1.action.TOGGLE"
        const val ACTION_LAP = "com.getime.v1.action.LAP"
        const val ACTION_RESET = "com.getime.v1.action.RESET"
    }
}
