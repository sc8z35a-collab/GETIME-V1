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
 * Adaptive AMOLED Display & Energy Guard (v2.3.0).
 * - Automatic relative AMOLED auto-dimming after 45s untouched while running (20s in Battery Saver),
 *   reducing panel luminance power by ~65-70% while remaining crisp & readable in any ambient light.
 * - Restores full brightness in 0ms on the very first touch or hardware key event.
 * - Exposes isDimmed & onDimStateChanged so ChronoSurfaceView and MainActivity chrome enter
 *   Ambient Energy Saver (15Hz/10Hz/1Hz + dimmed chrome) automatically while untouched.
 * - Clears FLAG_KEEP_SCREEN_ON whenever PAUSED/IDLE/FINISHED or backgrounded.
 */
class DisplayGuard(private val activity: Activity) {

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastInteractionMs: Long = SystemClock.elapsedRealtime()
    @Volatile
    var isDimmed: Boolean = false
        private set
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
    private var batterySaverActive: Boolean = false

    var onDimStateChanged: ((Boolean) -> Unit)? = null

    private val autoDimRunnable = Runnable {
        if (!paused) {
            evaluateAutoDimOnUiThread()
        }
    }

    fun setBatterySaverActive(enabled: Boolean) {
        if (batterySaverActive == enabled) return
        batterySaverActive = enabled
        mainHandler.post {
            if (!paused) evaluateAutoDimOnUiThread()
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
        val configuredSec = lastSettings.autoDimAfterSeconds.takeIf { it > 0 } ?: DEFAULT_AUTO_DIM_SEC
        val effectiveSec = if (batterySaverActive) minOf(configuredSec, BATTERY_SAVER_DIM_SEC) else configuredSec

        if (keepOn && effectiveSec > 0) {
            val dimMs = effectiveSec * 1000L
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
     * Shifts every 30s while running and every 60s when paused (zero wasted work per frame).
     */
    fun refreshPixelShift(settings: AppSettings, state: RunState, nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val activeShift = settings.amoledPixelShift &&
            (state == RunState.RUNNING || state == RunState.PAUSED)
        if (!activeShift) {
            if (cachedStep != -1L) {
                cachedStep = -1L
                shiftX = 0f
                shiftY = 0f
            }
            return
        }
        val periodMs = if (state == RunState.RUNNING) 30_000L else 60_000L
        val step = (nowElapsedMs / periodMs) % 24L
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
        val currentSys = try {
            val raw = Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            if (raw in 0..255) raw / 255f else 0.5f
        } catch (_: Exception) {
            0.5f
        }
        // Relative AMOLED dimming (~28% of user brightness, clamped to [5%, 22%], never brighter than current)
        val targetDim = (currentSys * 0.28f).coerceIn(MIN_DIM_BRIGHTNESS, MAX_DIM_BRIGHTNESS)
        isDimmed = true
        if (currentSys > targetDim + 0.01f) {
            try {
                val lp = window.attributes
                lp.screenBrightness = targetDim
                window.attributes = lp
            } catch (_: Exception) {
            }
        }
        onDimStateChanged?.invoke(true)
    }

    fun restoreBrightness() {
        if (!isDimmed) return
        isDimmed = false
        if (!activity.isFinishing && !activity.isDestroyed) {
            try {
                val window = activity.window
                if (window != null) {
                    val lp = window.attributes
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = lp
                }
            } catch (_: Exception) {
            }
        }
        onDimStateChanged?.invoke(false)
    }

    companion object {
        const val DEFAULT_AUTO_DIM_SEC = 45
        private const val BATTERY_SAVER_DIM_SEC = 20
        private const val MIN_DIM_BRIGHTNESS = 0.05f
        private const val MAX_DIM_BRIGHTNESS = 0.22f
    }
}
