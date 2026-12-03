package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.*
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tactile Braun / Swiss chronograph pusher button bar with 120Hz physical spring morphing
 * and 480Hz hardware-timestamped ACTION_DOWN zero-latency trigger (Q7-A, Q8-A, Q9-A, Q33-C, Q36-C, Q37-A).
 */
class TactilePusherView(
    context: Context,
    private val fontManager: FontManager
) : View(context) {

    interface ActionCallbacks {
        fun onPrimaryToggle(exactElapsedNanos: Long)
        fun onSecondaryLap(exactElapsedNanos: Long)
        fun onReset(exactElapsedNanos: Long)
    }

    var callbacks: ActionCallbacks? = null
    var onNeedAnimationFrame: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var settings: AppSettings = AppSettings()
    private var runState: RunState = RunState.IDLE
    private var appMode: AppMode = AppMode.STOPWATCH

    // 120Hz Springs for morphing layout & physical press depression
    private val splitSpring = SpringValue(0f, stiffness = 320f, damping = 28f)
    private val primaryPressSpring = SpringValue(1f, stiffness = 620f, damping = 34f)
    private val secondaryPressSpring = SpringValue(1f, stiffness = 620f, damping = 34f)
    private val resetPressSpring = SpringValue(1f, stiffness = 620f, damping = 34f)
    private val activeFillSpring = SpringValue(1f, stiffness = 260f, damping = 26f)

    // Hit target tracking
    private enum class HitTarget { NONE, PRIMARY, SECONDARY, RESET }
    private var activeDownTarget = HitTarget.NONE

    // Computed button geometry (cx, cy, radius)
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
        typeface = fontManager.mono(600)
    }

    fun update(newSettings: AppSettings, newState: RunState, newMode: AppMode) {
        settings = newSettings
        runState = newState
        appMode = newMode

        // Morphing two-button split: 0 = single centered START, 1 = twin buttons
        val shouldSplit = when (settings.buttonLayoutMode) {
            ButtonLayoutMode.MORPH_TWO_BUTTON -> runState == RunState.RUNNING || runState == RunState.PAUSED
            ButtonLayoutMode.THREE_BUTTON -> true
            ButtonLayoutMode.FULLSCREEN_TAP -> false
        }
        splitSpring.target = if (shouldSplit) 1f else 0f

        // Primary button accent fill: solid accent when START/RESUME, crisp outline when STOP/PRESTART
        activeFillSpring.target = when (runState) {
            RunState.IDLE, RunState.PAUSED -> 1f
            RunState.RUNNING, RunState.PRESTART, RunState.FINISHED -> 0f
        }
        invalidate()
    }

    fun stepAnimation(dtSeconds: Float): Boolean {
        val a = splitSpring.step(dtSeconds)
        val b = primaryPressSpring.step(dtSeconds)
        val c = secondaryPressSpring.step(dtSeconds)
        val d = resetPressSpring.step(dtSeconds)
        val e = activeFillSpring.step(dtSeconds)
        val any = a || b || c || d || e
        if (any) invalidate()
        return any
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> (72 * density).roundToInt()
            else -> (118 * density).roundToInt()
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

        when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> drawFullscreenHintBar(canvas, w, h, primaryCol, accent)
            ButtonLayoutMode.THREE_BUTTON -> drawThreeButtonLayout(canvas, w, cy, primaryCol, accent)
            ButtonLayoutMode.MORPH_TWO_BUTTON -> drawMorphTwoButtonLayout(canvas, w, cy, primaryCol, accent)
        }
    }

    private fun drawMorphTwoButtonLayout(
        canvas: Canvas,
        w: Float,
        cy: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val s = splitSpring.value.coerceIn(0f, 1f)
        val maxBtnR = min(40f * density, height * 0.42f)
        val spread = min(w * 0.23f, 92f * density) * s
        val swap = if (settings.swapButtonsLeftRight) -1f else 1f

        primaryR = maxBtnR
        primaryX = w * 0.5f + spread * swap
        primaryY = cy

        secondaryVisible = s > 0.04f && (runState == RunState.RUNNING || runState == RunState.PAUSED)
        secondaryR = maxBtnR * (0.76f + 0.14f * s)
        secondaryX = w * 0.5f - spread * swap
        secondaryY = cy

        resetVisible = false

        // Secondary pusher (LAP when running in SW, RESET when paused)
        if (secondaryVisible) {
            val isResetRole = (runState == RunState.PAUSED)
            val secLabel = when {
                isResetRole -> "RESET"
                appMode == AppMode.STOPWATCH -> "LAP"
                else -> "MARK"
            }
            val rScaled = secondaryR * secondaryPressSpring.value
            val alpha = s

            fillPaint.color = withAlpha(primaryCol, 0.06f * alpha)
            canvas.drawCircle(secondaryX, secondaryY, rScaled, fillPaint)

            strokePaint.strokeWidth = 1.25f * density
            strokePaint.color = withAlpha(primaryCol, (if (isResetRole) 0.42f else 0.55f) * alpha)
            canvas.drawCircle(secondaryX, secondaryY, rScaled, strokePaint)

            textPaint.textSize = 11f * density
            textPaint.color = withAlpha(primaryCol, 0.90f * alpha)
            drawCenteredText(canvas, secLabel, secondaryX, secondaryY)
        }

        // Primary pusher (START / STOP / RESUME / RESET)
        val priLabel = when (runState) {
            RunState.IDLE -> "START"
            RunState.PRESTART -> "CANCEL"
            RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
            RunState.FINISHED -> "RESET"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, primaryCol, accent)
    }

    private fun drawThreeButtonLayout(
        canvas: Canvas,
        w: Float,
        cy: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val centerR = min(40f * density, height * 0.42f)
        val sideR = centerR * 0.80f
        val offset = min(w * 0.30f, 118f * density)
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

        // Reset button (enabled only when paused/finished/idle per Q11-A)
        val resetEnabled = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        val rr = resetR * resetPressSpring.value
        fillPaint.color = withAlpha(primaryCol, if (resetEnabled) 0.06f else 0.02f)
        canvas.drawCircle(resetX, resetY, rr, fillPaint)
        strokePaint.strokeWidth = 1.2f * density
        strokePaint.color = withAlpha(primaryCol, if (resetEnabled) 0.48f else 0.16f)
        canvas.drawCircle(resetX, resetY, rr, strokePaint)
        textPaint.textSize = 10.5f * density
        textPaint.color = withAlpha(primaryCol, if (resetEnabled) 0.88f else 0.25f)
        drawCenteredText(canvas, "RESET", resetX, resetY)

        // Lap button
        val lapEnabled = (runState == RunState.RUNNING || runState == RunState.PAUSED)
        val sr = secondaryR * secondaryPressSpring.value
        fillPaint.color = withAlpha(primaryCol, if (lapEnabled) 0.06f else 0.02f)
        canvas.drawCircle(secondaryX, secondaryY, sr, fillPaint)
        strokePaint.strokeWidth = 1.2f * density
        strokePaint.color = withAlpha(primaryCol, if (lapEnabled) 0.55f else 0.16f)
        canvas.drawCircle(secondaryX, secondaryY, sr, strokePaint)
        textPaint.textSize = 10.5f * density
        textPaint.color = withAlpha(primaryCol, if (lapEnabled) 0.92f else 0.25f)
        drawCenteredText(canvas, if (appMode == AppMode.STOPWATCH) "LAP" else "MARK", secondaryX, secondaryY)

        // Primary Start/Stop
        val priLabel = when (runState) {
            RunState.IDLE -> "START"
            RunState.PRESTART -> "CANCEL"
            RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
            RunState.FINISHED -> "START"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, primaryCol, accent)
    }

    private fun drawFullscreenHintBar(
        canvas: Canvas,
        w: Float,
        h: Float,
        primaryCol: Int,
        accent: Int
    ) {
        val cy = h * 0.5f
        val r = 24f * density
        primaryVisibleSetupForFullscreen(w, cy, r)

        val hint = when (runState) {
            RunState.IDLE -> "画面タップで START"
            RunState.RUNNING -> "画面タップで STOP   ·   右ボタンで LAP"
            RunState.PAUSED -> "画面タップで RESUME   ·   左ボタンで RESET"
            RunState.PRESTART -> "画面タップで キャンセル"
            RunState.FINISHED -> "画面タップで RESET"
        }
        textPaint.textSize = 10.5f * density
        textPaint.color = withAlpha(primaryCol, 0.42f)
        drawCenteredText(canvas, hint, w * 0.5f, cy)

        if (runState == RunState.RUNNING) {
            strokePaint.strokeWidth = 1.2f * density
            strokePaint.color = withAlpha(accent, 0.7f)
            canvas.drawCircle(secondaryX, secondaryY, secondaryR * secondaryPressSpring.value, strokePaint)
            textPaint.color = accent
            drawCenteredText(canvas, "LAP", secondaryX, secondaryY)
        } else if (runState == RunState.PAUSED || runState == RunState.FINISHED) {
            strokePaint.strokeWidth = 1.2f * density
            strokePaint.color = withAlpha(primaryCol, 0.5f)
            canvas.drawCircle(resetX, resetY, resetR * resetPressSpring.value, strokePaint)
            textPaint.color = primaryCol
            drawCenteredText(canvas, "RST", resetX, resetY)
        }
    }

    private fun primaryVisibleSetupForFullscreen(w: Float, cy: Float, r: Float) {
        primaryR = 0f
        secondaryVisible = (runState == RunState.RUNNING)
        secondaryX = w - 42f * density
        secondaryY = cy
        secondaryR = r
        resetVisible = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        resetX = 42f * density
        resetY = cy
        resetR = r
    }

    private fun drawPrimaryPusherCircle(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        r: Float,
        label: String,
        primaryCol: Int,
        accent: Int
    ) {
        val fillRatio = activeFillSpring.value.coerceIn(0f, 1f)

        // Outer precision bezel ring (Braun mechanical pusher detail)
        strokePaint.strokeWidth = 1.2f * density
        strokePaint.color = withAlpha(accent, 0.35f + (1f - fillRatio) * 0.55f)
        canvas.drawCircle(cx, cy, r + 4.5f * density, strokePaint)

        // Inner fill transitions smoothly between vibrant Braun accent and subtle dark glass
        if (fillRatio > 0.02f) {
            fillPaint.color = withAlpha(accent, fillRatio)
            canvas.drawCircle(cx, cy, r, fillPaint)
        }
        if (fillRatio < 0.98f) {
            fillPaint.color = withAlpha(accent, (1f - fillRatio) * 0.14f)
            canvas.drawCircle(cx, cy, r, fillPaint)
            strokePaint.strokeWidth = 1.8f * density
            strokePaint.color = withAlpha(accent, 1f - fillRatio * 0.4f)
            canvas.drawCircle(cx, cy, r, strokePaint)
        }

        // High-contrast label color (pure black on bright Braun orange/yellow/white, bright accent on dark stop ring)
        val solidTextCol = if (isColorLight(accent)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        textPaint.textSize = 11.5f * density
        textPaint.color = if (fillRatio > 0.5f) solidTextCol else accent
        drawCenteredText(canvas, label, cx, cy)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val exactNanos = computeHardwareCompensatedElapsedNanos(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTest(event.x, event.y)
                if (hit == HitTarget.NONE) return false
                activeDownTarget = hit
                setPressedScale(hit, 0.91f)
                onNeedAnimationFrame?.invoke()

                // Q7-A & Q37-A: 480Hz zero-latency ACTION_DOWN firing strictly on button zones
                if (settings.touchTriggerMode == TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY) {
                    fireHitAction(hit, exactNanos)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val target = activeDownTarget
                resetPressedScales()
                activeDownTarget = HitTarget.NONE
                onNeedAnimationFrame?.invoke()
                if (target != HitTarget.NONE && settings.touchTriggerMode == TouchTriggerMode.ACTION_UP_STANDARD) {
                    if (hitTest(event.x, event.y) == target) {
                        fireHitAction(target, exactNanos)
                    }
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                resetPressedScales()
                activeDownTarget = HitTarget.NONE
                onNeedAnimationFrame?.invoke()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTest(x: Float, y: Float): HitTarget {
        val slop = 14f * density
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

    private fun fireHitAction(hit: HitTarget, exactNanos: Long) {
        val cb = callbacks ?: return
        when (hit) {
            HitTarget.PRIMARY -> {
                if (runState == RunState.FINISHED && settings.buttonLayoutMode == ButtonLayoutMode.MORPH_TWO_BUTTON) {
                    cb.onReset(exactNanos)
                } else {
                    cb.onPrimaryToggle(exactNanos)
                }
            }
            HitTarget.SECONDARY -> {
                if (settings.buttonLayoutMode == ButtonLayoutMode.MORPH_TWO_BUTTON && runState == RunState.PAUSED) {
                    cb.onReset(exactNanos)
                } else {
                    cb.onSecondaryLap(exactNanos)
                }
            }
            HitTarget.RESET -> cb.onReset(exactNanos)
            HitTarget.NONE -> {}
        }
    }

    private fun setPressedScale(hit: HitTarget, scale: Float) {
        when (hit) {
            HitTarget.PRIMARY -> primaryPressSpring.target = scale
            HitTarget.SECONDARY -> secondaryPressSpring.target = scale
            HitTarget.RESET -> resetPressSpring.target = scale
            HitTarget.NONE -> {}
        }
    }

    private fun resetPressedScales() {
        primaryPressSpring.target = 1f
        secondaryPressSpring.target = 1f
        resetPressSpring.target = 1f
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
        /**
         * Compensates touch-dispatch latency using POCO F7 480Hz hardware eventTimeNanos
         * aligned onto SystemClock.elapsedRealtimeNanos() domain.
         */
        fun computeHardwareCompensatedElapsedNanos(event: MotionEvent): Long {
            val nowElapsed = SystemClock.elapsedRealtimeNanos()
            val nowUptime = SystemClock.uptimeNanos()
            val lag = (nowUptime - event.eventTimeNanos).coerceIn(0L, 50_000_000L)
            return nowElapsed - lag
        }
    }
}
