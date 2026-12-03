package com.getime.v1.hardware

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Display

/**
 * Ultra-low-power hardware & display telemetry manager (v2.3.0).
 * - Removes permanent 120Hz window preferredDisplayModeId locking and permanent ADPF CPU-boost clamping
 *   so Snapdragon 8s Gen 4 executes lightweight < 0.25ms frames on efficiency cores at minimum clock,
 *   while Surface.setFrameRate(..., CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS) drives adaptive panel Hz cleanly.
 * - Tracks live DisplayManager refresh rate changes and Android Battery Saver (PowerManager.isPowerSaveMode).
 */
class PerformanceManager(private val activity: Activity) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val appContext: Context = activity.applicationContext
    private val displayManager: DisplayManager? =
        appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val powerManager: PowerManager? =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private var currentDisplayId: Int = Display.DEFAULT_DISPLAY
    private var receiverRegistered: Boolean = false

    @Volatile
    var activeRefreshRateHz: Float = 60f
        private set

    @Volatile
    var maxSupportedRefreshRateHz: Float = 60f
        private set

    @Volatile
    var isPowerSaveMode: Boolean = false
        private set

    var onPowerModeChanged: ((Boolean) -> Unit)? = null

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == currentDisplayId) {
                refreshDisplayMetrics()
            }
        }
    }

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                val save = powerManager?.isPowerSaveMode == true
                if (save != isPowerSaveMode) {
                    isPowerSaveMode = save
                    onPowerModeChanged?.invoke(save)
                }
            }
        }
    }

    fun attach() {
        isPowerSaveMode = try {
            powerManager?.isPowerSaveMode == true
        } catch (_: Exception) {
            false
        }
        try {
            displayManager?.registerDisplayListener(displayListener, mainHandler)
        } catch (_: Exception) {
        }
        if (!receiverRegistered) {
            try {
                appContext.registerReceiver(
                    powerSaveReceiver,
                    IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                    Context.RECEIVER_NOT_EXPORTED
                )
                receiverRegistered = true
            } catch (_: Exception) {
            }
        }
        clearWindowRefreshRateLock()
        refreshDisplayMetrics()
    }

    fun detach() {
        try {
            displayManager?.unregisterDisplayListener(displayListener)
        } catch (_: Exception) {
        }
        if (receiverRegistered) {
            receiverRegistered = false
            try {
                appContext.unregisterReceiver(powerSaveReceiver)
            } catch (_: Exception) {
            }
        }
        clearWindowRefreshRateLock()
    }

    private fun resolveDisplay(): Display? {
        return try {
            activity.display ?: displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshDisplayMetrics() {
        try {
            val display = resolveDisplay()
            if (display == null) {
                activeRefreshRateHz = 60f
                maxSupportedRefreshRateHz = 60f
                return
            }
            currentDisplayId = display.displayId
            val currentMode = display.mode
            val bestMode = display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate } ?: currentMode

            val actualHz = display.refreshRate.takeIf { it.isFinite() && it >= 30f } ?: currentMode.refreshRate.coerceAtLeast(60f)
            val bestHz = bestMode.refreshRate.takeIf { it.isFinite() && it >= 30f } ?: actualHz

            activeRefreshRateHz = actualHz
            maxSupportedRefreshRateHz = bestHz
        } catch (_: Exception) {
        }
    }

    private fun clearWindowRefreshRateLock() {
        try {
            if (activity.isFinishing || activity.isDestroyed) return
            val window = activity.window ?: return
            val lp = window.attributes
            if (lp.preferredDisplayModeId != 0 || lp.preferredRefreshRate != 0f) {
                lp.preferredDisplayModeId = 0
                lp.preferredRefreshRate = 0f
                window.attributes = lp
            }
        } catch (_: Exception) {
        }
    }
}
