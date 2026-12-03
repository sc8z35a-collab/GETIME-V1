package com.getime.v1.hardware

import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator

/**
 * Outlined Android 17.2 (CINNAMON_BUN_2) VibrationEffect.Builder helper (HW-09, HW-11, HW-17, OS-16).
 * Kept in a dedicated class so ART AOT verification succeeds cleanly on Android 16 (API 36) / 17.0 / 17.1.
 */
internal object V17HapticBuilder {

    fun isAvailable(): Boolean {
        return try {
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.CINNAMON_BUN_2
        } catch (_: Throwable) {
            false
        }
    }

    fun buildReleaseTick(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            if (!vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_TICK)) return null
            VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, intensity))
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildColumnWheelPusher(
        vibrator: Vibrator,
        intensity: Float,
        isStarting: Boolean,
        supportsEnvelope: Boolean,
        clampPointMs: (Long) -> Long
    ): VibrationEffect? {
        return try {
            val detentPreset = if (isStarting) {
                VibrationEffect.Preset.PRESET_TICK
            } else {
                VibrationEffect.Preset.PRESET_LOW_TICK
            }
            val effectiveDetent = when {
                vibrator.isPresetSupported(detentPreset) -> detentPreset
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_TICK) -> VibrationEffect.Preset.PRESET_TICK
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK) -> VibrationEffect.Preset.PRESET_CLICK
                else -> -1
            }

            val b = VibrationEffect.Builder()
            val secondOffsetMs: Long

            if (supportsEnvelope) {
                val sharp = if (isStarting) 0.98f else 0.88f
                val d1 = clampPointMs(8L)
                val d2 = clampPointMs(8L)
                val env = VibrationEffect.Envelope.create(
                    VibrationEffect.BasicEnvelopeBuilder()
                        .setInitialSharpness(sharp)
                        .addControlPoint(intensity, sharp, d1)
                        .addControlPoint(0.0f, 0.25f, d2)
                )
                b.addEnvelope(0L, env)
                secondOffsetMs = d1 + d2 + 2L
            } else {
                if (!vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK)) return null
                b.addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                val clickDur = try {
                    vibrator.getPresetDuration(VibrationEffect.Preset.PRESET_CLICK).toMillis()
                } catch (_: Throwable) {
                    12L
                }
                secondOffsetMs = maxOf(16L, clickDur + 4L)
            }

            if (effectiveDetent >= 0) {
                val detentScale = (intensity * if (isStarting) 0.64f else 0.52f).coerceIn(0.05f, 1f)
                b.addPreset(secondOffsetMs, VibrationEffect.Preset.create(effectiveDetent, detentScale))
            }
            b.build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildLapSnap(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            if (!vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK)) return null
            val b = VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, (intensity * 0.96f).coerceIn(0.05f, 1f)))
            if (vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_TICK)) {
                val clickDur = try {
                    vibrator.getPresetDuration(VibrationEffect.Preset.PRESET_CLICK).toMillis()
                } catch (_: Throwable) {
                    10L
                }
                val offset = maxOf(12L, clickDur + 3L)
                b.addPreset(offset, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_TICK, (intensity * 0.62f).coerceIn(0.05f, 1f)))
            }
            b.build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildReturnHammer(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            val firstPreset = when {
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_LOW_TICK) -> VibrationEffect.Preset.PRESET_LOW_TICK
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK) -> VibrationEffect.Preset.PRESET_CLICK
                else -> return null
            }
            val firstDur = try {
                vibrator.getPresetDuration(firstPreset).toMillis()
            } catch (_: Throwable) {
                12L
            }
            val b = VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(firstPreset, (intensity * 0.95f).coerceIn(0.05f, 1f)))
            if (vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK)) {
                b.addPreset(maxOf(16L, firstDur + 4L), VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, (intensity * 0.58f).coerceIn(0.05f, 1f)))
            }
            b.build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildMicroTick(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            val preset = when {
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_TICK) -> VibrationEffect.Preset.PRESET_TICK
                vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK) -> VibrationEffect.Preset.PRESET_CLICK
                else -> return null
            }
            VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(preset, (intensity * 0.85f).coerceIn(0.04f, 1f)))
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildDoublePulse(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            if (!vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK)) return null
            val clickDur = try {
                vibrator.getPresetDuration(VibrationEffect.Preset.PRESET_CLICK).toMillis()
            } catch (_: Throwable) {
                12L
            }
            val gap = maxOf(92L, clickDur + 60L)
            VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                .addPreset(gap, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                .build()
        } catch (_: Throwable) {
            null
        }
    }

    fun buildTripleFinish(vibrator: Vibrator, intensity: Float): VibrationEffect? {
        return try {
            if (!vibrator.isPresetSupported(VibrationEffect.Preset.PRESET_CLICK)) return null
            val clickDur = try {
                vibrator.getPresetDuration(VibrationEffect.Preset.PRESET_CLICK).toMillis()
            } catch (_: Throwable) {
                12L
            }
            val step = maxOf(105L, clickDur + 70L)
            VibrationEffect.Builder()
                .addPreset(0L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                .addPreset(step, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                .addPreset(step * 2L, VibrationEffect.Preset.create(VibrationEffect.Preset.PRESET_CLICK, intensity))
                .build()
        } catch (_: Throwable) {
            null
        }
    }
}
