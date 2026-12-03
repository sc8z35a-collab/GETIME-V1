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
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Tactile Braun / Swiss chronograph pusher controls with:
 * - 480Hz unbuffered touch input (requestUnbufferedDispatch(SOURCE_TOUCHSCREEN))
 * - Fixed dual-button layout by default (START/STOP/RESUME + LAP/RESET)
 * - Exact analytical 120Hz springs + dual-harmonic shockwaves + bezel contraction
 * - Fixes HW-63..71:
 *   * Full multi-touch activePointerId tracking (ACTION_POINTER_DOWN/UP/MOVE/CANCEL)
 *   * Disabled pushers reject hits (no ghost shockwaves/recoil/callbacks/release haptics)
 *   * Geometry precomputed in updateGeometry() before hitTest (never stale on first 480Hz touch)
 *   * Nearest-target hit selection & width-capped radii preventing button collisions on narrow screens
 *   * Unclipped shockwaves, zero final-frame ghosting, zero-alloc timing & Paint.FontMetrics
 *   * swapButtonsLeftRight in FULLSCREEN_TAP, smooth fill cross-fade, WCAG 2.1 luminance contrast
 *   * Clears stuck press state on window focus loss / detach, requestLayout on layout-mode switch,
 *     auto-fitted button label text, dynamic density, TalkBack performClick/contentDescription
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

    private val density: Float
        get() = resources.displayMetrics.density

    private var settings: AppSettings = AppSettings()
    private var runState: RunState = RunState.IDLE
    private var appMode: AppMode = AppMode.STOPWATCH

    // Elastic mechanical springs
    private val primaryPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val secondaryPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val resetPressSpring = SpringValue(1f, stiffness = 780f, damping = 23f)
    private val primaryBezelSpring = SpringValue(1f, stiffness = 620f, damping = 26f)
    private val activeFillSpring = SpringValue(1f, stiffness = 290f, damping = 26f)

    // Impact glow flash per button
    private var primaryImpactGlow = 0f
    private var secondaryImpactGlow = 0f
    private var resetImpactGlow = 0f

    // Zero-allocation fixed shockwave ripple pool
    private val waveActive = BooleanArray(4)
    private val waveX = FloatArray(4)
    private val waveY = FloatArray(4)
    private val waveBaseR = FloatArray(4)
    private val waveMaxExpand = FloatArray(4)
    private val waveProgress = FloatArray(4)
    private val waveColor = IntArray(4)
    private var waveCursor = 0

    private enum class HitTarget { NONE, PRIMARY, SECONDARY, RESET }
    private var activeDownTarget = HitTarget.NONE
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private var geometryDirty = true
    private var primaryX = 0f
    private var primaryY = 0f
    private var primaryR = 0f

    private var secondaryX = 0f
    private var secondaryY = 0f
    private var secondaryR = 0f
    private var secondaryVisible = false
    private var secondaryEnabled = false

    private var resetX = 0f
    private var resetY = 0f
    private var resetR = 0f
    private var resetVisible = false
    private var resetEnabled = false

    // Zero-alloc scratch fields for timing & font metrics (HW-69)
    private var scratchExactNanos = 0L
    private var scratchLagMs = 0f
    private val reusableFm = Paint.FontMetrics()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.14f
        typeface = fontManager.mono(650)
    }

    init {
        isClickable = true
        isFocusable = true
        contentDescription = "クロノグラフ操作ボタン"
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        try {
            requestUnbufferedDispatch(InputDevice.SOURCE_TOUCHSCREEN)
        } catch (_: Exception) {
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelActiveTouchState()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            cancelActiveTouchState()
        }
    }

    private fun cancelActiveTouchState() {
        if (activeDownTarget != HitTarget.NONE || activePointerId != MotionEvent.INVALID_POINTER_ID) {
            activeDownTarget = HitTarget.NONE
            activePointerId = MotionEvent.INVALID_POINTER_ID
            releasePressVisuals()
            onNeedAnimationFrame?.invoke()
            invalidate()
        }
    }

    fun update(newSettings: AppSettings, newState: RunState, newMode: AppMode) {
        val layoutChanged = settings.buttonLayoutMode != newSettings.buttonLayoutMode
        settings = newSettings
        runState = newState
        appMode = newMode
        geometryDirty = true

        activeFillSpring.target = when (runState) {
            RunState.IDLE, RunState.PAUSED -> 1f
            RunState.RUNNING, RunState.PRESTART, RunState.FINISHED -> 0f
        }
        updateAccessibilityDescription()

        if (layoutChanged) {
            requestLayout()
        }
        if (width > 0 && height > 0) {
            updateGeometry(width.toFloat(), height.toFloat())
        }
        onNeedAnimationFrame?.invoke()
        invalidate()
    }

    private fun updateAccessibilityDescription() {
        val pri = when (runState) {
            RunState.IDLE, RunState.FINISHED -> "スタート"
            RunState.PRESTART, RunState.RUNNING -> "ストップ"
            RunState.PAUSED -> "再開"
        }
        val sec = when {
            runState == RunState.PAUSED || runState == RunState.FINISHED -> "リセット"
            appMode == AppMode.STOPWATCH -> "ラップ"
            else -> ""
        }
        contentDescription = if (sec.isNotEmpty()) "$pri と $sec ボタン" else "$pri ボタン"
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

        // HW-68: Always invalidate on the frame a shockwave clears so no ghost ring remains
        var waveClearedThisFrame = false
        for (i in waveActive.indices) {
            if (waveActive[i]) {
                waveProgress[i] += dtSeconds * 3.1f
                if (waveProgress[i] >= 1f) {
                    waveActive[i] = false
                    waveClearedThisFrame = true
                } else {
                    any = true
                }
            }
        }

        if (any || waveClearedThisFrame) invalidate()
        return any
    }

    private fun spawnShockwave(x: Float, y: Float, baseR: Float, color: Int) {
        val idx = waveCursor and 3
        waveCursor++
        waveActive[idx] = true
        waveX[idx] = x
        waveY[idx] = y
        waveBaseR[idx] = baseR
        // HW-67: Bound maximum shockwave radius strictly inside view bounds so rings never clip flat
        val maxAvail = min(
            min(x - 2f * density, width - x - 2f * density),
            min(y - 2f * density, height - y - 2f * density)
        ).coerceAtLeast(baseR * 1.15f)
        val desiredMax = baseR * 1.72f
        val effectiveMax = min(desiredMax, maxAvail)
        waveMaxExpand[idx] = ((effectiveMax / baseR.coerceAtLeast(1f)) - 1.02f).coerceAtLeast(0.12f)
        waveProgress[idx] = 0f
        waveColor[idx] = color
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        geometryDirty = true
        if (w > 0 && h > 0) {
            updateGeometry(w.toFloat(), h.toFloat())
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = density
        val desiredH = when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> (92 * d).roundToInt()
            else -> (144 * d).roundToInt()
        }
        val defaultW = (320 * d).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    /**
     * HW-65 & HW-66: Precomputes collision-free button centers, radii, and enabled flags
     * independent of onDraw() so 480Hz touches never hit stale coordinates.
     */
    private fun updateGeometry(w: Float, h: Float) {
        geometryDirty = false
        val d = density
        val cy = h * 0.5f
        val swap = if (settings.swapButtonsLeftRight) -1f else 1f
        val isLapSupported = (appMode == AppMode.STOPWATCH)

        when (settings.buttonLayoutMode) {
            ButtonLayoutMode.DUAL_FIXED -> {
                val maxRByWidth = (w - 48f * d) / 4.6f
                val btnR = min(min(40f * d, h * 0.34f), maxRByWidth).coerceAtLeast(22f * d)
                val minSpread = btnR * 1.24f
                val spread = min(w * 0.24f, 94f * d).coerceAtLeast(minSpread).coerceAtMost((w * 0.5f) - btnR - 10f * d)

                primaryR = btnR
                primaryX = w * 0.5f + spread * swap
                primaryY = cy

                secondaryVisible = true
                secondaryR = btnR * 0.90f
                secondaryX = w * 0.5f - spread * swap
                secondaryY = cy
                secondaryEnabled = when (runState) {
                    RunState.PAUSED, RunState.FINISHED -> true
                    RunState.RUNNING -> isLapSupported
                    RunState.IDLE, RunState.PRESTART -> false
                }

                resetVisible = false
                resetEnabled = false
                resetR = 0f
            }

            ButtonLayoutMode.THREE_BUTTON -> {
                val maxCenterByWidth = (w - 56f * d) / 6.2f
                val centerR = min(min(40f * d, h * 0.34f), maxCenterByWidth).coerceAtLeast(20f * d)
                val sideR = centerR * 0.80f
                val minOffset = centerR + sideR + 12f * d
                val maxOffset = (w * 0.5f) - sideR - 10f * d
                val offset = min(w * 0.31f, 120f * d).coerceIn(min(minOffset, maxOffset), maxOf(minOffset, maxOffset))

                primaryX = w * 0.5f
                primaryY = cy
                primaryR = centerR

                resetVisible = true
                resetX = w * 0.5f - offset * swap
                resetY = cy
                resetR = sideR
                resetEnabled = (runState == RunState.PAUSED || runState == RunState.FINISHED)

                secondaryVisible = true
                secondaryX = w * 0.5f + offset * swap
                secondaryY = cy
                secondaryR = sideR
                secondaryEnabled = isLapSupported && (runState == RunState.RUNNING || runState == RunState.PAUSED)
            }

            ButtonLayoutMode.FULLSCREEN_TAP -> {
                val r = min(25f * d, h * 0.32f).coerceAtLeast(18f * d)
                val sideEdge = (48f * d).coerceAtMost(w * 0.28f)
                primaryR = 0f
                // HW-70: Respect swapButtonsLeftRight in FULLSCREEN_TAP too
                val lapOnRight = !settings.swapButtonsLeftRight
                secondaryVisible = isLapSupported && (runState == RunState.RUNNING)
                secondaryEnabled = secondaryVisible
                secondaryX = if (lapOnRight) w - sideEdge else sideEdge
                secondaryY = cy
                secondaryR = r

                resetVisible = (runState == RunState.PAUSED || runState == RunState.FINISHED)
                resetEnabled = resetVisible
                resetX = if (lapOnRight) sideEdge else w - sideEdge
                resetY = cy
                resetR = r
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (geometryDirty) updateGeometry(w, h)

        val accent = settings.activeAccentColor
        val primaryCol = settings.primaryTextColor

        drawShockwaves(canvas)

        when (settings.buttonLayoutMode) {
            ButtonLayoutMode.FULLSCREEN_TAP -> drawFullscreenHintBar(canvas, primaryCol, accent)
            ButtonLayoutMode.THREE_BUTTON -> drawThreeButtonLayout(canvas, primaryCol, accent)
            ButtonLayoutMode.DUAL_FIXED -> drawDualFixedLayout(canvas, primaryCol, accent)
        }
    }

    private fun drawShockwaves(canvas: Canvas) {
        val d = density
        for (i in waveActive.indices) {
            if (!waveActive[i]) continue
            val t = waveProgress[i]
            val ease = 1f - (1f - t) * (1f - t) * (1f - t)
            val expand = waveMaxExpand[i]
            val r1 = waveBaseR[i] * (1.02f + ease * expand)
            val alpha1 = (1f - t) * (1f - t) * 0.72f
            strokePaint.strokeWidth = (2.2f * (1f - t) + 0.4f) * d
            strokePaint.color = withAlpha(waveColor[i], alpha1)
            canvas.drawCircle(waveX[i], waveY[i], r1, strokePaint)

            if (t > 0.14f) {
                val t2 = ((t - 0.14f) / 0.86f).coerceIn(0f, 1f)
                val ease2 = 1f - (1f - t2) * (1f - t2)
                val r2 = waveBaseR[i] * (1.0f + ease2 * expand * 0.62f)
                val alpha2 = (1f - t2) * 0.36f
                strokePaint.strokeWidth = (1.1f * (1f - t2) + 0.3f) * d
                strokePaint.color = withAlpha(waveColor[i], alpha2)
                canvas.drawCircle(waveX[i], waveY[i], r2, strokePaint)
            }
        }
    }

    private fun drawDualFixedLayout(canvas: Canvas, primaryCol: Int, accent: Int) {
        val d = density
        val isResetRole = (runState == RunState.PAUSED || runState == RunState.FINISHED)
        val secLabel = if (isResetRole) "RESET" else "LAP"
        val rScaled = secondaryR * secondaryPressSpring.value

        fillPaint.color = withAlpha(primaryCol, (if (secondaryEnabled) 0.06f else 0.02f) + secondaryImpactGlow * 0.22f)
        canvas.drawCircle(secondaryX, secondaryY, rScaled, fillPaint)

        strokePaint.strokeWidth = (1.35f + secondaryImpactGlow * 1.1f) * d
        strokePaint.color = withAlpha(primaryCol, (if (secondaryEnabled) 0.58f else 0.18f) + secondaryImpactGlow * 0.40f)
        canvas.drawCircle(secondaryX, secondaryY, rScaled, strokePaint)

        textPaint.color = withAlpha(primaryCol, if (secondaryEnabled) 0.94f else 0.28f)
        drawFittedCenteredText(canvas, secLabel, secondaryX, secondaryY, secondaryR * 1.56f, 11.5f * d)

        val priLabel = when (runState) {
            RunState.IDLE, RunState.FINISHED -> "START"
            RunState.PRESTART, RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, accent)
    }

    private fun drawThreeButtonLayout(canvas: Canvas, primaryCol: Int, accent: Int) {
        val d = density
        val rr = resetR * resetPressSpring.value
        fillPaint.color = withAlpha(primaryCol, (if (resetEnabled) 0.06f else 0.02f) + resetImpactGlow * 0.20f)
        canvas.drawCircle(resetX, resetY, rr, fillPaint)
        strokePaint.strokeWidth = (1.25f + resetImpactGlow * 1.0f) * d
        strokePaint.color = withAlpha(primaryCol, if (resetEnabled) 0.52f else 0.16f)
        canvas.drawCircle(resetX, resetY, rr, strokePaint)
        textPaint.color = withAlpha(primaryCol, if (resetEnabled) 0.90f else 0.25f)
        drawFittedCenteredText(canvas, "RESET", resetX, resetY, resetR * 1.56f, 10.5f * d)

        val sr = secondaryR * secondaryPressSpring.value
        fillPaint.color = withAlpha(primaryCol, (if (secondaryEnabled) 0.06f else 0.02f) + secondaryImpactGlow * 0.22f)
        canvas.drawCircle(secondaryX, secondaryY, sr, fillPaint)
        strokePaint.strokeWidth = (1.25f + secondaryImpactGlow * 1.0f) * d
        strokePaint.color = withAlpha(primaryCol, if (secondaryEnabled) 0.58f else 0.16f)
        canvas.drawCircle(secondaryX, secondaryY, sr, strokePaint)
        textPaint.color = withAlpha(primaryCol, if (secondaryEnabled) 0.94f else 0.25f)
        drawFittedCenteredText(canvas, "LAP", secondaryX, secondaryY, secondaryR * 1.56f, 10.5f * d)

        val priLabel = when (runState) {
            RunState.IDLE, RunState.FINISHED -> "START"
            RunState.PRESTART, RunState.RUNNING -> "STOP"
            RunState.PAUSED -> "RESUME"
        }
        drawPrimaryPusherCircle(canvas, primaryX, primaryY, primaryR * primaryPressSpring.value, priLabel, accent)
    }

    private fun drawFullscreenHintBar(canvas: Canvas, primaryCol: Int, accent: Int) {
        val d = density
        val readableAccent = ensureReadableAgainstBg(accent, settings.backgroundColor, primaryCol)
        if (secondaryVisible) {
            fillPaint.color = withAlpha(readableAccent, secondaryImpactGlow * 0.28f)
            canvas.drawCircle(secondaryX, secondaryY, secondaryR * secondaryPressSpring.value, fillPaint)
            strokePaint.strokeWidth = 1.3f * d
            strokePaint.color = withAlpha(readableAccent, 0.78f)
            canvas.drawCircle(secondaryX, secondaryY, secondaryR * secondaryPressSpring.value, strokePaint)
            textPaint.color = readableAccent
            drawFittedCenteredText(canvas, "LAP", secondaryX, secondaryY, secondaryR * 1.56f, 10.5f * d)
        }
        if (resetVisible) {
            fillPaint.color = withAlpha(primaryCol, resetImpactGlow * 0.22f)
            canvas.drawCircle(resetX, resetY, resetR * resetPressSpring.value, fillPaint)
            strokePaint.strokeWidth = 1.3f * d
            strokePaint.color = withAlpha(primaryCol, 0.55f)
            canvas.drawCircle(resetX, resetY, resetR * resetPressSpring.value, strokePaint)
            textPaint.color = primaryCol
            drawFittedCenteredText(canvas, "RST", resetX, resetY, resetR * 1.56f, 10.5f * d)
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
        val d = density
        val fillRatio = activeFillSpring.value.coerceIn(0f, 1f)
        val outlineRatio = 1f - fillRatio
        val bezelGap = (1.6f + 3.4f * primaryBezelSpring.value) * d
        val readableAccent = ensureReadableAgainstBg(accent, settings.backgroundColor, settings.primaryTextColor)

        // Outer mechanical bezel contracts tightly on press
        strokePaint.strokeWidth = (1.25f + primaryImpactGlow * 1.3f) * d
        strokePaint.color = withAlpha(readableAccent, (0.36f + outlineRatio * 0.52f + primaryImpactGlow * 0.35f).coerceAtMost(1f))
        canvas.drawCircle(cx, cy, r + bezelGap, strokePaint)

        // Core solid fill
        if (fillRatio > 0.005f) {
            fillPaint.color = withAlpha(accent, fillRatio)
            canvas.drawCircle(cx, cy, r, fillPaint)
        }

        // Smooth continuous outline cross-fade (HW-70: eliminates abrupt pop at 0.98f)
        if (outlineRatio > 0.005f) {
            fillPaint.color = withAlpha(readableAccent, outlineRatio * 0.14f + primaryImpactGlow * 0.25f)
            canvas.drawCircle(cx, cy, r, fillPaint)
            strokePaint.strokeWidth = (1.9f + primaryImpactGlow * 1.1f) * d
            strokePaint.color = withAlpha(readableAccent, outlineRatio)
            canvas.drawCircle(cx, cy, r, strokePaint)
        }

        if (primaryImpactGlow > 0.02f) {
            fillPaint.color = withAlpha(Color.WHITE, primaryImpactGlow * 0.26f)
            canvas.drawCircle(cx, cy, r, fillPaint)
        }

        // HW-70: True WCAG 2.1 contrast selection for solid & outline button labels
        val solidTextCol = bestContrastTextOn(accent)
        textPaint.color = if (fillRatio > 0.5f) solidTextCol else readableAccent
        drawFittedCenteredText(canvas, label, cx, cy, r * 1.62f, 11.5f * d)
    }

    override fun performClick(): Boolean {
        super.performClick()
        // TalkBack / accessibility single-action activation toggles primary start/stop
        val now = SystemClock.elapsedRealtimeNanos()
        callbacks?.onPrimaryToggle(now, 0f)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (geometryDirty && width > 0 && height > 0) {
            updateGeometry(width.toFloat(), height.toFloat())
        }
        val action = event.actionMasked

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                val hit = hitTest(event.x, event.y)
                if (hit == HitTarget.NONE) return false
                computeHardwareCompensatedTimingScratch(event)
                activePointerId = event.getPointerId(0)
                activeDownTarget = hit
                triggerPressVisuals(hit)
                onNeedAnimationFrame?.invoke()
                if (settings.touchTriggerMode == TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY) {
                    fireHitAction(hit, scratchExactNanos, scratchLagMs)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // HW-63: Ignore secondary fingers while tracking active pointer
                return activePointerId != MotionEvent.INVALID_POINTER_ID
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return false
                if (settings.touchTriggerMode == TouchTriggerMode.ACTION_UP_STANDARD) {
                    val stillOver = hitTest(event.getX(idx), event.getY(idx)) == activeDownTarget
                    if (!stillOver) {
                        releasePressVisuals()
                        onNeedAnimationFrame?.invoke()
                        invalidate()
                    } else {
                        setPressedTargetSpring(activeDownTarget)
                        onNeedAnimationFrame?.invoke()
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    handleTrackedPointerUp(event, idx)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    event.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                } else 0
                handleTrackedPointerUp(event, idx)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelActiveTouchState()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun handleTrackedPointerUp(event: MotionEvent, pointerIndex: Int) {
        val target = activeDownTarget
        releasePressVisuals()
        activeDownTarget = HitTarget.NONE
        activePointerId = MotionEvent.INVALID_POINTER_ID
        onNeedAnimationFrame?.invoke()

        if (target != HitTarget.NONE) {
            if (settings.touchTriggerMode == TouchTriggerMode.ACTION_UP_STANDARD) {
                val ux = event.getX(pointerIndex)
                val uy = event.getY(pointerIndex)
                if (hitTest(ux, uy) == target) {
                    computeHardwareCompensatedTimingScratch(event)
                    fireHitAction(target, scratchExactNanos, scratchLagMs)
                }
            } else {
                callbacks?.onPusherReleased()
            }
        }
        invalidate()
    }

    private fun setPressedTargetSpring(hit: HitTarget) {
        when (hit) {
            HitTarget.PRIMARY -> {
                primaryPressSpring.target = 0.85f
                primaryBezelSpring.target = 0.15f
            }
            HitTarget.SECONDARY -> secondaryPressSpring.target = 0.86f
            HitTarget.RESET -> resetPressSpring.target = 0.86f
            HitTarget.NONE -> {}
        }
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

    /**
     * HW-64 & HW-66: Picks the NEAREST enabled target within touch slop; rejects disabled pushers.
     */
    private fun hitTest(x: Float, y: Float): HitTarget {
        val slop = 14f * density
        var bestTarget = HitTarget.NONE
        var bestDist = Float.MAX_VALUE

        if (primaryR > 0f) {
            val dist = hypot(x - primaryX, y - primaryY)
            if (dist <= primaryR + slop && dist < bestDist) {
                bestDist = dist
                bestTarget = HitTarget.PRIMARY
            }
        }
        if (secondaryVisible && secondaryEnabled && secondaryR > 0f) {
            val dist = hypot(x - secondaryX, y - secondaryY)
            if (dist <= secondaryR + slop && dist < bestDist) {
                bestDist = dist
                bestTarget = HitTarget.SECONDARY
            }
        }
        if (resetVisible && resetEnabled && resetR > 0f) {
            val dist = hypot(x - resetX, y - resetY)
            if (dist <= resetR + slop && dist < bestDist) {
                bestDist = dist
                bestTarget = HitTarget.RESET
            }
        }
        return bestTarget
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

    /**
     * HW-69 & HW-71: Zero-allocation FontMetrics + auto-scaled text size so "RESUME" never overflows narrow pushers.
     */
    private fun drawFittedCenteredText(
        canvas: Canvas,
        text: String,
        cx: Float,
        cy: Float,
        maxTextW: Float,
        desiredSizePx: Float
    ) {
        textPaint.textSize = desiredSizePx
        val measured = textPaint.measureText(text)
        if (measured > maxTextW && measured > 1f) {
            textPaint.textSize = (desiredSizePx * (maxTextW / measured)).coerceAtLeast(8f * density)
        }
        textPaint.getFontMetrics(reusableFm)
        canvas.drawText(text, cx, cy - (reusableFm.ascent + reusableFm.descent) * 0.5f, textPaint)
    }

    private fun computeHardwareCompensatedTimingScratch(event: MotionEvent) {
        // Dual-bracket hardware clock bridge eliminates scheduler preemption skew between CLOCK_BOOTTIME & CLOCK_MONOTONIC
        val e1 = SystemClock.elapsedRealtimeNanos()
        val nowUptime = SystemClock.uptimeNanos()
        val e2 = SystemClock.elapsedRealtimeNanos()
        val nowElapsed = e1 + ((e2 - e1) ushr 1)
        val lagNanos = (nowUptime - event.eventTimeNanos).coerceIn(0L, 50_000_000L)
        scratchExactNanos = nowElapsed - lagNanos
        scratchLagMs = lagNanos / 1_000_000f
    }

    private fun withAlpha(color: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    companion object {
        fun computeHardwareCompensatedTiming(event: MotionEvent): Pair<Long, Float> {
            val e1 = SystemClock.elapsedRealtimeNanos()
            val nowUptime = SystemClock.uptimeNanos()
            val e2 = SystemClock.elapsedRealtimeNanos()
            val nowElapsed = e1 + ((e2 - e1) ushr 1)
            val lagNanos = (nowUptime - event.eventTimeNanos).coerceIn(0L, 50_000_000L)
            return (nowElapsed - lagNanos) to (lagNanos / 1_000_000f)
        }

        fun relativeLuminance(color: Int): Double {
            fun lin(c: Int): Double {
                val s = c / 255.0
                return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            }
            return 0.2126 * lin(Color.red(color)) + 0.7152 * lin(Color.green(color)) + 0.0722 * lin(Color.blue(color))
        }

        fun contrastRatio(c1: Int, c2: Int): Double {
            val l1 = relativeLuminance(c1)
            val l2 = relativeLuminance(c2)
            val hi = maxOf(l1, l2)
            val lo = minOf(l1, l2)
            return (hi + 0.05) / (lo + 0.05)
        }

        fun bestContrastTextOn(bg: Int): Int {
            return if (contrastRatio(bg, Color.BLACK) >= contrastRatio(bg, Color.WHITE)) Color.BLACK else Color.WHITE
        }

        fun ensureReadableAgainstBg(color: Int, bg: Int, fallback: Int): Int {
            return if (contrastRatio(color, bg) >= 2.6) color else fallback
        }
    }
}
