package com.getime.v1.hardware

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState
import kotlin.math.cos
import kotlin.math.sin

/**
 * AMOLED display guard.
 * Fixes HW-23..28:
 * - Scheduled Handler runnable enforces autoDimAfterSeconds even during untouched continuous runs
 * - Resets cachedStep = -1L when pixel shift pauses/disables so resuming never sticks at (0, 0)
 * - @Volatile shiftX/shiftY and main-thread marshalling for recordUserInteraction()
 * - Never brightens screen above user's dark-room brightness when auto-dimming
 * - Reads resources.displayMetrics.density dynamically across runtime density changes
 * - Clears FLAG_KEEP_SCREEN_ON & auto-dim timer cleanly on onPause()
 */
class DisplayGuard(private val activity: Activity) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastInteractionMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    private var isDimmed: Boolean = false
    private var isKeepScreenOnApplied: Boolean = false

    private var cachedStep: Long = -1L
    @Volatile
    var shiftX: Float = 0f
        private set
    @Volatile
    var shiftY: Float = 0f
        private set

    private var lastSettings: AppSettings = AppSettings()
    private var lastState: RunState = RunState.IDLE
    private var paused: Boolean = false

    private val autoDimRunnable = Runnable {
        if (!paused) {
            evaluateAutoDimOnUiThread()
        }
    }

    fun recordUserInteraction() {
        lastInteractionMs = SystemClock.elapsedRealtime()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (isDimmed) restoreBrightness()
            scheduleAutoDimIfNeeded()
        } else {
            mainHandler.post {
                if (isDimmed) restoreBrightness()
                scheduleAutoDimIfNeeded()
            }
        }
    }

    fun onResume() {
        paused = false
        lastInteractionMs = SystemClock.elapsedRealtime()
        updateOnUiThread(lastSettings, lastState)
    }

    fun onPause() {
        paused = true
        mainHandler.removeCallbacks(autoDimRunnable)
        if (isKeepScreenOnApplied) {
            isKeepScreenOnApplied = false
            try {
                activity.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } catch (_: Exception) {
            }
        }
        restoreBrightness()
    }

    fun updateOnUiThread(settings: AppSettings, state: RunState) {
        lastSettings = settings
        lastState = state
        if (paused || activity.isFinishing || activity.isDestroyed) return

        val keepOn = settings.keepScreenOnWhileRunning &&
            (state == RunState.RUNNING || state == RunState.PRESTART)
        if (keepOn != isKeepScreenOnApplied) {
            isKeepScreenOnApplied = keepOn
            try {
                if (keepOn) {
                    activity.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    activity.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            } catch (_: Exception) {
            }
        }
        evaluateAutoDimOnUiThread()
    }

    private fun evaluateAutoDimOnUiThread() {
        mainHandler.removeCallbacks(autoDimRunnable)
        val keepOn = lastSettings.keepScreenOnWhileRunning &&
            (lastState == RunState.RUNNING || lastState == RunState.PRESTART)
        val dimSec = lastSettings.autoDimAfterSeconds

        if (keepOn && dimSec > 0) {
            val dimMs = dimSec * 1000L
            val idleMs = (SystemClock.elapsedRealtime() - lastInteractionMs).coerceAtLeast(0L)
            if (idleMs >= dimMs) {
                if (!isDimmed) applyDimBrightness()
            } else {
                if (isDimmed) restoreBrightness()
                mainHandler.postDelayed(autoDimRunnable, (dimMs - idleMs).coerceAtLeast(100L))
            }
        } else if (isDimmed) {
            restoreBrightness()
        }
    }

    private fun scheduleAutoDimIfNeeded() {
        if (!paused) evaluateAutoDimOnUiThread()
    }

    /**
     * Thread-safe zero-allocation update of circular AMOLED pixel shift.
     * Shifts every 15s while running, and gently every 60s when paused with screen awake (HW-24, HW-28).
     */
    fun refreshPixelShift(settings: AppSettings, state: RunState) {
        val activeShift = settings.amoledPixelShift &&
            (state == RunState.RUNNING || state == RunState.PAUSED)
        if (!activeShift) {
            cachedStep = -1L
            shiftX = 0f
            shiftY = 0f
            return
        }
        val periodMs = if (state == RunState.RUNNING) 15_000L else 60_000L
        val step = (SystemClock.elapsedRealtime() / periodMs) % 24L
        if (step != cachedStep) {
            cachedStep = step
            val angle = (step.toDouble() / 24.0) * Math.PI * 2.0
            val radiusPx = 1.6f * activity.resources.displayMetrics.density
            shiftX = cos(angle).toFloat() * radiusPx
            shiftY = sin(angle).toFloat() * radiusPx
        }
    }

    private fun applyDimBrightness() {
        if (activity.isFinishing || activity.isDestroyed) return
        val window = activity.window ?: return
        // HW-26: Never brighten the screen if system brightness is already dimmer than 6%
        val currentSys = try {
            val raw = Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (raw in 0..255) raw / 255f else 1f
        } catch (_: Exception) {
            1f
        }
        if (currentSys <= DIM_BRIGHTNESS) return
        isDimmed = true
        try {
            val lp = window.attributes
            lp.screenBrightness = DIM_BRIGHTNESS
            window.attributes = lp
        } catch (_: Exception) {
        }
    }

    fun restoreBrightness() {
        if (!isDimmed) return
        isDimmed = false
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val window = activity.window ?: return
            val lp = window.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val DIM_BRIGHTNESS = 0.06f
    }
}
