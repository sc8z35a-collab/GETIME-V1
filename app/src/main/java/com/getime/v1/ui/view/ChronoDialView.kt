package com.getime.v1.ui.view

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.view.View
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.AppMode
import com.getime.v1.model.AppSettings
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.RunState
import kotlin.math.roundToInt

/**
 * Lightweight preview View wrapper delegating 100% to ChronoDialRenderer
 * so SettingsDialog renders pixel-identical output to ChronoSurfaceView.
 * Fixes HW-61..62:
 * - Always renders the 60-tick circular Swiss ring in Settings preview (forceCircularMode = true)
 * - Snaps springs immediately to snapshot state (never stuck dim/mid-animation)
 * - Respects padding, backgroundColor, onMeasure UNSPECIFIED, and runtime density changes
 */
class ChronoDialView(
    context: Context,
    fontManager: FontManager
) : View(context) {

    private val renderer = ChronoDialRenderer(resources.displayMetrics.density, fontManager).apply {
        forceCircularMode = true
    }

    var forceCircularMode: Boolean
        get() = renderer.forceCircularMode
        set(value) {
            renderer.forceCircularMode = value
            invalidate()
        }

    var drawSettingsBackground: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    private var snapshot: ChronoSnapshot = ChronoSnapshot(
        mode = AppMode.STOPWATCH,
        state = RunState.IDLE,
        displayNanos = 0L,
        totalElapsedNanos = 0L,
        currentLapNanos = 0L,
        downtimeNanos = 0L,
        prestartRemainingNanos = 0L,
        dialProgressFraction = 0f,
        laps = emptyList(),
        intervalPhase = IntervalPhase.WORK,
        intervalCurrentSet = 1,
        intervalTotalSets = 8,
        isOvertime = false
    )

    fun setSettings(newSettings: AppSettings) {
        renderer.settings = newSettings
        renderer.snapAnimationsToState(snapshot)
        invalidate()
    }

    fun updatePreview(newSnapshot: ChronoSnapshot) {
        snapshot = newSnapshot
        renderer.snapAnimationsToState(snapshot)
        invalidate()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        renderer.updateDensity(resources.displayMetrics.density)
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = resources.displayMetrics.density
        val defaultW = (240 * d).roundToInt() + paddingLeft + paddingRight
        val defaultH = (160 * d).roundToInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val innerW = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val innerH = (height - paddingTop - paddingBottom).coerceAtLeast(0)
        if (innerW <= 0 || innerH <= 0) return

        canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        canvas.clipRect(0, 0, innerW, innerH)
        renderer.draw(canvas, innerW, innerH, snapshot, 0f, 0f, clearBackground = drawSettingsBackground)
        canvas.restore()
    }
}
