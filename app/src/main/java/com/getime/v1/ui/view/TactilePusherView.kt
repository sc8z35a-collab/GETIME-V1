package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.*
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tactile Braun / Swiss chronograph pusher controls with:
 * - 480Hz unbuffered touch input (requestUnbufferedDispatch(SOURCE_TOUCHSCREEN))
 * - Fixed dual-button layout by default (3a-A): START/STOP/RESUME + LAP/RESET
 * - Under-damped 120Hz mechanical spring depression (0.85x) & elastic overshoot rebound (1.035x -> 1.0x)
 * - Dual-harmonic expanding shockwave ripple rings (zero-alloc fixed pool)
 * - Mechanical outer bezel contraction & impact flash glow
 * - Two-stage tactile callbacks: ACTION_DOWN engagement + ACTION_UP spring-return release
 */
class TactilePusherView(
    context: Context,
    private val fontManager: FontManager
) : View(context) {

    interface ActionCallbacks {
        fun onPrimaryToggle(exactElapsedNanos: Long, touchLagMs: Float)
        fun onSecondaryLap(exactElapsedNanos: Long, touchLagMs: Float)
        fun onReset(exactElapsedNanos: Long, touchLagMs: Float)
        fun onPusherPressImpact(strength: Float)
        fun onPusherReleased()
    }

    var callbacks: ActionCallbacks? = null
    var onNeedAnimationFrame: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var settings: AppSettings = AppSettings()
    private var runState: RunState = RunState.IDLE
    private var appMode: AppMode = AppMode.STOPWATCH

    // Elastic mechanical springs (snappy depression + subtle physical rebound overshoot)
    private val primaryPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val secondaryPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val resetPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val primaryBezelSpring = SpringValue(1f, stiffness = 620f, damping = 26f)
    private val activeFillSpring = SpringValue(1f, stiffness = 290f, damping = 26f)

    // Impact glow flash per button (decays sharply over ~160ms)
    private var primaryImpactGlow = 0f
    private var secondaryImpactGlow = 0f
    private var resetImpactGlow = 0f

    // Zero-allocation fixed shockwave ripple pool (4 concurrent waves)
    private val waveActive = BooleanArray(4)
    private val waveX = FloatArray(4)
    private val waveY = FloatArray(4)
    private val waveBaseR = FloatArray(4)
    private val waveProgress = FloatArray(4)
    private val waveColor = IntArray(4)
    private var waveCursor = 0

    private enum class HitTarget { NONE, PRIMARY, SECONDARY, RESET }
    private var activeDownTarget = HitTarget.NONE

    private var primaryX = 0f
    private var primaryY = 0f
    private var primaryR = 0f

    private var secondaryX = 0f
    private var secondaryY = 0f
    private var secondaryR = 0f
    private var secondaryVisible = false

    private var resetX = 0f
    private var resetY = 0f
    private var resetR = 0f
    private var resetVisible = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.14f
        typeface = fontManager.mono(650)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // Bypass Android VSync touch buffering so even the very first ACTION_DOWN uses raw 480Hz input
        try {
            requestUnbufferedDispatch(InputDevice.SOURCE_TOUCHSCREEN)
        } catch (_: Throwable) {
        }
    }

    fun update(newSettings: AppSettings, newState: RunState, newMode: AppMode) {
        settings = newSettings
        runState = newState
        appMode = newMode

        activeFillSpring.target = when (runState) {
            RunState.IDLE, RunState.PAUSED -> 1f
            RunState.RUNNING, RunState.PRESTART, RunState.FINISHED -> 0f
        }
        onNeedAnimationFrame?.invoke()
        invalidate()
    }

    fun stepAnimation(dtSeconds: Float): Boolean {
        var any = primaryPressSpring.step(dtSeconds)
        any = secondaryPressSpring.step(dtSeconds) || any
        any = resetPressSpring.step(dtSeconds) || any
        any = primaryBezelSpring.step(dtSeconds) || any
        any = activeFillSpring.step(dtSeconds) || any

        if (primaryImpactGlow > 0f) {
            primaryImpactGlow = (primaryImpactGlow - dtSeconds * 6.2f).coerceAtLeast(0f)
            any = true
        }
        if (secondaryImpactGlow > 0f) {
            secondaryImpactGlow = (secondaryImpactGlow - dtSeconds * 6.2f).coerceAtLeast(0f)
            any = true
        }
        if (resetImpactGlow > 0f) {
            resetImpactGlow = (resetImpactGlow - dtSeconds * 6.2f).coerceAtLeast(0f)
            any = true
        }

        for (i in waveActive.indices) {
            if (waveActive[i]) {
                waveProgress[i] += dtSeconds * 3.1f
                if (waveProgress[i] >= 1f) {
                    waveActive[i] = false
                } else {
                    any = true
                }
            }
        }

        if (any) invalidate()
        return any
    }

    private fun spawnShockwave(x: Float, y: Float, baseR: Float, color: Int) {
        val idx = waveCursor and 3
        waveCursor++
        waveActive[idx] = true
        waveX[idx] = x
        waveY[idx] = y
        waveBaseR[idx] = baseR
        waveProgress[idx] = 0f
        waveColor[idx] = color
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> (76 * density).roundToInt()
            else -> (126 * density).roundToInt()
        }
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val accent = settings.activeAccentColor
        val primaryCol = settings.primaryTextColor
        val cy = h * 0.5f

        // Expanding dual-harmonic shockwave rings behind buttons
        drawShockwaves(canvas)

        when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> drawFullscreenHintBar(canvas, w, h, primaryCol, accent)
            ButtonLayoutMode.THREE_BUTTON -> drawThreeButtonLayout(canvas, w, cy, primaryCol, accent)
            ButtonLayoutMode.DUAL_FIXED -> drawDualFixedLayout(canvas, w, cy, primaryCol, accent)
        }
    }

    private fun drawShockwaves(canvas: Canvas) {
        for (i in waveActive.indices) {
            if (!waveActive[i]) continue
            val t = waveProgress[i]
            val ease = 1f - (1f - t) * (1f - t) * (1f - t)
            val r1 = waveBaseR[i] * (1.02f + ease * 0.78f)
            val alpha1 = (1f - t) * (1f - t) * 0.72f
            strokePaint.strokeWidth = (2.2f * (1f - t) + 0.4f) * density
            strokePaint.color = withAlpha(waveColor[i], alpha1)
            canvas.drawCircle(waveX[i], waveY[i], r1, strokePaint)

            // Secondary trailing harmonic ring
            if (t > 0.14f) {
                val t2 = ((t - 0.14f) / 0.86f).coerceIn(0f, 1f)
                val ease2 = 1f - (1f - t2) * (1f - t2)
                val r2 = waveBaseR[i] * (1.0f + ease2 * 0.48f)
                val alpha2 = (1f - t2) * 0.36f
                strokePaint.strokeWidth = (1.1f * (1f - t2) + 0.3f) * density
                strokePaint.color = withAlpha(waveColor[i], alpha2)
                canvas.drawCircle(waveX[i], waveY[i], r2, strokePaint)
            }
        }
    }

    /**
     * 3a-A: Always displays the clean dual-button pair (STOP/START/RESUME & LAP/RESET).
     */
    private fun drawDualFixedLayout(
        canvas: Canvas,
        w: Float,
        cy: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val btnR = min(41f * density, height * 0.41f)
        val spread = min(w * 0.24f, 94f * density)
        val swap = if (settings.swapButtonsLeftRight) -1f else 1f

        primaryR = btnR
        primaryX = w * 0.5f + spread * swap
        primaryY = cy

        secondaryVisible = true
        secondaryR = btnR * 0.90f
        secondaryX = w * 0.5f - spread * swap
        secondaryY = cy

        resetVisible = false

        // Secondary pusher: LAP (dim in IDLE, crisp in RUNNING) / RESET (in PAUSED)
        val isResetRole = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        val secEnabled = (runState == RunState.RUNNING || runState == RunState.PAUSED || runState == RunState.FINISHED)
        val secLabel = if (isResetRole) "RESET" else "LAP"
        val rScaled = secondaryR * secondaryPressSpring.value

        fillPaint.color = withAlpha(primaryCol, (if (secEnabled) 0.06f else 0.02f) + secondaryImpactGlow * 0.22f)
        canvas.drawCircle(secondaryX, secondaryY, rScaled, fillPaint)

        strokePaint.strokeWidth = (1.35f + secondaryImpactGlow * 1.1f) * density
        strokePaint.color = withAlpha(primaryCol, (if (secEnabled) 0.58f else 0.20f) + secondaryImpactGlow * 0.40f)
        canvas.drawCircle(secondaryX, secondaryY, rScaled, strokePaint)

        textPaint.textSize = 11.5f * density
        textPaint.color = withAlpha(primaryCol, if (secEnabled) 0.94f else 0.34f)
        drawCenteredText(canvas, secLabel, secondaryX, secondaryY)

        // Primary pusher: START / STOP / RESUME / RESET
        val priLabel = when (runState) {
            RunState.IDLE -> "START"
            RunState.PRESTART -> "STOP"
            RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
            RunState.FINISHED -> "START"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, accent)
    }

    private fun drawThreeButtonLayout(
        canvas: Canvas,
        w: Float,
        cy: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val centerR = min(41f * density, height * 0.41f)
        val sideR = centerR * 0.80f
        val offset = min(w * 0.31f, 120f * density)
        val swap = if (settings.swapButtonsLeftRight) -1f else 1f

        primaryX = w * 0.5f
        primaryY = cy
        primaryR = centerR

        resetVisible = true
        resetX = w * 0.5f - offset * swap
        resetY = cy
        resetR = sideR

        secondaryVisible = true
        secondaryX = w * 0.5f + offset * swap
        secondaryY = cy
        secondaryR = sideR

        val resetEnabled = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        val rr = resetR * resetPressSpring.value
        fillPaint.color = withAlpha(primaryCol, (if (resetEnabled) 0.06f else 0.02f) + resetImpactGlow * 0.20f)
        canvas.drawCircle(resetX, resetY, rr, fillPaint)
        strokePaint.strokeWidth = (1.25f + resetImpactGlow * 1.0f) * density
        strokePaint.color = withAlpha(primaryCol, if (resetEnabled) 0.52f else 0.16f)
        canvas.drawCircle(resetX, resetY, rr, strokePaint)
        textPaint.textSize = 10.5f * density
        textPaint.color = withAlpha(primaryCol, if (resetEnabled) 0.90f else 0.25f)
        drawCenteredText(canvas, "RESET", resetX, resetY)

        val lapEnabled = (runState == RunState.RUNNING || runState == RunState.PAUSED)
        val sr = secondaryR * secondaryPressSpring.value
        fillPaint.color = withAlpha(primaryCol, (if (lapEnabled) 0.06f else 0.02f) + secondaryImpactGlow * 0.22f)
        canvas.drawCircle(secondaryX, secondaryY, sr, fillPaint)
        strokePaint.strokeWidth = (1.25f + secondaryImpactGlow * 1.0f) * density
        strokePaint.color = withAlpha(primaryCol, if (lapEnabled) 0.58f else 0.16f)
        canvas.drawCircle(secondaryX, secondaryY, sr, strokePaint)
        textPaint.textSize = 10.5f * density
        textPaint.color = withAlpha(primaryCol, if (lapEnabled) 0.94f else 0.25f)
        drawCenteredText(canvas, "LAP", secondaryX, secondaryY)

        val priLabel = when (runState) {
            RunState.IDLE -> "START"
            RunState.PRESTART, RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
            RunState.FINISHED -> "START"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, accent)
    }

    private fun drawFullscreenHintBar(
        canvas: Canvas,
        w: Float,
        h: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val cy = h * 0.5f
        val r = 25f * density
        primaryR = 0f
        secondaryVisible = (runState == RunState.RUNNING)
        secondaryX = w - 46f * density
        secondaryY = cy
        secondaryR = r
        resetVisible = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        resetX = 46f * density
        resetY = cy
        resetR = r

        if (secondaryVisible) {
            fillPaint.color = withAlpha(accent, secondaryImpactGlow * 0.28f)
            canvas.drawCircle(secondaryX, secondaryY, secondaryR * secondaryPressSpring.value, fillPaint)
            strokePaint.strokeWidth = 1.3f * density
            strokePaint.color = withAlpha(accent, 0.78f)
            canvas.drawCircle(secondaryX, secondaryY, secondaryR * secondaryPressSpring.value, strokePaint)
            textPaint.textSize = 10.5f * density
            textPaint.color = accent
            drawCenteredText(canvas, "LAP", secondaryX, secondaryY)
        }
        if (resetVisible) {
            fillPaint.color = withAlpha(primaryCol, resetImpactGlow * 0.22f)
            canvas.drawCircle(resetX, resetY, resetR * resetPressSpring.value, fillPaint)
            strokePaint.strokeWidth = 1.3f * density
            strokePaint.color = withAlpha(primaryCol, 0.55f)
            canvas.drawCircle(resetX, resetY, resetR * resetPressSpring.value, strokePaint)
            textPaint.textSize = 10.5f * density
            textPaint.color = primaryCol
            drawCenteredText(canvas, "RST", resetX, resetY)
        }
    }

    private fun drawPrimaryPusherCircle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        label: String,
        accent: Int
    ) {
        val fillRatio = activeFillSpring.value.coerceIn(0f, 1f)
        val bezelGap = (1.6f + 3.4f * primaryBezelSpring.value) * density

        // Mechanical outer bezel contracts tightly around the pusher while pressed
        strokePaint.strokeWidth = (1.25f + primaryImpactGlow * 1.3f) * density
        strokePaint.color = withAlpha(accent, (0.36f + (1f - fillRatio) * 0.52f + primaryImpactGlow * 0.35f).coerceAtMost(1f))
        canvas.drawCircle(cx, cy, r + bezelGap, strokePaint)

        // Core circle fill
        if (fillRatio > 0.02f) {
            fillPaint.color = withAlpha(accent, fillRatio)
            canvas.drawCircle(cx, cy, r, fillPaint)
        }
        if (fillRatio < 0.98f) {
            fillPaint.color = withAlpha(accent, (1f - fillRatio) * 0.14f + primaryImpactGlow * 0.25f)
            canvas.drawCircle(cx, cy, r, fillPaint)
            strokePaint.strokeWidth = (1.9f + primaryImpactGlow * 1.1f) * density
            strokePaint.color = withAlpha(accent, 1f - fillRatio * 0.35f)
            canvas.drawCircle(cx, cy, r, strokePaint)
        }

        // Crisp white surface impact flash on press
        if (primaryImpactGlow > 0.02f) {
            fillPaint.color = withAlpha(Color.WHITE, primaryImpactGlow * 0.26f)
            canvas.drawCircle(cx, cy, r, fillPaint)
        }

        val solidTextCol = if (isColorLight(accent)) Color.BLACK else Color.WHITE
        textPaint.textSize = 11.5f * density
        textPaint.color = if (fillRatio > 0.5f) solidTextCol else accent
        drawCenteredText(canvas, label, cx, cy)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val (exactNanos, lagMs) = computeHardwareCompensatedTiming(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTest(event.x, event.y)
                if (hit == HitTarget.NONE) return false
                activeDownTarget = hit
                triggerPressVisuals(hit)
                onNeedAnimationFrame?.invoke()

                if (settings.touchTriggerMode == TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY) {
                    fireHitAction(hit, exactNanos, lagMs)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val target = activeDownTarget
                releasePressVisuals()
                activeDownTarget = HitTarget.NONE
                onNeedAnimationFrame?.invoke()
                if (target != HitTarget.NONE) {
                    if (settings.touchTriggerMode == TouchTriggerMode.ACTION_UP_STANDARD) {
                        if (hitTest(event.x, event.y) == target) {
                            fireHitAction(target, exactNanos, lagMs)
                        }
                    } else {
                        // Stage-2 physical spring-return haptic when lifting finger off pusher
                        callbacks?.onPusherReleased()
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                releasePressVisuals()
                activeDownTarget = HitTarget.NONE
                onNeedAnimationFrame?.invoke()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun triggerPressVisuals(hit: HitTarget) {
        val accent = settings.activeAccentColor
        val primaryCol = settings.primaryTextColor
        when (hit) {
            HitTarget.PRIMARY -> {
                primaryPressSpring.target = 0.85f
                primaryBezelSpring.target = 0.15f
                primaryImpactGlow = 1f
                spawnShockwave(primaryX, primaryY, primaryR, accent)
                callbacks?.onPusherPressImpact(0.020f)
            }
            HitTarget.SECONDARY -> {
                secondaryPressSpring.target = 0.86f
                secondaryImpactGlow = 1f
                spawnShockwave(secondaryX, secondaryY, secondaryR, primaryCol)
                callbacks?.onPusherPressImpact(0.013f)
            }
            HitTarget.RESET -> {
                resetPressSpring.target = 0.86f
                resetImpactGlow = 1f
                spawnShockwave(resetX, resetY, resetR, primaryCol)
                callbacks?.onPusherPressImpact(0.014f)
            }
            HitTarget.NONE -> {}
        }
    }

    private fun releasePressVisuals() {
        primaryPressSpring.target = 1f
        secondaryPressSpring.target = 1f
        resetPressSpring.target = 1f
        primaryBezelSpring.target = 1f
    }

    private fun hitTest(x: Float, y: Float): HitTarget {
        val slop = 16f * density
        if (primaryR > 0f && hypot(x - primaryX, y - primaryY) <= primaryR + slop) {
            return HitTarget.PRIMARY
        }
        if (secondaryVisible && hypot(x - secondaryX, y - secondaryY) <= secondaryR + slop) {
            return HitTarget.SECONDARY
        }
        if (resetVisible && hypot(x - resetX, y - resetY) <= resetR + slop) {
            return HitTarget.RESET
        }
        return HitTarget.NONE
    }

    private fun fireHitAction(hit: HitTarget, exactNanos: Long, lagMs: Float) {
        val cb = callbacks ?: return
        when (hit) {
            HitTarget.PRIMARY -> cb.onPrimaryToggle(exactNanos, lagMs)
            HitTarget.SECONDARY -> {
                if (settings.buttonLayoutMode == ButtonLayoutMode.DUAL_FIXED &&
                    (runState == RunState.PAUSED || runState == RunState.FINISHED)
                ) {
                    cb.onReset(exactNanos, lagMs)
                } else {
                    cb.onSecondaryLap(exactNanos, lagMs)
                }
            }
            HitTarget.RESET -> cb.onReset(exactNanos, lagMs)
            HitTarget.NONE -> {}
        }
    }

    private fun drawCenteredText(canvas: Canvas, text: String, cx: Float, cy: Float) {
        val fm = textPaint.fontMetrics
        canvas.drawText(text, cx, cy - (fm.ascent + fm.descent) * 0.5f, textPaint)
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    private fun isColorLight(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum > 158.0
    }

    companion object {
        fun computeHardwareCompensatedTiming(event: MotionEvent): Pair<Long, Float> {
            val nowElapsed = SystemClock.elapsedRealtimeNanos()
            val nowUptime = SystemClock.uptimeNanos()
            val lagNanos = (nowUptime - event.eventTimeNanos).coerceIn(0L, 50_000_000L)
            return (nowElapsed - lagNanos) to (lagNanos / 1_000_000f)
        }
    }
}
