package com.getime.v1.hardware

import android.app.Activity
import android.os.SystemClock
import android.view.WindowManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.RunState
import kotlin.math.cos
import kotlin.math.sin

/**
 * Manages AMOLED screen protection: Keep-Screen-On while running,
 * optional inactivity auto-dimming, and imperceptible 1-2px burn-in pixel shift.
 */
class DisplayGuard(private val activity: Activity) {

    private var lastInteractionMs: Long = SystemClock.elapsedRealtime()
    private var isDimmed: Boolean = false
    private val density: Float = activity.resources.displayMetrics.density

    fun recordUserInteraction() {
        lastInteractionMs = SystemClock.elapsedRealtime()
        if (isDimmed) {
            restoreBrightness()
        }
    }

    fun update(settings: AppSettings, state: RunState) {
        val keepOn = settings.keepScreenOnWhileRunning &&
            (state == RunState.RUNNING || state == RunState.PRESTART)
        if (keepOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
     * Computes imperceptible sub-2dp circular pixel drift every 15 seconds to protect POCO F7 AMOLED.
     */
    fun pixelShiftOffset(settings: AppSettings, state: RunState): Pair<Float, Float> {
        if (!settings.amoledPixelShift || state != RunState.RUNNING) return 0f to 0f
        val step = (SystemClock.elapsedRealtime() / 15_000L) % 24L
        val angle = (step.toDouble() / 24.0) * Math.PI * 2.0
        val radiusPx = 1.6f * density
        return (cos(angle).toFloat() * radiusPx) to (sin(angle).toFloat() * radiusPx)
    }

    private fun applyDimBrightness() {
        isDimmed = true
        val lp = activity.window.attributes
        lp.screenBrightness = 0.06f
        activity.window.attributes = lp
    }

    fun restoreBrightness() {
        isDimmed = false
        val lp = activity.window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        activity.window.attributes = lp
    }
}
