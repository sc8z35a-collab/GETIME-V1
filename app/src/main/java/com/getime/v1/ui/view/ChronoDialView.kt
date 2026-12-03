package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Custom 120Hz Canvas Swiss / Braun Chronometer Dial + Tabular Variable-Font Time Readout.
 * - 60 precision Swiss ticks (5s major ticks + micro numeral indices 15/30/45/60)
 * - 120Hz continuous sweeping accent hand + subtle sweep trail + lap marker dots on the ring
 * - Auto-adapts to giant landscape studio typography & small split-screen windows
 * - Supports optional subtle vertical digit roll (Q35-A), HUD mirror mode (Q12-A),
 *   150ms Chrono-Pulse milestone/phase flash on ring & screen corners (Q39-A),
 *   and AMOLED pixel shift.
 */
class ChronoDialView(
    context: Context,
    private val fontManager: FontManager
) : View(context) {

    private val density = resources.displayMetrics.density

    private var settings: AppSettings = AppSettings()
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

    private var shiftX: Float = 0f
    private var shiftY: Float = 0f

    // Pulse animation state (milestone / lap / finish)
    private var chronoPulse: Float = 0f
    private var pulseBannerText: String = ""
    private var pulseBannerAlpha: Float = 0f

    // Smooth springs for state distinction (Q33-C)
    private val activeSpring = SpringValue(0f, stiffness = 260f, damping = 28f)
    private val pausedDimSpring = SpringValue(1f, stiffness = 200f, damping = 26f)

    // Optional subtle vertical roll on >= seconds change (Q35-A)
    private var prevMainText: String = ""
    private var rollProgress: Float = 1f
    private var rollingOutText: String = ""

    // Reusable Paint & RectF objects (zero allocations per 120Hz frame)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.SQUARE }

    private val mainTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val fracTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }
    private val indexTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.CENTER
    }

    private val arcRect = RectF()
    private var cachedFontKey: String = ""

    fun setSettings(newSettings: AppSettings) {
        settings = newSettings
        updateFontsIfNeeded()
        invalidate()
    }

    fun updateState(
        newSnapshot: ChronoSnapshot,
        pixelShiftX: Float = 0f,
        pixelShiftY: Float = 0f,
        dtSeconds: Float = 1f / 120f
    ): Boolean {
        val oldMain = if (settings.digitRollTransition) {
            TimeFormatter.format(snapshot.displayNanos, PrecisionMode.SECONDS, settings.hourDisplayMode).mainPart
        } else ""

        snapshot = newSnapshot
        shiftX = pixelShiftX
        shiftY = pixelShiftY

        val isRunning = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
        val isPaused = snapshot.state == RunState.PAUSED
        activeSpring.target = if (isRunning) 1f else 0f
        pausedDimSpring.target = if (isPaused) 0.68f else 1f

        var animating = activeSpring.step(dtSeconds) or pausedDimSpring.step(dtSeconds)

        if (chronoPulse > 0f) {
            chronoPulse = (chronoPulse - dtSeconds * 4.5f).coerceAtLeast(0f)
            animating = true
        }
        if (pulseBannerAlpha > 0f) {
            pulseBannerAlpha = (pulseBannerAlpha - dtSeconds * 0.9f).coerceAtLeast(0f)
            animating = true
        }

        if (settings.digitRollTransition) {
            val newMain = TimeFormatter.format(snapshot.displayNanos, PrecisionMode.SECONDS, settings.hourDisplayMode).mainPart
            if (oldMain.isNotEmpty() && newMain != oldMain && isRunning) {
                rollingOutText = oldMain
                prevMainText = newMain
                rollProgress = 0f
            }
            if (rollProgress < 1f) {
                rollProgress = (rollProgress + dtSeconds * 8.5f).coerceAtMost(1f)
                animating = true
            }
        } else {
            rollProgress = 1f
        }

        invalidate()
        return animating || isRunning
    }

    fun triggerChronoPulse(label: String = "") {
        chronoPulse = 1f
        if (label.isNotEmpty()) {
            pulseBannerText = label
            pulseBannerAlpha = 1f
        }
        invalidate()
    }

    private fun updateFontsIfNeeded() {
        val key = "${settings.fontChoice.name}_${settings.fontWeight}_${settings.letterSpacingEm}"
        if (key == cachedFontKey) return
        cachedFontKey = key

        val mainTf = fontManager.getTypeface(settings.fontChoice, settings.fontWeight, 32)
        val fracWeight = (settings.fontWeight - 60).coerceAtLeast(150)
        val fracTf = fontManager.getTypeface(settings.fontChoice, fracWeight, 24)
        val labelTf = fontManager.getTypeface(FontChoice.JETBRAINS_MONO_VARIABLE, 500, 14)

        mainTextPaint.typeface = mainTf
        mainTextPaint.letterSpacing = settings.letterSpacingEm
        fracTextPaint.typeface = fracTf
        fracTextPaint.letterSpacing = settings.letterSpacingEm * 0.6f
        labelTextPaint.typeface = labelTf
        labelTextPaint.letterSpacing = 0.14f
        indexTextPaint.typeface = labelTf
    }

    override fun onDraw(canvas: Canvas) {
        updateFontsIfNeeded()
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.save()
        if (settings.hudMirrorMode) {
            canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        }
        canvas.translate(shiftX, shiftY)

        val accent = effectiveAccentColor()
        val primary = settings.primaryTextColor
        val isLandscapeGiant = w > h * 1.18f || h < 260f * density

        // Smooth spring dim while PAUSED (settles cleanly to 0 FPS for ultra-low power)
        val textAlphaMul = pausedDimSpring.value

        if (isLandscapeGiant) {
            drawLandscapeGiantLayout(canvas, w, h, primary, accent, textAlphaMul)
        } else {
            drawPortraitChronographLayout(canvas, w, h, primary, accent, textAlphaMul)
        }

        // Q39-A: Corner edge Chrono-Pulse flash (150ms crisp accent edge flash)
        if (chronoPulse > 0.01f && settings.milestone.visualFlash) {
            drawCornerEdgePulse(canvas, w, h, accent, chronoPulse)
        }

        canvas.restore()
    }

    private fun effectiveAccentColor(): Int {
        if (snapshot.mode == AppMode.INTERVAL && snapshot.intervalPhase == IntervalPhase.REST) {
            return 0xFFCFD8DC.toInt() // Cool silver-white for REST phase
        }
        return settings.activeAccentColor
    }

    private fun drawPortraitChronographLayout(
        canvas: Canvas,
        w: Float,
        h: Float,
        primary: Int,
        accent: Int,
        textAlphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = h * 0.50f
        val maxDiameter = min(w * 0.88f, h * 0.86f)
        val radius = maxDiameter * 0.5f

        if (settings.showChronoRing && radius > 72f * density) {
            drawSwissChronoRing(canvas, cx, cy, radius, primary, accent)
        }

        // Status dot + mode/state micro header above time
        val statusY = if (settings.showChronoRing && radius > 72f * density) {
            cy - radius * 0.40f
        } else {
            cy - 76f * density
        }
        drawStatusHeader(canvas, cx, statusY, primary, accent)

        // Prestart giant countdown overlay OR normal time readout
        if (snapshot.state == RunState.PRESTART) {
            val sec = ((snapshot.prestartRemainingNanos + TimeFormatter.NANOS_PER_SECOND - 1L) / TimeFormatter.NANOS_PER_SECOND)
                .toInt().coerceAtLeast(1)
            mainTextPaint.textSize = (radius * 0.62f * settings.timeScale).coerceIn(40f * density, 140f * density)
            mainTextPaint.color = accent
            mainTextPaint.textAlign = Paint.Align.CENTER
            val fm = mainTextPaint.fontMetrics
            canvas.drawText(sec.toString(), cx, cy - (fm.ascent + fm.descent) * 0.5f, mainTextPaint)
            mainTextPaint.textAlign = Paint.Align.LEFT
        } else {
            val maxTextWidth = if (settings.showChronoRing && radius > 72f * density) {
                radius * 1.56f
            } else {
                w * 0.90f
            }
            drawTimeReadout(canvas, cx, cy, maxTextWidth, primary, accent, textAlphaMul, isGiant = false)
        }

        // Subline info: Current Lap / Downtime / Pulse banner
        val subY = if (settings.showChronoRing && radius > 72f * density) {
            cy + radius * 0.36f
        } else {
            cy + 66f * density
        }
        drawSublines(canvas, cx, subY, primary, accent)
    }

    private fun drawLandscapeGiantLayout(
        canvas: Canvas,
        w: Float,
        h: Float,
        primary: Int,
        accent: Int,
        textAlphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = h * 0.50f

        // Ultra-minimal horizontal Swiss tick progress bar at top of giant landscape display
        if (settings.showChronoRing) {
            val barW = w * 0.78f
            val left = cx - barW * 0.5f
            val y = h * 0.14f
            tickPaint.strokeWidth = 1f * density
            for (i in 0..60) {
                val tx = left + (barW * i / 60f)
                val major = (i % 5 == 0)
                val th = if (major) 7f * density else 3.5f * density
                tickPaint.color = withAlpha(primary, if (major) 0.42f else 0.18f)
                canvas.drawLine(tx, y - th * 0.5f, tx, y + th * 0.5f, tickPaint)
            }
            val px = left + barW * snapshot.dialProgressFraction.coerceIn(0f, 1f)
            ringPaint.strokeWidth = (2.2f + chronoPulse * 2f) * density
            ringPaint.color = accent
            canvas.drawLine(left, y, px, y, ringPaint)
            dotPaint.color = accent
            canvas.drawCircle(px, y, 3.2f * density, dotPaint)
        }

        drawStatusHeader(canvas, cx, h * 0.25f, primary, accent)

        if (snapshot.state == RunState.PRESTART) {
            val sec = ((snapshot.prestartRemainingNanos + TimeFormatter.NANOS_PER_SECOND - 1L) / TimeFormatter.NANOS_PER_SECOND)
                .toInt().coerceAtLeast(1)
            mainTextPaint.textSize = (h * 0.46f * settings.timeScale).coerceIn(44f * density, 180f * density)
            mainTextPaint.color = accent
            mainTextPaint.textAlign = Paint.Align.CENTER
            val fm = mainTextPaint.fontMetrics
            canvas.drawText(sec.toString(), cx, cy - (fm.ascent + fm.descent) * 0.5f, mainTextPaint)
            mainTextPaint.textAlign = Paint.Align.LEFT
        } else {
            drawTimeReadout(canvas, cx, cy + 4f * density, w * 0.88f, primary, accent, textAlphaMul, isGiant = true)
        }

        drawSublines(canvas, cx, h * 0.80f, primary, accent)
    }

    /**
     * Q31-A: Swiss 60-second precision tick dial + sharp Braun accent hand + lap marker dots.
     */
    private fun drawSwissChronoRing(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        primary: Int,
        accent: Int
    ) {
        val outerR = radius
        val pulseBoost = chronoPulse

        // 1. Hairline base circle
        ringPaint.strokeWidth = (0.9f + pulseBoost * 1.8f) * density
        ringPaint.color = if (pulseBoost > 0.02f) {
            blendColor(withAlpha(primary, 0.14f), accent, pulseBoost * 0.85f)
        } else {
            withAlpha(primary, 0.12f)
        }
        canvas.drawCircle(cx, cy, outerR, ringPaint)

        // 2. 60 Swiss precision ticks (5s major, 15s cardinal bold)
        val majorLen = 9.5f * density
        val minorLen = 4.8f * density
        for (i in 0 until 60) {
            val angleRad = ((i * 6.0) - 90.0) * PI / 180.0
            val cosA = cos(angleRad).toFloat()
            val sinA = sin(angleRad).toFloat()
            val isCardinal = (i % 15 == 0)
            val isMajor = (i % 5 == 0)

            val len = when {
                isCardinal -> majorLen * 1.18f
                isMajor -> majorLen
                else -> minorLen
            }
            tickPaint.strokeWidth = when {
                isCardinal -> 1.6f * density
                isMajor -> 1.25f * density
                else -> 0.85f * density
            }
            val alpha = when {
                isCardinal -> 0.78f
                isMajor -> 0.44f
                else -> 0.20f
            }
            tickPaint.color = if (pulseBoost > 0.05f && isMajor) {
                blendColor(withAlpha(primary, alpha), accent, pulseBoost * 0.75f)
            } else {
                withAlpha(primary, alpha)
            }

            val r1 = outerR - 1.5f * density
            val r2 = r1 - len
            canvas.drawLine(cx + cosA * r1, cy + sinA * r1, cx + cosA * r2, cy + sinA * r2, tickPaint)
        }

        // 3. Subtle Swiss numeral indices (60, 15, 30, 45)
        val numR = outerR - majorLen - 11.5f * density
        indexTextPaint.textSize = 9.5f * density
        indexTextPaint.color = withAlpha(primary, 0.34f)
        val fm = indexTextPaint.fontMetrics
        val vOff = -(fm.ascent + fm.descent) * 0.5f
        canvas.drawText("60", cx, cy - numR + vOff, indexTextPaint)
        canvas.drawText("15", cx + numR, cy + vOff, indexTextPaint)
        canvas.drawText("30", cx, cy + numR + vOff, indexTextPaint)
        canvas.drawText("45", cx - numR, cy + vOff, indexTextPaint)

        // 4. Progress sweep arc
        val progress = snapshot.dialProgressFraction.coerceIn(0f, 1f)
        val sweepDeg = progress * 360f
        val arcR = outerR
        arcRect.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR)

        if (snapshot.mode == AppMode.STOPWATCH && snapshot.state != RunState.PRESTART) {
            // Crisp trailing glow arc (last 28 degrees) behind the 120Hz needle for fluid motion read
            if (snapshot.totalElapsedNanos > 0L) {
                ringPaint.strokeWidth = (2.0f + pulseBoost * 2.2f) * density
                ringPaint.color = withAlpha(accent, 0.28f + activeSpring.value * 0.32f)
                canvas.drawArc(arcRect, -90f, sweepDeg, false, ringPaint)
            }
        } else {
            // Timer / Interval / Prestart: remaining arc in sharp accent
            ringPaint.strokeWidth = (2.4f + pulseBoost * 2.2f) * density
            ringPaint.color = accent
            canvas.drawArc(arcRect, -90f, sweepDeg, false, ringPaint)
        }

        // 5. Lap marker dots stamped onto outer rim (Q31-A)
        if (settings.showLapMarkersOnRing && snapshot.mode == AppMode.STOPWATCH && snapshot.laps.isNotEmpty()) {
            val maxDots = min(snapshot.laps.size, 60)
            val startIdx = snapshot.laps.size - maxDots
            for (k in startIdx until snapshot.laps.size) {
                val lap = snapshot.laps[k]
                val lapFrac = ((lap.splitNanos % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble())
                val a = (lapFrac * 2.0 * PI) - PI * 0.5
                val isLatest = (k == snapshot.laps.lastIndex)
                dotPaint.color = if (isLatest) accent else withAlpha(primary, 0.65f)
                val dotR = (if (isLatest) 3.0f else 1.8f) * density
                val markerR = outerR + 5.5f * density
                canvas.drawCircle(
                    cx + cos(a).toFloat() * markerR,
                    cy + sin(a).toFloat() * markerR,
                    dotR,
                    dotPaint
                )
            }
        }

        // 6. Sharp Swiss/Braun rotating index hand on the perimeter (120Hz continuous sweep)
        val needleAngle = (progress * 2.0 * PI) - PI * 0.5
        val nCos = cos(needleAngle).toFloat()
        val nSin = sin(needleAngle).toFloat()

        val handOuter = outerR + 3.5f * density
        val handInner = outerR - majorLen * 1.45f
        val activeGlow = 0.55f + 0.45f * activeSpring.value

        handPaint.strokeWidth = (2.6f + pulseBoost * 1.0f) * density
        handPaint.color = withAlpha(accent, activeGlow)
        canvas.drawLine(
            cx + nCos * handInner,
            cy + nSin * handInner,
            cx + nCos * handOuter,
            cy + nSin * handOuter,
            handPaint
        )

        // Precision tip jewel dot
        dotPaint.color = withAlpha(accent, activeGlow)
        canvas.drawCircle(
            cx + nCos * handOuter,
            cy + nSin * handOuter,
            (2.2f + activeSpring.value * 0.9f) * density,
            dotPaint
        )
    }

    private fun drawStatusHeader(canvas: Canvas, cx: Float, y: Float, primary: Int, accent: Int) {
        val label = when {
            snapshot.state == RunState.PRESTART -> "READY"
            snapshot.mode == AppMode.INTERVAL -> {
                val setStr = if (snapshot.intervalTotalSets > 0) "${snapshot.intervalCurrentSet}/${snapshot.intervalTotalSets}" else "#${snapshot.intervalCurrentSet}"
                "${snapshot.intervalPhase.label} · SET $setStr"
            }
            snapshot.mode == AppMode.TIMER && snapshot.isOvertime -> "OVERTIME"
            snapshot.mode == AppMode.TIMER -> when (snapshot.state) {
                RunState.RUNNING -> "TIMER"
                RunState.PAUSED -> "PAUSED"
                RunState.FINISHED -> "TIME UP"
                else -> "TIMER"
            }
            else -> when (snapshot.state) {
                RunState.RUNNING -> "RUNNING"
                RunState.PAUSED -> "PAUSED"
                else -> "CHRONO"
            }
        }

        labelTextPaint.textSize = 10.5f * density
        val textW = labelTextPaint.measureText(label)
        val dotGap = 7f * density
        val dotR = 3.0f * density
        val totalW = dotR * 2f + dotGap + textW
        val startX = cx - totalW * 0.5f

        dotPaint.color = when (snapshot.state) {
            RunState.RUNNING, RunState.PRESTART -> accent
            RunState.PAUSED -> withAlpha(primary, 0.55f)
            RunState.FINISHED -> accent
            RunState.IDLE -> withAlpha(primary, 0.25f)
        }
        val fm = labelTextPaint.fontMetrics
        val dotY = y + (fm.ascent + fm.descent) * 0.5f
        canvas.drawCircle(startX + dotR, dotY, dotR, dotPaint)

        labelTextPaint.color = when (snapshot.state) {
            RunState.RUNNING, RunState.PRESTART, RunState.FINISHED -> withAlpha(primary, 0.85f)
            RunState.PAUSED -> withAlpha(primary, 0.55f)
            RunState.IDLE -> withAlpha(primary, 0.40f)
        }
        labelTextPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(label, startX + dotR * 2f + dotGap, y, labelTextPaint)
        labelTextPaint.textAlign = Paint.Align.CENTER
    }

    private fun drawTimeReadout(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        primary: Int,
        accent: Int,
        alphaMul: Float,
        isGiant: Boolean
    ) {
        val formatted = TimeFormatter.format(snapshot.displayNanos, settings.precisionMode, settings.hourDisplayMode)
        val mainStr = formatted.sign + formatted.mainPart
        val fracStr = formatted.fracPart

        val baseSize = (if (isGiant) 96f else 56f) * density * settings.timeScale
        mainTextPaint.textSize = baseSize
        fracTextPaint.textSize = baseSize * settings.decimalScaleRatio

        // Measure using template widest digits so size never jitters even when digits change
        val sampleMain = mainStr.replace(Regex("[0-9]"), "0")
        val sampleFrac = fracStr.replace(Regex("[0-9]"), "0")
        var totalW = mainTextPaint.measureText(sampleMain) + fracTextPaint.measureText(sampleFrac)
        if (totalW > maxWidth && totalW > 1f) {
            val shrink = maxWidth / totalW
            mainTextPaint.textSize = baseSize * shrink
            fracTextPaint.textSize = baseSize * settings.decimalScaleRatio * shrink
            totalW = maxWidth
        }

        // Days badge above main digits if DAYS_AND_HOURS > 0
        if (formatted.daysPart.isNotEmpty()) {
            labelTextPaint.textSize = (mainTextPaint.textSize * 0.24f).coerceAtLeast(11f * density)
            labelTextPaint.color = withAlpha(accent, alphaMul)
            canvas.drawText(formatted.daysPart.uppercase(), cx, cy - mainTextPaint.textSize * 0.55f, labelTextPaint)
        }

        val mainColor = if (snapshot.isOvertime) accent else primary
        val fm = mainTextPaint.fontMetrics
        val baseline = cy - (fm.ascent + fm.descent) * 0.5f

        val actualMainW = mainTextPaint.measureText(mainStr)
        val actualFracW = fracTextPaint.measureText(fracStr)
        val startX = cx - (actualMainW + actualFracW) * 0.5f

        if (settings.digitRollTransition && rollProgress < 1f && rollingOutText.isNotEmpty()) {
            val ease = 1f - (1f - rollProgress) * (1f - rollProgress)
            val slideDist = mainTextPaint.textSize * 0.22f
            // Outgoing subtle slide up
            mainTextPaint.color = withAlpha(mainColor, alphaMul * (1f - ease))
            canvas.drawText(rollingOutText, startX, baseline - slideDist * ease, mainTextPaint)
            // Incoming subtle slide from below
            mainTextPaint.color = withAlpha(mainColor, alphaMul * ease)
            canvas.drawText(mainStr, startX, baseline + slideDist * (1f - ease), mainTextPaint)
        } else {
            mainTextPaint.color = withAlpha(mainColor, alphaMul)
            canvas.drawText(mainStr, startX, baseline, mainTextPaint)
        }

        if (fracStr.isNotEmpty()) {
            fracTextPaint.color = withAlpha(mainColor, settings.secondaryTextAlpha * alphaMul)
            canvas.drawText(fracStr, startX + actualMainW, baseline, fracTextPaint)
        }
    }

    private fun drawSublines(canvas: Canvas, cx: Float, y: Float, primary: Int, accent: Int) {
        if (pulseBannerAlpha > 0.02f && pulseBannerText.isNotEmpty()) {
            labelTextPaint.textSize = 12f * density
            labelTextPaint.color = withAlpha(accent, pulseBannerAlpha)
            canvas.drawText(pulseBannerText, cx, y, labelTextPaint)
            return
        }

        val parts = mutableListOf<String>()
        if (settings.showCurrentLapSubline && snapshot.mode == AppMode.STOPWATCH && snapshot.laps.isNotEmpty()) {
            val lapPrec = if (settings.precisionMode == PrecisionMode.SECONDS) PrecisionMode.SECONDS else PrecisionMode.HUNDREDTHS
            parts.add("LAP ${snapshot.laps.size + 1}  ${TimeFormatter.formatCompact(snapshot.currentLapNanos, lapPrec)}")
        }
        if (settings.showDowntimeSubline && snapshot.downtimeNanos > 0L) {
            parts.add("PAUSE ${TimeFormatter.formatCompact(snapshot.downtimeNanos, PrecisionMode.TENTHS)}")
        }
        if (snapshot.mode == AppMode.STOPWATCH && snapshot.state == RunState.IDLE && settings.startOffsetSeconds > 0L) {
            parts.add("OFFSET +${settings.startOffsetSeconds}s")
        }
        if (snapshot.mode == AppMode.STOPWATCH && snapshot.state == RunState.IDLE && settings.prestartSeconds > 0) {
            parts.add("PRE ${settings.prestartSeconds}s")
        }

        if (parts.isNotEmpty()) {
            labelTextPaint.textSize = 11.5f * density
            labelTextPaint.color = withAlpha(primary, 0.48f)
            canvas.drawText(parts.joinToString("   ·   "), cx, y, labelTextPaint)
        }
    }

    private fun drawCornerEdgePulse(canvas: Canvas, w: Float, h: Float, accent: Int, pulse: Float) {
        val pad = 4f * density
        val len = 28f * density
        cornerPaint.strokeWidth = (2.0f + pulse * 1.4f) * density
        cornerPaint.color = withAlpha(accent, pulse * 0.92f)

        // Top-left
        canvas.drawLine(pad, pad, pad + len, pad, cornerPaint)
        canvas.drawLine(pad, pad, pad, pad + len, cornerPaint)
        // Top-right
        canvas.drawLine(w - pad - len, pad, w - pad, pad, cornerPaint)
        canvas.drawLine(w - pad, pad, w - pad, pad + len, cornerPaint)
        // Bottom-left
        canvas.drawLine(pad, h - pad, pad + len, h - pad, cornerPaint)
        canvas.drawLine(pad, h - pad - len, pad, h - pad, cornerPaint)
        // Bottom-right
        canvas.drawLine(w - pad - len, h - pad, w - pad, h - pad, cornerPaint)
        canvas.drawLine(w - pad, h - pad - len, w - pad, h - pad, cornerPaint)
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
}
