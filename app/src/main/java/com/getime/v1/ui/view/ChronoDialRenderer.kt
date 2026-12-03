package com.getime.v1.ui.view

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared zero-allocation 120Hz Braun / Swiss Chronometer renderer used by BOTH
 * the dedicated-thread ChronoSurfaceView (MainActivity) and ChronoDialView (Settings preview).
 *
 * Ultra-minimal design:
 * - Renders ONLY the precision Swiss 60-tick clock graphic (no corner text/numeral clutter)
 *   + the live tabular variable-font time readout.
 * - Zero heap allocations per frame (reusable TimeCharBuffer + 60-entry trig LUT).
 * - Mechanical recoil kick coupled with TactilePusherView presses.
 * - Optional micro performance HUD (off by default, 5-3).
 */
class ChronoDialRenderer(
    private val density: Float,
    private val fontManager: FontManager
) {
    @Volatile
    var settings: AppSettings = AppSettings()

    // Springs & pulses stepped at 120Hz
    private val activeSpring = SpringValue(0f, stiffness = 280f, damping = 28f)
    private val pausedDimSpring = SpringValue(1f, stiffness = 220f, damping = 26f)
    private val mechanicalKickSpring = SpringValue(1f, stiffness = 820f, damping = 24f)

    private var chronoPulse: Float = 0f

    // Optional subtle vertical roll on >= second changes (zero-alloc buffers)
    private val currentBuf = TimeCharBuffer()
    private val rollOutBuf = CharArray(24)
    private var rollOutLen = 0
    private var lastSecondKey: Long = Long.MIN_VALUE
    private var rollProgress: Float = 1f

    // Zero-alloc measurement scratch arrays (widest '0' template so digits never jitter)
    private val sampleMainChars = CharArray(24)
    private val sampleFracChars = CharArray(10)

    // Reusable Paint & RectF objects
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
    }
    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val fracTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val arcRect = RectF()
    private var cachedFontKey: String = ""

    // Telemetry snapshot for optional micro Perf HUD (5-3)
    @Volatile var measuredFps: Float = 0f
    @Volatile var measuredRenderMicros: Long = 0L
    @Volatile var measuredTouchLagMs: Float = 0f
    @Volatile var displayRefreshHz: Float = 120f

    fun triggerChronoPulse() {
        chronoPulse = 1f
    }

    /**
     * Subtle physical mechanical recoil transmitted from pusher press to the clock dial.
     */
    fun triggerMechanicalKick(strength: Float = 0.018f) {
        mechanicalKickSpring.snapTo(1f + strength)
        mechanicalKickSpring.target = 1f
    }

    /**
     * Advances 120Hz springs & pulses. Returns true while animations or running clock need next frame.
     */
    fun stepAnimations(snapshot: ChronoSnapshot, dtSeconds: Float): Boolean {
        val isRunning = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
        val isPaused = snapshot.state == RunState.PAUSED

        activeSpring.target = if (isRunning) 1f else 0f
        pausedDimSpring.target = if (isPaused) 0.64f else 1f
        mechanicalKickSpring.target = 1f

        var animating = activeSpring.step(dtSeconds)
        animating = pausedDimSpring.step(dtSeconds) || animating
        animating = mechanicalKickSpring.step(dtSeconds) || animating

        if (chronoPulse > 0f) {
            chronoPulse = (chronoPulse - dtSeconds * 4.8f).coerceAtLeast(0f)
            animating = true
        }

        val s = settings
        TimeFormatter.formatInto(snapshot.displayNanos, s.precisionMode, s.hourDisplayMode, currentBuf)
        if (s.digitRollTransition) {
            if (lastSecondKey != Long.MIN_VALUE && currentBuf.mainDigitKey != lastSecondKey && isRunning) {
                rollProgress = 0f
            }
            if (rollProgress < 1f) {
                rollProgress = (rollProgress + dtSeconds * 8.5f).coerceAtMost(1f)
                animating = true
            }
            if (currentBuf.mainDigitKey != lastSecondKey) {
                if (lastSecondKey == Long.MIN_VALUE) {
                    System.arraycopy(currentBuf.mainChars, 0, rollOutBuf, 0, currentBuf.mainLen)
                    rollOutLen = currentBuf.mainLen
                }
                lastSecondKey = currentBuf.mainDigitKey
            }
        } else {
            lastSecondKey = currentBuf.mainDigitKey
            rollProgress = 1f
        }

        return animating || isRunning
    }

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        snapshot: ChronoSnapshot,
        pixelShiftX: Float,
        pixelShiftY: Float,
        clearBackground: Boolean
    ) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val s = settings
        updateFontsIfNeeded(s)

        if (clearBackground) {
            canvas.drawColor(s.backgroundColor)
        }

        canvas.save()
        if (s.hudMirrorMode) {
            canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        }
        canvas.translate(pixelShiftX, pixelShiftY)

        val accent = effectiveAccentColor(s, snapshot)
        val primary = s.primaryTextColor
        val alphaMul = pausedDimSpring.value
        val isLandscapeGiant = w > h * 1.18f || h < 230f * density

        if (isLandscapeGiant) {
            drawLandscapeGiant(canvas, w, h, s, snapshot, primary, accent, alphaMul)
        } else {
            drawPortraitChronograph(canvas, w, h, s, snapshot, primary, accent, alphaMul)
        }

        // 150ms Chrono-Pulse corner edge highlight (milestone / lap / finish)
        if (chronoPulse > 0.01f && s.milestone.visualFlash) {
            drawCornerEdgePulse(canvas, w, h, accent, chronoPulse)
        }

        // Optional ultra-minimal hardware telemetry HUD (5-3, OFF by default)
        if (s.showPerfHud && clearBackground) {
            drawPerfHud(canvas, w, h, primary, accent)
        }

        canvas.restore()
    }

    private fun effectiveAccentColor(s: AppSettings, snapshot: ChronoSnapshot): Int {
        if (snapshot.mode == AppMode.INTERVAL && snapshot.intervalPhase == IntervalPhase.REST) {
            return 0xFFCFD8DC.toInt()
        }
        return s.activeAccentColor
    }

    private fun drawPortraitChronograph(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: AppSettings,
        snapshot: ChronoSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = h * 0.50f
        val maxDiameter = min(w * 0.88f, h * 0.86f)
        val radius = maxDiameter * 0.5f * mechanicalKickSpring.value

        if (s.showChronoRing && radius > 56f * density) {
            drawSwissChronoRing(canvas, cx, cy, radius, s, snapshot, primary, accent)
        }

        if (snapshot.state == RunState.PRESTART) {
            drawPrestartDigit(canvas, cx, cy, radius * 0.62f * s.timeScale, snapshot, accent)
        } else {
            val maxTextWidth = if (s.showChronoRing && radius > 56f * density) {
                radius * 1.58f
            } else {
                w * 0.90f
            }
            drawTimeReadout(canvas, cx, cy, maxTextWidth, s, snapshot, primary, accent, alphaMul, isGiant = false)
        }
    }

    private fun drawLandscapeGiant(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: AppSettings,
        snapshot: ChronoSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = h * 0.52f

        if (s.showChronoRing) {
            val barW = w * 0.78f
            val left = cx - barW * 0.5f
            val y = h * 0.14f
            tickPaint.strokeWidth = 1f * density
            for (i in 0..60) {
                val tx = left + (barW * i / 60f)
                val major = (i % 5 == 0)
                val th = if (major) 7.5f * density else 3.5f * density
                tickPaint.color = withAlpha(primary, if (major) 0.44f else 0.18f)
                canvas.drawLine(tx, y - th * 0.5f, tx, y + th * 0.5f, tickPaint)
            }
            val px = left + barW * snapshot.dialProgressFraction.coerceIn(0f, 1f)
            ringPaint.strokeWidth = (2.2f + chronoPulse * 2f) * density
            ringPaint.color = accent
            canvas.drawLine(left, y, px, y, ringPaint)
            dotPaint.color = accent
            canvas.drawCircle(px, y, 3.2f * density, dotPaint)
        }

        if (snapshot.state == RunState.PRESTART) {
            drawPrestartDigit(canvas, cx, cy, h * 0.46f * s.timeScale, snapshot, accent)
        } else {
            drawTimeReadout(canvas, cx, cy, w * 0.88f, s, snapshot, primary, accent, alphaMul, isGiant = true)
        }
    }

    /**
     * Pure Swiss/Braun 60-tick precision clock graphic (3b-A: zero numeral index clutter).
     * Uses precomputed COS_60 / SIN_60 LUT for ~95% less CPU trigonometry per frame.
     */
    private fun drawSwissChronoRing(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        s: AppSettings,
        snapshot: ChronoSnapshot,
        primary: Int,
        accent: Int
    ) {
        val outerR = radius
        val pulseBoost = chronoPulse

        // 1. Hairline base ring
        ringPaint.strokeWidth = (0.9f + pulseBoost * 1.9f) * density
        ringPaint.color = if (pulseBoost > 0.02f) {
            blendColor(withAlpha(primary, 0.14f), accent, pulseBoost * 0.85f)
        } else {
            withAlpha(primary, 0.13f)
        }
        canvas.drawCircle(cx, cy, outerR, ringPaint)

        // 2. 60 precision ticks via precomputed LUT
        val majorLen = 10.0f * density
        val minorLen = 4.8f * density
        val rOuter = outerR - 1.5f * density
        for (i in 0 until 60) {
            val cosA = COS_60[i]
            val sinA = SIN_60[i]
            val isCardinal = (i % 15 == 0)
            val isMajor = (i % 5 == 0)

            val len = when {
                isCardinal -> majorLen * 1.30f
                isMajor -> majorLen
                else -> minorLen
            }
            tickPaint.strokeWidth = when {
                isCardinal -> 1.75f * density
                isMajor -> 1.25f * density
                else -> 0.85f * density
            }
            val alpha = when {
                isCardinal -> 0.82f
                isMajor -> 0.46f
                else -> 0.20f
            }
            tickPaint.color = if (pulseBoost > 0.05f && isMajor) {
                blendColor(withAlpha(primary, alpha), accent, pulseBoost * 0.78f)
            } else {
                withAlpha(primary, alpha)
            }
            val rInner = rOuter - len
            canvas.drawLine(cx + cosA * rOuter, cy + sinA * rOuter, cx + cosA * rInner, cy + sinA * rInner, tickPaint)
        }

        // 3. Sweep progress arc
        val progress = snapshot.dialProgressFraction.coerceIn(0f, 1f)
        val sweepDeg = progress * 360f
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)

        if (snapshot.mode == AppMode.STOPWATCH && snapshot.state != RunState.PRESTART) {
            if (snapshot.totalElapsedNanos > 0L) {
                ringPaint.strokeWidth = (2.1f + pulseBoost * 2.2f) * density
                ringPaint.color = withAlpha(accent, 0.30f + activeSpring.value * 0.34f)
                canvas.drawArc(arcRect, -90f, sweepDeg, false, ringPaint)
            }
        } else {
            ringPaint.strokeWidth = (2.4f + pulseBoost * 2.2f) * density
            ringPaint.color = accent
            canvas.drawArc(arcRect, -90f, sweepDeg, false, ringPaint)
        }

        // 4. Lap marker dots stamped onto outer rim
        val laps = snapshot.laps
        if (s.showLapMarkersOnRing && snapshot.mode == AppMode.STOPWATCH && laps.isNotEmpty()) {
            val maxDots = min(laps.size, 60)
            val startIdx = laps.size - maxDots
            val markerR = outerR + 5.8f * density
            for (k in startIdx until laps.size) {
                val lap = laps[k]
                val lapFrac = ((lap.splitNanos % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble())
                val a = (lapFrac * 2.0 * PI) - PI * 0.5
                val isLatest = (k == laps.lastIndex)
                dotPaint.color = if (isLatest) accent else withAlpha(primary, 0.65f)
                val dotR = (if (isLatest) 3.1f else 1.8f) * density
                canvas.drawCircle(
                    cx + cos(a).toFloat() * markerR,
                    cy + sin(a).toFloat() * markerR,
                    dotR,
                    dotPaint
                )
            }
        }

        // 5. Sharp Swiss/Braun rotating index hand
        val needleAngle = (progress * 2.0 * PI) - PI * 0.5
        val nCos = cos(needleAngle).toFloat()
        val nSin = sin(needleAngle).toFloat()

        val handOuter = outerR + 3.8f * density
        val handInner = outerR - majorLen * 1.52f
        val activeGlow = 0.58f + 0.42f * activeSpring.value

        handPaint.strokeWidth = (2.7f + pulseBoost * 1.1f) * density
        handPaint.color = withAlpha(accent, activeGlow)
        canvas.drawLine(
            cx + nCos * handInner,
            cy + nSin * handInner,
            cx + nCos * handOuter,
            cy + nSin * handOuter,
            handPaint
        )

        dotPaint.color = withAlpha(accent, activeGlow)
        canvas.drawCircle(
            cx + nCos * handOuter,
            cy + nSin * handOuter,
            (2.3f + activeSpring.value * 0.9f) * density,
            dotPaint
        )
    }

    private fun drawPrestartDigit(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        sizePx: Float,
        snapshot: ChronoSnapshot,
        accent: Int
    ) {
        val sec = ((snapshot.prestartRemainingNanos + TimeFormatter.NANOS_PER_SECOND - 1L) / TimeFormatter.NANOS_PER_SECOND)
            .toInt().coerceAtLeast(1)
        mainTextPaint.textSize = sizePx.coerceIn(40f * density, 160f * density)
        mainTextPaint.color = accent
        mainTextPaint.textAlign = Paint.Align.CENTER
        val fm = mainTextPaint.fontMetrics
        canvas.drawText(sec.toString(), cx, cy - (fm.ascent + fm.descent) * 0.5f, mainTextPaint)
        mainTextPaint.textAlign = Paint.Align.LEFT
    }

    /**
     * Zero-allocation CharArray rendering with constant-width '0' template sizing.
     */
    private fun drawTimeReadout(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        s: AppSettings,
        snapshot: ChronoSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float,
        isGiant: Boolean
    ) {
        TimeFormatter.formatInto(snapshot.displayNanos, s.precisionMode, s.hourDisplayMode, currentBuf)
        val mLen = currentBuf.mainLen
        val fLen = currentBuf.fracLen

        val baseSize = (if (isGiant) 98f else 58f) * density * s.timeScale
        mainTextPaint.textSize = baseSize
        fracTextPaint.textSize = baseSize * s.decimalScaleRatio

        for (i in 0 until mLen) {
            val ch = currentBuf.mainChars[i]
            sampleMainChars[i] = if (ch in '0'..'9') '0' else ch
        }
        for (i in 0 until fLen) {
            val ch = currentBuf.fracChars[i]
            sampleFracChars[i] = if (ch in '0'..'9') '0' else ch
        }

        val sampleW = mainTextPaint.measureText(sampleMainChars, 0, mLen) +
            if (fLen > 0) fracTextPaint.measureText(sampleFracChars, 0, fLen) else 0f
        if (sampleW > maxWidth && sampleW > 1f) {
            val shrink = maxWidth / sampleW
            mainTextPaint.textSize = baseSize * shrink
            fracTextPaint.textSize = baseSize * s.decimalScaleRatio * shrink
        }

        // Days badge only when DAYS_AND_HOURS > 0 days
        if (currentBuf.daysLen > 0) {
            hudPaint.textSize = (mainTextPaint.textSize * 0.24f).coerceAtLeast(11f * density)
            hudPaint.color = withAlpha(accent, alphaMul)
            canvas.drawText(currentBuf.daysChars, 0, currentBuf.daysLen, cx, cy - mainTextPaint.textSize * 0.56f, hudPaint)
        }

        val mainColor = if (snapshot.isOvertime) accent else primary
        val fm = mainTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f

        val actualMainW = mainTextPaint.measureText(currentBuf.mainChars, 0, mLen)
        val actualFracW = if (fLen > 0) fracTextPaint.measureText(currentBuf.fracChars, 0, fLen) else 0f
        val startX = cx - (actualMainW + actualFracW) * 0.5f

        if (s.digitRollTransition && rollProgress < 1f && rollOutLen > 0) {
            val ease = 1f - (1f - rollProgress) * (1f - rollProgress)
            val slideDist = mainTextPaint.textSize * 0.22f
            mainTextPaint.color = withAlpha(mainColor, alphaMul * (1f - ease))
            canvas.drawText(rollOutBuf, 0, rollOutLen, startX, baseline - slideDist * ease, mainTextPaint)
            mainTextPaint.color = withAlpha(mainColor, alphaMul * ease)
            canvas.drawText(currentBuf.mainChars, 0, mLen, startX, baseline + slideDist * (1f - ease), mainTextPaint)
        } else {
            mainTextPaint.color = withAlpha(mainColor, alphaMul)
            canvas.drawText(currentBuf.mainChars, 0, mLen, startX, baseline, mainTextPaint)
            if (s.digitRollTransition) {
                System.arraycopy(currentBuf.mainChars, 0, rollOutBuf, 0, mLen)
                rollOutLen = mLen
            }
        }

        if (fLen > 0) {
            fracTextPaint.color = withAlpha(mainColor, s.secondaryTextAlpha * alphaMul)
            canvas.drawText(currentBuf.fracChars, 0, fLen, startX + actualMainW, baseline, fracTextPaint)
        }
    }

    private fun drawCornerEdgePulse(canvas: Canvas, w: Float, h: Float, accent: Int, pulse: Float) {
        val pad = 4f * density
        val len = 30f * density
        cornerPaint.strokeWidth = (2.1f + pulse * 1.5f) * density
        cornerPaint.color = withAlpha(accent, pulse * 0.94f)

        canvas.drawLine(pad, pad, pad + len, pad, cornerPaint)
        canvas.drawLine(pad, pad, pad, pad + len, cornerPaint)
        canvas.drawLine(w - pad - len, pad, w - pad, pad, cornerPaint)
        canvas.drawLine(w - pad, pad, w - pad, pad + len, cornerPaint)
        canvas.drawLine(pad, h - pad, pad + len, h - pad, cornerPaint)
        canvas.drawLine(pad, h - pad - len, pad, h - pad, cornerPaint)
        canvas.drawLine(w - pad - len, h - pad, w - pad, h - pad, cornerPaint)
        canvas.drawLine(w - pad, h - pad - len, w - pad, h - pad, cornerPaint)
    }

    private fun drawPerfHud(canvas: Canvas, w: Float, h: Float, primary: Int, accent: Int) {
        hudPaint.textSize = 9.5f * density
        hudPaint.color = withAlpha(primary, 0.42f)
        val line = String.format(
            java.util.Locale.US,
            "%.0f FPS · %d μs · TOUCH %.1f ms · %.0fHz HW-SURFACE",
            measuredFps, measuredRenderMicros, measuredTouchLagMs, displayRefreshHz
        )
        canvas.drawText(line, w * 0.5f, h - 8f * density, hudPaint)
    }

    private fun updateFontsIfNeeded(s: AppSettings) {
        val key = "${s.fontChoice.name}_${s.fontWeight}_${s.letterSpacingEm}"
        if (key == cachedFontKey) return
        cachedFontKey = key

        mainTextPaint.typeface = fontManager.getTypeface(s.fontChoice, s.fontWeight, 32)
        mainTextPaint.letterSpacing = s.letterSpacingEm
        fracTextPaint.typeface = fontManager.getTypeface(s.fontChoice, (s.fontWeight - 60).coerceAtLeast(150), 24)
        fracTextPaint.letterSpacing = s.letterSpacingEm * 0.6f
        hudPaint.typeface = fontManager.getTypeface(FontChoice.JETBRAINS_MONO_VARIABLE, 500, 14)
        hudPaint.letterSpacing = 0.08f
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val inv = 1f - r
        val a = (Color.alpha(c1) * inv + Color.alpha(c2) * r).roundToInt()
        val red = (Color.red(c1) * inv + Color.red(c2) * r).roundToInt()
        val g = (Color.green(c1) * inv + Color.green(c2) * r).roundToInt()
        val b = (Color.blue(c1) * inv + Color.blue(c2) * r).roundToInt()
        return Color.argb(a, red, g, b)
    }

    companion object {
        private val COS_60 = FloatArray(60) { i ->
            cos(((i * 6.0) - 90.0) * PI / 180.0).toFloat()
        }
        private val SIN_60 = FloatArray(60) { i ->
            sin(((i * 6.0) - 90.0) * PI / 180.0).toFloat()
        }
    }
}
