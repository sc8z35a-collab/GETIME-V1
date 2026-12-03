package com.getime.v1.hardware

import android.app.Activity
import android.os.SystemClock
import android.view.WindowManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState
import kotlin.math.cos
import kotlin.math.sin

/**
 * AMOLED display guard (BUG-26 fix):
 * - Avoids redundant window flag churn per frame
 * - Resets inactivity timer cleanly on resume/interaction
 * - Zero-alloc cached 1-2dp circular burn-in pixel shift
 */
class DisplayGuard(private val activity: Activity) {

    @Volatile
    private var lastInteractionMs: Long = SystemClock.elapsedRealtime()
    private var isDimmed: Boolean = false
    private var isKeepScreenOnApplied: Boolean = false
    private val density: Float = activity.resources.displayMetrics.density

    private var cachedStep: Long = -1L
    var shiftX: Float = 0f
        private set
    var shiftY: Float = 0f
        private set

    fun recordUserInteraction() {
        lastInteractionMs = SystemClock.elapsedRealtime()
        if (isDimmed) {
            restoreBrightness()
        }
    }

    fun updateOnUiThread(settings: AppSettings, state: RunState) {
        val keepOn = settings.keepScreenOnWhileRunning &&
            (state == RunState.RUNNING || state == RunState.PRESTART)
        if (keepOn != isKeepScreenOnApplied) {
            isKeepScreenOnApplied = keepOn
            if (keepOn) {
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        val dimSec = settings.autoDimAfterSeconds
        if (keepOn && dimSec > 0) {
            val idleSec = (SystemClock.elapsedRealtime() - lastInteractionMs) / 1000L
            if (idleSec >= dimSec && !isDimmed) {
                applyDimBrightness()
            }
        } else if (isDimmed) {
            restoreBrightness()
        }
    }

    /**
     * Thread-safe zero-allocation update of circular AMOLED pixel shift every 15s.
     */
    fun refreshPixelShift(settings: AppSettings, state: RunState) {
        if (!settings.amoledPixelShift || state != RunState.RUNNING) {
            shiftX = 0f
            shiftY = 0f
            return
        }
        val step = (SystemClock.elapsedRealtime() / 15_000L) % 24L
        if (step != cachedStep) {
            cachedStep = step
            val angle = (step.toDouble() / 24.0) * Math.PI * 2.0
            val radiusPx = 1.6f * density
            shiftX = cos(angle).toFloat() * radiusPx
            shiftY = sin(angle).toFloat() * radiusPx
        }
    }

    private fun applyDimBrightness() {
        isDimmed = true
        val lp = activity.window.attributes
        lp.screenBrightness = 0.06f
        activity.window.attributes = lp
    }

    fun restoreBrightness() {
        if (!isDimmed) return
        isDimmed = false
        val lp = activity.window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        activity.window.attributes = lp
    }
}
