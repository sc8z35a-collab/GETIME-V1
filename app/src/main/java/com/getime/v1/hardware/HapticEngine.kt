package com.getime.v1.hardware

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.LruCache
import com.getime.v1.model.AppSettings
import com.getime.v1.model.HapticProfile
import kotlin.math.roundToInt

/**
 * Cutting-edge Android 16 / 17.2 X-axis linear motor haptic engine for POCO F7.
 * Fixes HW-08..19, OS-06, OS-07, OS-16:
 * - Nullable VibratorManager/Vibrator (zero NPE on vibrator-less devices)
 * - Background HandlerThread dispatches all capability probes & vibrate() Binder IPCs (0ms UI/render stall)
 * - Outlined V17HapticBuilder for clean ART AOT verification on API 36/37.0/37.1
 * - Clamps BasicEnvelopeBuilder points & durations against vibrator.envelopeEffectInfo
 * - Independent primitive support checks (CLICK, TICK, THUD, LOW_TICK) + DELAY_TYPE_RELATIVE_START_OFFSET
 * - Prevents rapid ACTION_UP release click from cancelling in-flight stage-1 press haptic
 * - Respects hasAmplitudeControl(), handles NaN/low intensity cleanly, caches built VibrationEffects
 * - Strictly silent (zero audio code)
 */
class HapticEngine(context: Context) {

    private val appContext: Context = context.applicationContext

    private val hapticThread by lazy {
        HandlerThread("getime-haptic", Process.THREAD_PRIORITY_DISPLAY).apply {
            isDaemon = true
            start()
        }
    }
    private val hapticHandler by lazy { Handler(hapticThread.looper) }

    private val touchAttrs = VibrationAttributes.Builder()
        .setUsage(VibrationAttributes.USAGE_TOUCH)
        .build()

    private val alarmAttrs = VibrationAttributes.Builder()
        .setUsage(VibrationAttributes.USAGE_ALARM)
        .build()

    // Initialized lazily on hapticThread (zero main-thread Binder IPC during Application.onCreate)
    private var capsInitialized = false
    private var vibrator: Vibrator? = null
    private var hasVibratorCached = false
    private var hasAmplitudeControl = false
    private var supportsV17Builder = false
    private var supportsEnvelope = false
    private var envMinPointMs = 1L
    private var envMaxPointMs = 1000L
    private var envMaxTotalMs = 5000L
    private var envMaxSize = 16
    private var supportsClick = false
    private var supportsTick = false
    private var supportsThud = false
    private var supportsLowTick = false

    private val effectCache = LruCache<Int, VibrationEffect>(32)

    @Volatile
    private var lastStage1EndElapsedMs: Long = 0L

    private fun ensureCapabilitiesOnHapticThread(): Vibrator? {
        if (capsInitialized) return vibrator
        capsInitialized = true
        val v = try {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } catch (_: Exception) {
            null
        }
        vibrator = v
        if (v == null) return null

        hasVibratorCached = try { v.hasVibrator() } catch (_: Exception) { false }
        if (!hasVibratorCached) return null

        hasAmplitudeControl = try { v.hasAmplitudeControl() } catch (_: Exception) { false }
        supportsV17Builder = V17HapticBuilder.isAvailable()

        supportsEnvelope = try {
            if (v.areEnvelopeEffectsSupported()) {
                val info = v.envelopeEffectInfo
                envMinPointMs = info.minControlPointDurationMillis.coerceAtLeast(1L)
                envMaxPointMs = info.maxControlPointDurationMillis.coerceAtLeast(envMinPointMs)
                envMaxTotalMs = info.maxDurationMillis.coerceAtLeast(envMinPointMs * 2L)
                envMaxSize = info.maxSize.coerceAtLeast(2)
                true
            } else {
                false
            }
        } catch (_: Throwable) {
            false
        }

        try {
            val prims = intArrayOf(
                VibrationEffect.Composition.PRIMITIVE_CLICK,
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_THUD,
                VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            )
            val supported = v.arePrimitivesSupported(*prims)
            if (supported.size == 4) {
                supportsClick = supported[0]
                supportsTick = supported[1]
                supportsThud = supported[2]
                supportsLowTick = supported[3]
            }
        } catch (_: Exception) {
        }
        return v
    }

    private fun sanitizeIntensity(raw: Float): Float {
        if (!raw.isFinite() || raw < 0.005f) return 0f
        return raw.coerceIn(0.01f, 1.0f)
    }

    fun playStartStop(settings: AppSettings, isStarting: Boolean) {
        if (!settings.hapticsEnabled || !settings.hapticOnStartStop) return
        val intensity = sanitizeIntensity(settings.hapticIntensity)
        if (intensity <= 0f) return
        val profile = settings.hapticProfile
        val estDurMs = when (profile) {
            HapticProfile.MECHANICAL_CHRONO -> 34L
            HapticProfile.MICRO_TICK -> 12L
            HapticProfile.STRONG_PULSE -> if (isStarting) 28L else 22L
        }
        lastStage1EndElapsedMs = SystemClock.elapsedRealtime() + estDurMs
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (1 shl 20) or (profile.ordinal shl 16) or ((if (isStarting) 1 else 0) shl 12) or q
            val effect = effectCache.get(key) ?: when (profile) {
                HapticProfile.MECHANICAL_CHRONO -> buildMechanicalColumnWheelPusher(v, intensity, isStarting)
                HapticProfile.MICRO_TICK -> buildMicroTick(v, intensity)
                HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, if (isStarting) 28L else 22L)
            }.also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    fun playLap(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnLap) return
        val intensity = sanitizeIntensity(settings.hapticIntensity)
        if (intensity <= 0f) return
        val profile = settings.hapticProfile
        lastStage1EndElapsedMs = SystemClock.elapsedRealtime() + 24L
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (2 shl 20) or (profile.ordinal shl 16) or q
            val effect = effectCache.get(key) ?: when (profile) {
                HapticProfile.MECHANICAL_CHRONO -> buildCrispLapSnap(v, intensity)
                HapticProfile.MICRO_TICK -> buildMicroTick(v, intensity * 0.90f)
                HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity, 20L)
            }.also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    fun playReset(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnReset) return
        val intensity = sanitizeIntensity(settings.hapticIntensity)
        if (intensity <= 0f) return
        val profile = settings.hapticProfile
        lastStage1EndElapsedMs = SystemClock.elapsedRealtime() + 34L
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (3 shl 20) or (profile.ordinal shl 16) or q
            val effect = effectCache.get(key) ?: when (profile) {
                HapticProfile.MECHANICAL_CHRONO -> buildMechanicalReturnHammer(v, intensity)
                HapticProfile.MICRO_TICK -> buildMicroTick(v, intensity * 0.78f)
                HapticProfile.STRONG_PULSE -> buildStrongPulse(intensity * 0.95f, 34L)
            }.also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    /**
     * Stage-2 finger-lift mechanical spring return click (ACTION_UP).
     * Skips firing if stage-1 press haptic is still playing to prevent cancelling it (HW-15).
     */
    fun playPusherRelease(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnRelease) return
        val base = sanitizeIntensity(settings.hapticIntensity)
        if (base <= 0f) return
        if (SystemClock.elapsedRealtime() < lastStage1EndElapsedMs) return
        val intensity = (base * 0.46f).coerceIn(0.02f, 0.78f)
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (4 shl 20) or q
            val effect = effectCache.get(key) ?: buildReleaseEffect(v, intensity).also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    fun playMilestone(settings: AppSettings) {
        if (!settings.hapticsEnabled || !settings.hapticOnMilestone || !settings.milestone.hapticPulse) return
        val intensity = sanitizeIntensity(settings.hapticIntensity)
        if (intensity <= 0f) return
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (5 shl 20) or q
            val effect = effectCache.get(key) ?: buildDoublePulse(v, intensity).also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    fun playPhaseOrFinish(settings: AppSettings, isFinalFinish: Boolean) {
        if (!settings.hapticsEnabled) return
        val intensity = sanitizeIntensity(settings.hapticIntensity)
        if (intensity <= 0f) return
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (6 shl 20) or ((if (isFinalFinish) 1 else 0) shl 12) or q
            val effect = effectCache.get(key) ?: (
                if (isFinalFinish) buildTripleFinish(v, intensity) else buildDoublePulse(v, intensity)
            ).also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, alarmAttrs)
        }
    }

    fun playPrestartTick(settings: AppSettings) {
        if (!settings.hapticsEnabled) return
        val base = sanitizeIntensity(settings.hapticIntensity)
        if (base <= 0f) return
        val intensity = (base * 0.80f).coerceIn(0.02f, 1.0f)
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (7 shl 20) or q
            val effect = effectCache.get(key) ?: buildMicroTick(v, intensity).also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    fun playUiTick(settings: AppSettings) {
        if (!settings.hapticsEnabled) return
        val base = sanitizeIntensity(settings.hapticIntensity)
        if (base <= 0f) return
        val intensity = (base * 0.45f).coerceIn(0.02f, 1.0f)
        hapticHandler.post {
            val v = ensureCapabilitiesOnHapticThread() ?: return@post
            val q = (intensity * 100f).roundToInt()
            val key = (8 shl 20) or q
            val effect = effectCache.get(key) ?: buildMicroTick(v, intensity).also { effectCache.put(key, it) }
            vibrateOnHapticThread(v, effect, touchAttrs)
        }
    }

    private fun clampEnvelopePointMs(desired: Long): Long =
        desired.coerceIn(envMinPointMs, envMaxPointMs)

    private fun canFitEnvelope(pointCount: Int, totalDesiredMs: Long): Boolean =
        supportsEnvelope && pointCount <= envMaxSize && totalDesiredMs <= envMaxTotalMs

    private fun buildReleaseEffect(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildReleaseTick(v, intensity)?.let { return it }
        }
        val d1 = clampEnvelopePointMs(5L)
        val d2 = clampEnvelopePointMs(6L)
        if (canFitEnvelope(2, d1 + d2)) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(0.96f)
                    .addControlPoint(intensity, 0.96f, d1)
                    .addControlPoint(0.0f, 0.35f, d2)
                    .build()
            } catch (_: Throwable) {
            }
        }
        return buildMicroTick(v, intensity)
    }

    private fun buildMechanicalColumnWheelPusher(v: Vibrator, intensity: Float, isStarting: Boolean): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildColumnWheelPusher(v, intensity, isStarting, supportsEnvelope, ::clampEnvelopePointMs)
                ?.let { return it }
        }
        val d1 = clampEnvelopePointMs(8L)
        val d2 = clampEnvelopePointMs(10L)
        val d3 = clampEnvelopePointMs(7L)
        val d4 = clampEnvelopePointMs(8L)
        if (canFitEnvelope(4, d1 + d2 + d3 + d4)) {
            try {
                val attackSharp = if (isStarting) 0.98f else 0.88f
                val detentAmp = (intensity * if (isStarting) 0.62f else 0.48f).coerceIn(0.03f, 1f)
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(attackSharp)
                    .addControlPoint(intensity, attackSharp, d1)
                    .addControlPoint(0.05f, 0.30f, d2)
                    .addControlPoint(detentAmp, 0.95f, d3)
                    .addControlPoint(0.0f, 0.20f, d4)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            val comp = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
            if (isStarting) {
                if (supportsThud) {
                    comp.addPrimitive(
                        VibrationEffect.Composition.PRIMITIVE_THUD,
                        (intensity * 0.48f).coerceIn(0.03f, 1f),
                        10,
                        VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                    )
                }
                if (supportsTick) {
                    comp.addPrimitive(
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        (intensity * 0.65f).coerceIn(0.03f, 1f),
                        18,
                        VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                    )
                }
            } else {
                val detent = when {
                    supportsLowTick -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                    supportsTick -> VibrationEffect.Composition.PRIMITIVE_TICK
                    else -> -1
                }
                if (detent >= 0) {
                    comp.addPrimitive(
                        detent,
                        (intensity * 0.54f).coerceIn(0.03f, 1f),
                        16,
                        VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                    )
                }
            }
            return comp.compose()
        }
        if (!hasAmplitudeControl) {
            return VibrationEffect.createPredefined(
                if (isStarting) VibrationEffect.EFFECT_CLICK else VibrationEffect.EFFECT_HEAVY_CLICK
            )
        }
        val amp = (intensity * 255).roundToInt().coerceIn(12, 255)
        val sub = (amp * 0.58f).roundToInt().coerceIn(8, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 11, 12, 7), intArrayOf(0, amp, 0, sub), -1)
    }

    private fun buildCrispLapSnap(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildLapSnap(v, intensity)?.let { return it }
        }
        val d1 = clampEnvelopePointMs(6L)
        val d2 = clampEnvelopePointMs(7L)
        val d3 = clampEnvelopePointMs(5L)
        val d4 = clampEnvelopePointMs(6L)
        if (canFitEnvelope(4, d1 + d2 + d3 + d4)) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(1.0f)
                    .addControlPoint(intensity, 1.0f, d1)
                    .addControlPoint(0.0f, 0.5f, d2)
                    .addControlPoint((intensity * 0.55f).coerceIn(0.03f, 1f), 0.98f, d3)
                    .addControlPoint(0.0f, 0.2f, d4)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsClick) {
            val comp = VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, (intensity * 0.96f).coerceIn(0.03f, 1f), 0)
            if (supportsTick) {
                comp.addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_TICK,
                    (intensity * 0.62f).coerceIn(0.03f, 1f),
                    12,
                    VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                )
            }
            return comp.compose()
        }
        if (!hasAmplitudeControl) return VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        val amp = (intensity * 245).roundToInt().coerceIn(12, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 8, 9, 5), intArrayOf(0, amp, 0, (amp * 0.6f).roundToInt().coerceAtLeast(8)), -1)
    }

    private fun buildMechanicalReturnHammer(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildReturnHammer(v, intensity)?.let { return it }
        }
        // HW-19: Envelope path for mechanical return hammer
        val d1 = clampEnvelopePointMs(10L)
        val d2 = clampEnvelopePointMs(8L)
        val d3 = clampEnvelopePointMs(7L)
        val d4 = clampEnvelopePointMs(8L)
        if (canFitEnvelope(4, d1 + d2 + d3 + d4)) {
            try {
                return VibrationEffect.BasicEnvelopeBuilder()
                    .setInitialSharpness(0.55f)
                    .addControlPoint((intensity * 0.92f).coerceIn(0.04f, 1f), 0.45f, d1)
                    .addControlPoint(0.05f, 0.30f, d2)
                    .addControlPoint((intensity * 0.60f).coerceIn(0.03f, 1f), 0.92f, d3)
                    .addControlPoint(0.0f, 0.20f, d4)
                    .build()
            } catch (_: Throwable) {
            }
        }
        if (supportsThud && supportsLowTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_THUD, (intensity * 0.92f).coerceIn(0.04f, 1f), 0)
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                    (intensity * 0.68f).coerceIn(0.03f, 1f),
                    18,
                    VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                )
                .compose()
        }
        if (supportsLowTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, intensity, 0)
                .compose()
        }
        if (!hasAmplitudeControl) return VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        val amp = (intensity * 210).roundToInt().coerceIn(12, 255)
        return VibrationEffect.createOneShot(16L, amp)
    }

    private fun buildMicroTick(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildMicroTick(v, intensity)?.let { return it }
        }
        if (supportsTick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, (intensity * 0.85f).coerceIn(0.02f, 1f), 0)
                .compose()
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, (intensity * 0.72f).coerceIn(0.02f, 1f), 0)
                .compose()
        }
        if (!hasAmplitudeControl) return VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
        val amp = (intensity * 185).roundToInt().coerceIn(8, 255)
        return VibrationEffect.createOneShot(10L, amp)
    }

    private fun buildStrongPulse(intensity: Float, durationMs: Long): VibrationEffect {
        if (!hasAmplitudeControl) return VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
        val amp = (intensity * 255).roundToInt().coerceIn(20, 255)
        return VibrationEffect.createOneShot(durationMs, amp)
    }

    private fun buildDoublePulse(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildDoublePulse(v, intensity)?.let { return it }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    intensity,
                    95,
                    VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                )
                .compose()
        }
        if (!hasAmplitudeControl) return VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK)
        val amp = (intensity * 255).roundToInt().coerceIn(16, 255)
        return VibrationEffect.createWaveform(longArrayOf(0, 14, 80, 14), intArrayOf(0, amp, 0, amp), -1)
    }

    private fun buildTripleFinish(v: Vibrator, intensity: Float): VibrationEffect {
        if (supportsV17Builder) {
            V17HapticBuilder.buildTripleFinish(v, intensity)?.let { return it }
        }
        if (supportsClick) {
            return VibrationEffect.startComposition()
                .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, intensity, 0)
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    intensity,
                    105,
                    VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                )
                .addPrimitive(
                    VibrationEffect.Composition.PRIMITIVE_CLICK,
                    intensity,
                    105,
                    VibrationEffect.Composition.DELAY_TYPE_RELATIVE_START_OFFSET
                )
                .compose()
        }
        if (!hasAmplitudeControl) {
            return VibrationEffect.createWaveform(longArrayOf(0, 20, 90, 20, 90, 36), -1)
        }
        val amp = (intensity * 255).roundToInt().coerceIn(20, 255)
        return VibrationEffect.createWaveform(
            longArrayOf(0, 20, 90, 20, 90, 36),
            intArrayOf(0, amp, 0, amp, 0, amp),
            -1
        )
    }

    private fun vibrateOnHapticThread(v: Vibrator, effect: VibrationEffect, attrs: VibrationAttributes) {
        if (!hasVibratorCached) return
        try {
            v.vibrate(effect, attrs)
        } catch (_: Exception) {
        }
    }
}
