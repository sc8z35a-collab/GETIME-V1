package com.getime.v1.hardware

import android.content.Context
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.HapticProfile

/**
 * Precision X-axis linear motor haptic engine tuned for POCO F7 / Android 16+.
 * Uses Android 16 BasicEnvelopeBuilder when supported, with mechanical-chronograph
 * VibrationEffect.Composition primitive dual-impulse and amplitude fallback.
 * Strictly silent (zero audio code).
 */
class HapticEngine(context: Context) {

    private val vibrator: Vibrator =
        context.getSystemService(VibratorManager::class.java).defaultVibrator

    private val touchAttrs = VibrationAttributes.Builder()
        .setUsage(VibrationAttributes.USAGE_TOUCH)
        .build()

    private val alarmAttrs = VibrationAttributes.Builder()
        .setUsage(VibrationAttributes.USAGE_ALARM)
        .build()

    private val supportsEnvelope: Boolean = try {
        vibrator.areEnvelopeEffectsSupported()
    } catch (_: Throwable) {
        false
    }

    private val supportsClick: Boolean = try {
        vibrator.areAllPrimitivesSupported(
            VibrationEffect.Composition.PRIMITIVE_CLICK,
            VibrationEffect.Composition.PRIMITIVE_TICK
        )
    } catch (_: Throwable) {
        false
    }

    private val supportsLowTick: Boolean = try {
        vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)
    } catch (_: Throwable) {
        false
    }

    fun playStartStop(settings: AppSettings, isStarting: Boolean) {
        if (!settings.hapticsEnabled || !settings.hapticOnStartStop || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.05f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildMechanicalPusher(intensity, isStarting)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, if (isStarting) 26L else 20L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playLap(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnLap || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.05f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildCrispLapTick(intensity)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity * 0.85f)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, 18L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playReset(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnReset || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.05f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildMechanicalReset(intensity)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity * 0.7f)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity * 0.9f, 30L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playMilestone(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnMilestone || !settings.milestone.hapticPulse || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.1f, 1.0f)
        val effect = buildDoublePulse(intensity)
        vibrateSafe(effect, touchAttrs)
    }

    fun playPhaseOrFinish(settings: AppSettings, isFinalFinish: Boolean) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.15f, 1.0f)
        val effect = if (isFinalFinish) buildTripleFinish(intensity) else buildDoublePulse(intensity)
        vibrateSafe(effect, alarmAttrs)
    }

    fun playPrestartTick(settings: AppSettings) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        vibrateSafe(buildMicroTick(settings.hapticIntensity * 0.75f), touchAttrs)
    }

    fun playUiTick(settings: AppSettings) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        vibrateSafe(buildMicroTick(settings.hapticIntensity * 0.45f), touchAttrs)
    }

    private fun buildMechanicalPusher(intensity: Float, isStarting: Boolean): VibrationEffect {
        // Dual-impulse mechanical chronograph pusher feel: crisp engagement + subtle spring detent
        if (supportsEnvelope) {
            try {
                val sharp = if (isStarting) 0.92f else 0.78f
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(sharp)
                    .addControlPoint(intensity, sharp, 10L)
                    .addControlPoint(0.0f, 0.4f, 14L)
                    .addControlPoint(intensity * 0.45f, 0.85f, 8L)
                    .addControlPoint(0.0f, 0.2f, 10L)
                    .build()
            } catch (_: Throwable) {
                // Fall through to primitive composition
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    (intensity * if (isStarting) 0.52f else 0.36f).coerceIn(0.05f, 1f),
                    16
                )
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(20, 255)
        val sub = (amp * 0.45f).toInt().coerceIn(15, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 10, 16, 6), intArrayOf(0, amp, 0, sub), -1)
    }

    private fun buildCrispLapTick(intensity: Float): VibrationEffect {
        if (supportsEnvelope) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(0.95f)
                    .addControlPoint(intensity * 0.92f, 0.95f, 8L)
                    .addControlPoint(0.0f, 0.3f, 8L)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, intensity, 0)
                .compose()
        }
        val amp = (intensity * 235).toInt().coerceIn(20, 255)
        return VibrationEffect.createOneShot(9L, amp)
    }

    private fun buildMechanicalReset(intensity: Float): VibrationEffect {
        if (supportsEnvelope) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(0.35f)
                    .addControlPoint(intensity * 0.8f, 0.32f, 16L)
                    .addControlPoint(0.0f, 0.15f, 14L)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsLowTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, intensity * 0.9f, 0)
                .compose()
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity * 0.65f, 0)
                .compose()
        }
        val amp = (intensity * 190).toInt().coerceIn(20, 255)
        return VibrationEffect.createOneShot(14L, amp)
    }

    private fun buildMicroTick(intensity: Float): VibrationEffect {
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, (intensity * 0.72f).coerceIn(0.05f, 1f), 0)
                .compose()
        }
        val amp = (intensity * 170).toInt().coerceIn(15, 255)
        return VibrationEffect.createOneShot(6L, amp)
    }

    private fun buildStrongPulse(intensity: Float, durationMs: Long): VibrationEffect {
        val amp = (intensity * 255).toInt().coerceIn(40, 255)
        return VibrationEffect.createOneShot(durationMs, amp)
    }

    private fun buildDoublePulse(intensity: Float): VibrationEffect {
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 95)
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(30, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 14, 85, 14), intArrayOf(0, amp, 0, amp), -1)
    }

    private fun buildTripleFinish(intensity: Float): VibrationEffect {
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 110)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 110)
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(40, 255)
        return VibrationEffect.createWaveform(
            longArrayOf(0, 20, 95, 20, 95, 36),
            intArrayOf(0, amp, 0, amp, 0, amp),
            -1
        )
    }

    private fun vibrateSafe(effect: VibrationEffect, attrs: VibrationAttributes) {
        try {
            if (vibrator.hasVibrator()) {
                vibrator.vibrate(effect, attrs)
            }
        } catch (_: Throwable) {
            // Never crash on restricted device states
        }
    }
}
