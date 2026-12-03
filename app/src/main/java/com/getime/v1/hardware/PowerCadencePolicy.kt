package com.getime.v1.hardware

import com.getime.v1.model.AppMode
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import kotlin.math.abs

/**
 * Pure, zero-allocation adaptive frame-rate & boundary-sleep policy (v2.3.0 Ultra Energy Saver).
 * Minimizes GPU, CPU, and AMOLED scanout power while preserving 120Hz tactile animations
 * and exact 0-ms timer/interval boundary accuracy.
 */
object PowerCadencePolicy {

    /**
     * Target frame rate (Hz) for ChronoSurfaceView.
     * - Tactile animations/pulses burst to native high Hz (120Hz on POCO F7, capped to 60Hz in Battery Saver)
     * - Steady-state counting drops automatically to the minimum perceptually clean rate:
     *   SECONDS -> 1Hz, TENTHS -> 10/20Hz, ms/μs -> 60Hz (30Hz Battery Saver, 15Hz Ambient Dim)
     * - IDLE / PAUSED / FINISHED -> 0Hz (loop completely parked)
     */
    fun targetDialFps(
        state: RunState,
        precision: PrecisionMode,
        showChronoRing: Boolean,
        hasActiveAnimations: Boolean,
        isAmbientDimmed: Boolean,
        isBatterySaver: Boolean,
        maxDisplayHz: Float
    ): Float {
        val safeMax = if (maxDisplayHz.isFinite()) maxDisplayHz.coerceIn(60f, 240f) else 60f
        if (hasActiveAnimations) {
            return if (isBatterySaver) 60f else safeMax
        }
        val running = (state == RunState.RUNNING || state == RunState.PRESTART)
        if (!running) return 0f

        if (state == RunState.PRESTART) {
            return if (showChronoRing && !isAmbientDimmed && !isBatterySaver) 20f else 1f
        }

        return when (precision) {
            PrecisionMode.SECONDS -> 1f
            PrecisionMode.TENTHS -> {
                if (!showChronoRing || isAmbientDimmed || isBatterySaver) 10f else 20f
            }
            PrecisionMode.HUNDREDTHS,
            PrecisionMode.MILLISECONDS,
            PrecisionMode.MICROSECONDS -> when {
                isAmbientDimmed -> 15f
                isBatterySaver -> 30f
                else -> 60f
            }
        }
    }

    /**
     * Computes exact delay (in ms) until the next render wakeup in event-driven Handler.postAtTime() mode
     * (used whenever targetFps < 60f, avoiding continuous Choreographer VSYNC wakeups).
     * Phase-locks 1Hz/10Hz wakeups to visual digit flips and clamps to any imminent engine deadline.
     */
    fun computeLowPowerDelayMs(
        targetFps: Float,
        mode: AppMode,
        displayNanos: Long,
        isOvertime: Boolean,
        nowElapsedNanos: Long,
        nextDeadlineElapsedNanos: Long?
    ): Long {
        val absNs = if (displayNanos == Long.MIN_VALUE) Long.MAX_VALUE else abs(displayNanos)
        val isCountingDown = (mode != AppMode.STOPWATCH && !isOvertime && displayNanos > 0L)

        val cadenceMs = when {
            targetFps <= 1.05f -> {
                val remInSecNs = absNs % TimeFormatter.NANOS_PER_SECOND
                val nsToNextFlip = if (isCountingDown) {
                    if (remInSecNs == 0L) TimeFormatter.NANOS_PER_SECOND else remInSecNs
                } else {
                    TimeFormatter.NANOS_PER_SECOND - remInSecNs
                }
                ((nsToNextFlip + 999_999L) / TimeFormatter.NANOS_PER_MILLI + 1L).coerceIn(4L, 1_005L)
            }
            targetFps <= 10.5f -> {
                val stepNs = 100_000_000L
                val remNs = absNs % stepNs
                val nsToNextFlip = if (isCountingDown) {
                    if (remNs == 0L) stepNs else remNs
                } else {
                    stepNs - remNs
                }
                ((nsToNextFlip + 999_999L) / TimeFormatter.NANOS_PER_MILLI + 1L).coerceIn(4L, 105L)
            }
            else -> (1000.0 / targetFps.coerceIn(1f, 60f).toDouble()).toLong().coerceAtLeast(16L)
        }

        if (nextDeadlineElapsedNanos != null) {
            val remToDeadlineNs = nextDeadlineElapsedNanos - nowElapsedNanos
            if (remToDeadlineNs <= 0L) return 1L
            val remToDeadlineMs = ((remToDeadlineNs + 999_999L) / TimeFormatter.NANOS_PER_MILLI).coerceAtLeast(1L)
            return minOf(cadenceMs, remToDeadlineMs)
        }
        return cadenceMs
    }

    /**
     * Target cadence (Hz) for FloatingOverlayService compact pill.
     */
    fun targetOverlayFps(
        state: RunState,
        precision: PrecisionMode,
        hasActiveAnimations: Boolean,
        isBatterySaver: Boolean
    ): Float {
        if (hasActiveAnimations) return 60f
        if (state != RunState.RUNNING && state != RunState.PRESTART) return 0f
        return when (precision) {
            PrecisionMode.SECONDS -> 1f
            PrecisionMode.TENTHS -> 10f
            else -> if (isBatterySaver) 10f else 20f
        }
    }
}
