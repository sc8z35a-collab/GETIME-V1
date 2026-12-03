package com.getime.v1.hardware

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.getime.v1.model.AppSettings
import com.getime.v1.model.HapticProfile

/**
 * Cutting-edge Android 16 / 17.2 X-axis linear motor haptic engine for POCO F7.
 * - Uses Android 17.2 VibrationEffect.Builder + Envelope + Preset timeline API when available
 * - Falls back gracefully to Android 16 BasicEnvelopeBuilder -> Composition primitives -> Waveform
 * - Two-stage physical mechanical switch feel: press-down engagement + finger-lift spring return
 * - Strictly silent (zero audio code)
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

    private val supportsV17Builder: Boolean = try {
        Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2
    } catch (_: Throwable) {
        false
    }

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

    private val supportsThud: Boolean = try {
        vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_THUD)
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
        val intensity = settings.hapticIntensity.coerceIn(0.08f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildMechanicalColumnWheelPusher(intensity, isStarting)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, if (isStarting) 28L else 22L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playLap(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnLap || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.08f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildCrispLapSnap(intensity)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity * 0.90f)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, 20L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playReset(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnReset || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.08f, 1.0f)
        val effect = when (settings.hapticProfile) {
            HapticProfile.MECHANICAL_CHRONO -> buildMechanicalReturnHammer(intensity)
            HapticProfile.MICRO_TICK -> buildMicroTick(intensity * 0.78f)
            HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity * 0.95f, 34L)
        }
        vibrateSafe(effect, touchAttrs)
    }

    /**
     * Stage-2 finger-lift mechanical spring return click (ACTION_UP).
     */
    fun playPusherRelease(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnRelease || settings.hapticIntensity <= 0.01f) return
        val intensity = (settings.hapticIntensity * 0.46f).coerceIn(0.08f, 0.78f)
        val effect = if (supportsV17Builder) {
            try {
                VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, intensity))
                    .build()
            } catch (_: Throwable) {
                buildMicroTick(intensity)
            }
        } else if (supportsEnvelope) {
            try {
                VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(0.96f)
                    .addControlPoint(intensity, 0.96f, 5L)
                    .addControlPoint(0.0f, 0.35f, 6L)
                    .build()
            } catch (_: Throwable) {
                buildMicroTick(intensity)
            }
        } else {
            buildMicroTick(intensity)
        }
        vibrateSafe(effect, touchAttrs)
    }

    fun playMilestone(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnMilestone || !settings.milestone.hapticPulse || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.12f, 1.0f)
        vibrateSafe(buildDoublePulse(intensity), touchAttrs)
    }

    fun playPhaseOrFinish(settings: AppSettings, isFinalFinish: Boolean) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        val intensity = settings.hapticIntensity.coerceIn(0.18f, 1.0f)
        val effect = if (isFinalFinish) buildTripleFinish(intensity) else buildDoublePulse(intensity)
        vibrateSafe(effect, alarmAttrs)
    }

    fun playPrestartTick(settings: AppSettings) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        vibrateSafe(buildMicroTick(settings.hapticIntensity * 0.80f), touchAttrs)
    }

    fun playUiTick(settings: AppSettings) {
        if (!settings.hapticsEnabled || settings.hapticIntensity <= 0.01f) return
        vibrateSafe(buildMicroTick(settings.hapticIntensity * 0.50f), touchAttrs)
    }

    private fun buildMechanicalColumnWheelPusher(intensity: Float, isStarting: Boolean): VibrationEffect {
        // Android 17.2 timeline-anchored VibrationEffect.Builder combining Envelope + Preset
        if (supportsV17Builder) {
            try {
                val b = VibrationEffect.Builder()
                if (supportsEnvelope) {
                    val sharp = if (isStarting) 0.98f else 0.88f
                    val env = VibrationEffect.Envelope.create(
                        VibrationEffect.BasicEnvelopeBuilder()
                            .setInitialSharpness(sharp)
                            .addControlPoint(intensity, sharp, 8L)
                            .addControlPoint(0.0f, 0.25f, 8L)
                    )
                    b.addEnvelope(0L, env)
                } else {
                    b.addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                }
                val detentPreset = if (isStarting) VibrationEffect.Preset.PRESET_TICK else VibrationEffect.Preset.PRESET_LOW_TICK
                val detentScale = (intensity * if (isStarting) 0.64f else 0.52f).coerceIn(0.1f, 1f)
                b.addPreset(16L, VibrationEffect.Preset.create(detentPreset, detentScale))
                return b.build()
            } catch (_: Throwable) {
            }
        }
        if (supportsEnvelope) {
            try {
                val attackSharp = if (isStarting) 0.98f else 0.88f
                val detentAmp = (intensity * if (isStarting) 0.62f else 0.48f).coerceIn(0.1f, 1f)
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(attackSharp)
                    .addControlPoint(intensity, attackSharp, 8L)
                    .addControlPoint(0.05f, 0.30f, 10L)
                    .addControlPoint(detentAmp, 0.95f, 7L)
                    .addControlPoint(0.0f, 0.20f, 8L)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick && supportsThud) {
            val comp = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
            if (isStarting) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, (intensity * 0.48f).coerceIn(0.08f, 1f), 6)
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, (intensity * 0.65f).coerceIn(0.08f, 1f), 10)
            } else {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, (intensity * 0.58f).coerceIn(0.08f, 1f), 11)
            }
            return comp.compose()
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    (intensity * if (isStarting) 0.64f else 0.48f).coerceIn(0.08f, 1f),
                    12
                )
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(30, 255)
        val sub = (amp * 0.58f).toInt().coerceIn(20, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 11, 12, 7), intArrayOf(0, amp, 0, sub), -1)
    }

    private fun buildCrispLapSnap(intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            try {
                return VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, (intensity * 0.96f).coerceIn(0.1f, 1f)))
                    .addPreset(11L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, (intensity * 0.62f).coerceIn(0.1f, 1f)))
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsEnvelope) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(1.0f)
                    .addControlPoint(intensity, 1.0f, 6L)
                    .addControlPoint(0.0f, 0.5f, 7L)
                    .addControlPoint((intensity * 0.55f).coerceIn(0.1f, 1f), 0.98f, 5L)
                    .addControlPoint(0.0f, 0.2f, 6L)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, (intensity * 0.96f).coerceIn(0.1f, 1f), 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, (intensity * 0.62f).coerceIn(0.1f, 1f), 8)
                .compose()
        }
        val amp = (intensity * 245).toInt().coerceIn(28, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 8, 9, 5), intArrayOf(0, amp, 0, (amp * 0.6f).toInt()), -1)
    }

    private fun buildMechanicalReturnHammer(intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            try {
                return VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_LOW_TICK, (intensity * 0.95f).coerceIn(0.1f, 1f)))
                    .addPreset(16L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, (intensity * 0.58f).coerceIn(0.1f, 1f)))
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsThud && supportsLowTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, (intensity * 0.92f).coerceIn(0.1f, 1f), 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, (intensity * 0.68f).coerceIn(0.1f, 1f), 14)
                .compose()
        }
        if (supportsLowTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, intensity, 0)
                .compose()
        }
        val amp = (intensity * 210).toInt().coerceIn(25, 255)
        return VibrationEffect.createOneShot(16L, amp)
    }

    private fun buildMicroTick(intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            try {
                return VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, (intensity * 0.85f).coerceIn(0.08f, 1f)))
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, (intensity * 0.85f).coerceIn(0.08f, 1f), 0)
                .compose()
        }
        val amp = (intensity * 185).toInt().coerceIn(20, 255)
        return VibrationEffect.createOneShot(6L, amp)
    }

    private fun buildStrongPulse(intensity: Float, durationMs: Long): VibrationEffect {
        val amp = (intensity * 255).toInt().coerceIn(45, 255)
        return VibrationEffect.createOneShot(durationMs, amp)
    }

    private fun buildDoublePulse(intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            try {
                return VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                    .addPreset(92L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 90)
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(35, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 14, 80, 14), intArrayOf(0, amp, 0, amp), -1)
    }

    private fun buildTripleFinish(intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            try {
                return VibrationEffect.Builder()
                    .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                    .addPreset(105L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                    .addPreset(210L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 105)
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 105)
                .compose()
        }
        val amp = (intensity * 255).toInt().coerceIn(40, 255)
        return VibrationEffect.createWaveform(
            longArrayOf(0, 20, 90, 20, 90, 36),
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
        }
    }
}
