package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.view.View
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.AppMode
import com.getime.v1.model.AppSettings
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.RunState

/**
 * Lightweight preview View wrapper delegating 100% to ChronoDialRenderer
 * so SettingsDialog renders pixel-identical output to ChronoSurfaceView.
 */
class ChronoDialView(
    context: Context,
    fontManager: FontManager
) : View(context) {

    private val renderer = ChronoDialRenderer(resources.displayMetrics.density, fontManager)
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
        invalidate()
    }

    fun updatePreview(newSnapshot: ChronoSnapshot) {
        snapshot = newSnapshot
        renderer.stepAnimations(snapshot, 1f / 60f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        renderer.draw(canvas, width, height, snapshot, 0f, 0f, clearBackground = false)
    }
}
