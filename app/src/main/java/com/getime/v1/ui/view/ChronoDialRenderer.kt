package com.getime.v1.ui.view

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.getime.v1.engine.ChronoRenderSnapshot
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.FontManager
import com.getime.v1.model.*
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared zero-allocation 120Hz Braun / Swiss Chronometer renderer used by BOTH
 * the dedicated-thread ChronoSurfaceView (MainActivity) and ChronoDialView (Settings preview).
 *
 * Fixes HW-33..47 & HW-61..62:
 * - Zero per-frame allocations (primitive font key, reusable FontMetrics, CharArray Perf HUD & prestart,
 *   cached lap trig LUT, single formatInto per frame)
 * - Fixed digitRollTransition (captures rollOutBuf cleanly before overwrite, clips rect, aligns widths)
 * - Height + width constrained time readout (never collides with progress bar or preview ring)
 * - Constant-width '0' template centering (eliminates jitter & halves HarfBuzz measureText calls)
 * - 14dp portrait margin inset (lap dots, needle tip, recoil, pixel shift never clip)
 * - forceCircularMode + snapAnimationsToState() for SettingsDialog preview
 * - Premultiplied blendColor(), multiplicative withAlpha(), background-adaptive REST accent
 * - Corner edge pulse & Perf HUD drawn outside pixelShift translation
 */
class ChronoDialRenderer(
    density: Float,
    private val fontManager: FontManager
) {
    @Volatile
    var density: Float = density.coerceAtLeast(0.5f)
        private set

    @Volatile
    var settings: AppSettings = AppSettings()

    @Volatile
    var forceCircularMode: Boolean = false

    fun updateDensity(newDensity: Float) {
        if (newDensity.isFinite() && newDensity > 0f) {
            density = newDensity
        }
    }

    // Springs & pulses stepped at 120Hz
    private val activeSpring = SpringValue(0f, stiffness = 280f, damping = 28f)
    private val pausedDimSpring = SpringValue(1f, stiffness = 220f, damping = 26f)
    private val mechanicalKickSpring = SpringValue(1f, stiffness = 820f, damping = 24f)

    private var chronoPulse: Float = 0f

    // Optional subtle vertical roll on >= second changes (zero-alloc buffers)
    private val currentBuf = TimeCharBuffer()
    private val rollOutBuf = CharArray(28)
    private var rollOutLen = 0
    private var lastSecondKey: Long = Long.MIN_VALUE
    private var rollProgress: Float = 1f
    private var wasRollEnabled: Boolean = false

    // Format cache to avoid redundant double TimeFormatter.formatInto() per frame (HW-38)
    private var formattedNanos: Long = Long.MIN_VALUE
    private var formattedPrecision: PrecisionMode? = null
    private var formattedHourMode: HourDisplayMode? = null
    private var formattedRoundUp: Boolean = false

    // Zero-alloc measurement & formatting scratch buffers
    private val sampleMainChars = CharArray(28)
    private val sampleFracChars = CharArray(10)
    private val prestartChars = CharArray(6)
    private val perfHudChars = CharArray(96)
    private val reusableFm = Paint.FontMetrics()

    // Cached lap marker trig coordinates (recomputed only when laps list reference changes, HW-46)
    private var cachedLapsRef: List<LapRecord>? = null
    private var cachedLapCount: Int = 0
    private val cachedLapCos = FloatArray(MAX_RING_LAP_DOTS)
    private val cachedLapSin = FloatArray(MAX_RING_LAP_DOTS)
    private val cachedLapFrac = FloatArray(MAX_RING_LAP_DOTS)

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
        typeface = fontManager.mono(500)
        letterSpacing = 0.08f
    }
    private val arcRect = RectF()

    // Primitive font cache fields (zero String allocation per frame, HW-33)
    private var cachedFontChoice: FontChoice? = null
    private var cachedFontWeight: Int = -1
    private var cachedLetterSpacing: Float = Float.NaN

    // Preview helper snapshot adapter (zero-alloc)
    private val previewSnapHolder = ChronoRenderSnapshot()

    // Telemetry snapshot for optional micro Perf HUD (OFF by default)
    @Volatile var measuredFps: Float = 0f
    @Volatile var measuredRenderMicros: Long = 0L
    @Volatile var measuredTouchLagMs: Float = 0f
    @Volatile var displayRefreshHz: Float = 120f

    fun triggerChronoPulse(isMilestone: Boolean = false) {
        // HW-43: Gate milestone visual flash specifically at trigger time, not lap/finish flashes
        if (isMilestone && !settings.milestone.visualFlash) return
        chronoPulse = 1f
    }

    fun triggerMechanicalKick(strength: Float = 0.018f) {
        val safe = if (strength.isFinite()) strength.coerceIn(-0.05f, 0.05f) else 0.018f
        mechanicalKickSpring.snapTo(1f + safe)
        mechanicalKickSpring.target = 1f
    }

    /**
     * Instantly snaps springs to the target visual state (used by SettingsDialog preview, HW-61).
     */
    fun snapAnimationsToState(snapshot: ChronoSnapshot) {
        val isRunning = snapshot.state == RunState.RUNNING || snapshot.state == RunState.PRESTART
        val isPaused = snapshot.state == RunState.PAUSED
        activeSpring.snapTo(if (isRunning) 1f else 0f)
        pausedDimSpring.snapTo(if (isPaused) 0.64f else 1f)
        mechanicalKickSpring.snapTo(1f)
        chronoPulse = 0f
        rollProgress = 1f
        previewSnapHolder.copyFrom(snapshot)
        formatCurrentBufIfNeeded(previewSnapHolder, settings)
        lastSecondKey = currentBuf.mainDigitKey
        System.arraycopy(currentBuf.mainChars, 0, rollOutBuf, 0, currentBuf.mainLen)
        rollOutLen = currentBuf.mainLen
    }

    fun stepAnimations(snapshot: ChronoSnapshot, dtSeconds: Float): Boolean {
        previewSnapHolder.copyFrom(snapshot)
        return stepAnimations(previewSnapHolder, dtSeconds)
    }

    /**
     * Advances 120Hz springs & pulses. Returns true while animations or running clock need next frame.
     */
    fun stepAnimations(snapshot: ChronoRenderSnapshot, dtSeconds: Float): Boolean {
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

        // Clean HW-37 implementation: snapshot currentBuf chars into scratch BEFORE re-formatting
        if (s.digitRollTransition) {
            val prevKey = lastSecondKey
            val prevHadValidRoll = wasRollEnabled && prevKey != Long.MIN_VALUE && currentBuf.mainLen > 0
            // Copy currentBuf to sampleMainChars temporarily (max 28 bytes, zero alloc)
            val savedLen = currentBuf.mainLen
            if (prevHadValidRoll) {
                System.arraycopy(currentBuf.mainChars, 0, sampleMainChars, 0, savedLen)
            }
            formatCurrentBufIfNeeded(snapshot, s)

            if (!wasRollEnabled) {
                // Newly toggled ON: prime silently without self-ghosting
                wasRollEnabled = true
                lastSecondKey = currentBuf.mainDigitKey
                System.arraycopy(currentBuf.mainChars, 0, rollOutBuf, 0, currentBuf.mainLen)
                rollOutLen = currentBuf.mainLen
                rollProgress = 1f
            } else if (currentBuf.mainDigitKey != prevKey) {
                if (prevHadValidRoll && isRunning) {
                    System.arraycopy(sampleMainChars, 0, rollOutBuf, 0, savedLen)
                    rollOutLen = savedLen
                    rollProgress = 0f
                } else {
                    System.arraycopy(currentBuf.mainChars, 0, rollOutBuf, 0, currentBuf.mainLen)
                    rollOutLen = currentBuf.mainLen
                    rollProgress = 1f
                }
                lastSecondKey = currentBuf.mainDigitKey
            }

            if (rollProgress < 1f) {
                rollProgress = (rollProgress + dtSeconds * 8.5f).coerceAtMost(1f)
                animating = true
            }
        } else {
            wasRollEnabled = false
            formatCurrentBufIfNeeded(snapshot, s)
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
        previewSnapHolder.copyFrom(snapshot)
        draw(canvas, width, height, previewSnapHolder, pixelShiftX, pixelShiftY, clearBackground)
    }

    fun draw(
        canvas: Canvas,
        width: Int,
        height: Int,
        snapshot: ChronoRenderSnapshot,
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

        val accent = effectiveAccentColor(s, snapshot)
        val primary = s.primaryTextColor
        val alphaMul = pausedDimSpring.value
        val isLandscapeGiant = !forceCircularMode && (w > h * 1.18f || h < 230f * density)

        canvas.save()
        if (s.hudMirrorMode) {
            canvas.scale(-1f, 1f, w * 0.5f, h * 0.5f)
        }
        canvas.translate(pixelShiftX, pixelShiftY)

        if (isLandscapeGiant) {
            drawLandscapeGiant(canvas, w, h, s, snapshot, primary, accent, alphaMul)
        } else {
            drawPortraitChronograph(canvas, w, h, s, snapshot, primary, accent, alphaMul)
        }
        canvas.restore()

        // HW-47: Draw corner edge brackets & Perf HUD outside pixelShift translation so they never clip
        if (chronoPulse > 0.01f) {
            drawCornerEdgePulse(canvas, w, h, accent, chronoPulse)
        }
        if (s.showPerfHud && clearBackground) {
            drawPerfHud(canvas, w, h, primary)
        }
    }

    private fun effectiveAccentColor(s: AppSettings, snapshot: ChronoRenderSnapshot): Int {
        if (snapshot.mode == AppMode.INTERVAL && snapshot.intervalPhase == IntervalPhase.REST) {
            // HW-47: Adapt REST slate color for high contrast against light or dark backgrounds
            return if (relativeLuminance(s.backgroundColor) > 0.45) {
                0xFF37474F.toInt()
            } else {
                0xFFCFD8DC.toInt()
            }
        }
        return s.activeAccentColor
    }

    private fun drawPortraitChronograph(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: AppSettings,
        snapshot: ChronoRenderSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = h * 0.50f
        // HW-41: Fixed 14dp margin inset guarantees lap markers (+8.9dp), needle tip (+7dp), recoil & shift never clip
        val marginInset = 14f * density
        val maxDiameter = min((w - marginInset * 2f).coerceAtLeast(16f), (h - marginInset * 2f).coerceAtLeast(16f))
        val baseRadius = maxDiameter * 0.5f
        val radius = baseRadius * mechanicalKickSpring.value

        val showRing = s.showChronoRing && baseRadius > 36f * density
        if (showRing) {
            drawSwissChronoRing(canvas, cx, cy, radius, s, snapshot, primary, accent)
        }

        if (snapshot.state == RunState.PRESTART) {
            drawPrestartDigit(canvas, cx, cy, radius * 0.62f * s.timeScale, radius * 1.15f, snapshot, accent)
        } else {
            val maxTextWidth = if (showRing) radius * 1.54f else (w * 0.88f)
            val maxTextHeight = if (showRing) radius * 0.82f else (h * 0.55f)
            drawTimeReadout(canvas, cx, cy, maxTextWidth, maxTextHeight, s, snapshot, primary, accent, alphaMul, isGiant = false)
        }
    }

    private fun drawLandscapeGiant(
        canvas: Canvas,
        w: Float,
        h: Float,
        s: AppSettings,
        snapshot: ChronoRenderSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float
    ) {
        val cx = w * 0.5f
        val cy = if (s.showChronoRing) h * 0.56f else h * 0.50f
        val kickScale = mechanicalKickSpring.value

        if (s.showChronoRing) {
            val barW = (w * 0.78f * kickScale).coerceAtMost(w - 20f * density)
            val left = cx - barW * 0.5f
            val y = h * 0.16f
            tickPaint.strokeWidth = 1f * density
            for (i in 0..60) {
                val tx = left + (barW * i / 60f)
                val major = (i % 5 == 0)
                val th = if (major) 7.5f * density else 3.5f * density
                tickPaint.color = withAlpha(primary, if (major) 0.44f else 0.18f)
                canvas.drawLine(tx, y - th * 0.5f, tx, y + th * 0.5f, tickPaint)
            }

            // HW-42: Draw lap marker dots on linear chrono bar too
            val laps = snapshot.laps
            if (s.showLapMarkersOnRing && snapshot.mode == AppMode.STOPWATCH && laps.isNotEmpty()) {
                refreshLapCacheIfNeeded(laps)
                val markerY = y - 6.5f * density
                for (i in 0 until cachedLapCount) {
                    val isLatest = (i == cachedLapCount - 1)
                    dotPaint.color = if (isLatest) accent else withAlpha(primary, 0.65f)
                    val dotR = (if (isLatest) 2.8f else 1.7f) * density
                    canvas.drawCircle(left + barW * cachedLapFrac[i], markerY, dotR, dotPaint)
                }
            }

            val progress = snapshot.dialProgressFraction.coerceIn(0f, 1f)
            val px = left + barW * progress
            val showProgress = snapshot.mode != AppMode.STOPWATCH || snapshot.totalElapsedNanos > 0L || snapshot.state == RunState.PRESTART
            if (showProgress && progress > 0.0005f) {
                ringPaint.strokeWidth = (2.2f + chronoPulse * 2f) * density
                ringPaint.color = accent
                canvas.drawLine(left, y, px, y, ringPaint)
            }
            if (showProgress) {
                dotPaint.color = accent
                canvas.drawCircle(px, y, 3.2f * density, dotPaint)
            }
        }

        val availH = if (s.showChronoRing) h * 0.56f else h * 0.72f
        if (snapshot.state == RunState.PRESTART) {
            drawPrestartDigit(canvas, cx, cy, h * 0.46f * s.timeScale, availH, snapshot, accent)
        } else {
            canvas.save()
            canvas.scale(kickScale, kickScale, cx, cy)
            drawTimeReadout(canvas, cx, cy, w * 0.88f, availH, s, snapshot, primary, accent, alphaMul, isGiant = true)
            canvas.restore()
        }
    }

    private fun drawSwissChronoRing(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        s: AppSettings,
        snapshot: ChronoRenderSnapshot,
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

        // 2. 60 precision ticks via precomputed LUT (scaled cleanly for compact preview sizes)
        val ringScale = (outerR / (130f * density)).coerceIn(0.45f, 1.15f)
        val majorLen = 10.0f * density * ringScale
        val minorLen = 4.8f * density * ringScale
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

        // 3. Sweep progress arc (HW-45: skip 0-degree arc to prevent stray Cap.ROUND dot at 12 o'clock)
        val progress = snapshot.dialProgressFraction.coerceIn(0f, 1f)
        val sweepDeg = progress * 360f
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)

        if (sweepDeg > 0.15f) {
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
        }

        // 4. Lap marker dots stamped onto outer rim using cached trig LUT (HW-46)
        val laps = snapshot.laps
        if (s.showLapMarkersOnRing && snapshot.mode == AppMode.STOPWATCH && laps.isNotEmpty()) {
            refreshLapCacheIfNeeded(laps)
            val markerR = outerR + 5.8f * density
            for (i in 0 until cachedLapCount) {
                val isLatest = (i == cachedLapCount - 1)
                dotPaint.color = if (isLatest) accent else withAlpha(primary, 0.65f)
                val dotR = (if (isLatest) 3.1f else 1.8f) * density
                canvas.drawCircle(
                    cx + cachedLapCos[i] * markerR,
                    cy + cachedLapSin[i] * markerR,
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

    private fun refreshLapCacheIfNeeded(laps: List<LapRecord>) {
        if (laps === cachedLapsRef) return
        cachedLapsRef = laps
        val count = min(laps.size, MAX_RING_LAP_DOTS)
        cachedLapCount = count
        val startIdx = laps.size - count
        for (i in 0 until count) {
            val split = laps[startIdx + i].splitNanos
            val frac = ((split % TimeFormatter.NANOS_PER_MINUTE).toDouble() / TimeFormatter.NANOS_PER_MINUTE.toDouble())
            val a = (frac * 2.0 * PI) - PI * 0.5
            cachedLapFrac[i] = frac.toFloat()
            cachedLapCos[i] = cos(a).toFloat()
            cachedLapSin[i] = sin(a).toFloat()
        }
    }

    private fun drawPrestartDigit(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        sizePx: Float,
        maxHeight: Float,
        snapshot: ChronoRenderSnapshot,
        accent: Int
    ) {
        val rem = snapshot.prestartRemainingNanos.coerceAtLeast(1L)
        val sec = (((rem - 1L) / TimeFormatter.NANOS_PER_SECOND) + 1L).coerceIn(1L, 999L).toInt()
        val len = writeIntInto(prestartChars, 0, sec)
        val clampedSize = sizePx.coerceIn(28f * density, min(160f * density, maxHeight.coerceAtLeast(28f * density)))
        mainTextPaint.textSize = clampedSize
        mainTextPaint.color = accent
        mainTextPaint.textAlign = Paint.Align.CENTER
        mainTextPaint.getFontMetrics(reusableFm)
        canvas.drawText(prestartChars, 0, len, cx, cy - (reusableFm.ascent + reusableFm.descent) * 0.5f, mainTextPaint)
        mainTextPaint.textAlign = Paint.Align.LEFT
    }

    private fun formatCurrentBufIfNeeded(snapshot: ChronoRenderSnapshot, s: AppSettings) {
        val roundUp = snapshot.mode != AppMode.STOPWATCH && !snapshot.isOvertime && snapshot.state == RunState.RUNNING
        if (formattedNanos == snapshot.displayNanos &&
            formattedPrecision == s.precisionMode &&
            formattedHourMode == s.hourDisplayMode &&
            formattedRoundUp == roundUp
        ) {
            return
        }
        formattedNanos = snapshot.displayNanos
        formattedPrecision = s.precisionMode
        formattedHourMode = s.hourDisplayMode
        formattedRoundUp = roundUp
        TimeFormatter.formatInto(
            nanos = snapshot.displayNanos,
            precision = s.precisionMode,
            hourMode = s.hourDisplayMode,
            out = currentBuf,
            roundUpForCountdown = roundUp
        )
    }

    /**
     * Zero-allocation CharArray rendering with constant-width '0' template centering & height cap (HW-38, HW-39, HW-40).
     */
    private fun drawTimeReadout(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        maxWidth: Float,
        maxHeight: Float,
        s: AppSettings,
        snapshot: ChronoRenderSnapshot,
        primary: Int,
        accent: Int,
        alphaMul: Float,
        isGiant: Boolean
    ) {
        formatCurrentBufIfNeeded(snapshot, s)
        val mLen = currentBuf.mainLen
        val fLen = currentBuf.fracLen

        val rawBase = (if (isGiant) 98f else 58f) * density * s.timeScale
        // HW-39: Constrain by maxHeight as well as maxWidth so preview & compact landscape never collide
        val heightCap = (maxHeight * 0.92f).coerceAtLeast(16f * density)
        val baseSize = min(rawBase, heightCap)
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

        var templateMainW = mainTextPaint.measureText(sampleMainChars, 0, mLen)
        var templateFracW = if (fLen > 0) fracTextPaint.measureText(sampleFracChars, 0, fLen) else 0f
        val sampleW = templateMainW + templateFracW
        if (sampleW > maxWidth && sampleW > 1f) {
            val shrink = maxWidth / sampleW
            mainTextPaint.textSize = baseSize * shrink
            fracTextPaint.textSize = baseSize * s.decimalScaleRatio * shrink
            templateMainW *= shrink
            templateFracW *= shrink
        }

        // Days badge only when DAYS_AND_HOURS > 0 days
        if (currentBuf.daysLen > 0) {
            hudPaint.textSize = (mainTextPaint.textSize * 0.24f).coerceAtLeast(10f * density)
            hudPaint.color = withAlpha(accent, alphaMul)
            canvas.drawText(currentBuf.daysChars, 0, currentBuf.daysLen, cx, cy - mainTextPaint.textSize * 0.58f, hudPaint)
        }

        val mainColor = if (snapshot.isOvertime) accent else primary
        mainTextPaint.getFontMetrics(reusableFm)
        val baseline = cy - (reusableFm.ascent + reusableFm.descent) * 0.5f

        // HW-40: Center using constant-width '0' template (zero horizontal jitter + half HarfBuzz measureText calls)
        val startX = cx - (templateMainW + templateFracW) * 0.5f

        if (s.digitRollTransition && rollProgress < 1f && rollOutLen > 0) {
            val ease = 1f - (1f - rollProgress) * (1f - rollProgress)
            val slideDist = mainTextPaint.textSize * 0.24f
            // HW-37: Clip roll band cleanly and align old digits even across width jumps (59:59 -> 01:00:00)
            val clipTop = baseline + reusableFm.ascent - 2f * density
            val clipBot = baseline + reusableFm.descent + 2f * density
            canvas.save()
            canvas.clipRect(cx - maxWidth * 0.6f, clipTop, cx + maxWidth * 0.6f, clipBot)
            val outX = if (rollOutLen == mLen) {
                startX
            } else {
                val outW = mainTextPaint.measureText(rollOutBuf, 0, rollOutLen)
                cx - (outW + templateFracW) * 0.5f
            }
            mainTextPaint.color = withAlpha(mainColor, alphaMul * (1f - ease))
            canvas.drawText(rollOutBuf, 0, rollOutLen, outX, baseline - slideDist * ease, mainTextPaint)
            mainTextPaint.color = withAlpha(mainColor, alphaMul * ease)
            canvas.drawText(currentBuf.mainChars, 0, mLen, startX, baseline + slideDist * (1f - ease), mainTextPaint)
            canvas.restore()
        } else {
            mainTextPaint.color = withAlpha(mainColor, alphaMul)
            canvas.drawText(currentBuf.mainChars, 0, mLen, startX, baseline, mainTextPaint)
        }

        if (fLen > 0) {
            fracTextPaint.color = withAlpha(mainColor, s.secondaryTextAlpha * alphaMul)
            canvas.drawText(currentBuf.fracChars, 0, fLen, startX + templateMainW, baseline, fracTextPaint)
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

    /**
     * Zero-allocation CharArray Perf HUD formatting (HW-35).
     */
    private fun drawPerfHud(canvas: Canvas, w: Float, h: Float, primary: Int) {
        hudPaint.textSize = 9.5f * density
        hudPaint.color = withAlpha(primary, 0.42f)

        val buf = perfHudChars
        var p = 0
        val fpsInt = if (measuredFps.isFinite()) measuredFps.roundToInt().coerceIn(0, 999) else 0
        p = writeIntInto(buf, p, fpsInt)
        p = writeAsciiInto(buf, p, " FPS · ")
        val usInt = measuredRenderMicros.coerceIn(0L, 999_999L).toInt()
        p = writeIntInto(buf, p, usInt)
        p = writeAsciiInto(buf, p, " μs · TOUCH ")
        val lagTenths = if (measuredTouchLagMs.isFinite()) (measuredTouchLagMs * 10f).roundToInt().coerceIn(0, 9999) else 0
        p = writeIntInto(buf, p, lagTenths / 10)
        buf[p++] = '.'
        buf[p++] = ('0'.code + (lagTenths % 10)).toChar()
        p = writeAsciiInto(buf, p, " ms · ")
        val hzInt = if (displayRefreshHz.isFinite()) displayRefreshHz.roundToInt().coerceIn(1, 999) else 60
        p = writeIntInto(buf, p, hzInt)
        p = writeAsciiInto(buf, p, "Hz HW")

        canvas.drawText(buf, 0, p, w * 0.5f, h - 8f * density, hudPaint)
    }

    private fun writeIntInto(buf: CharArray, startPos: Int, value: Int): Int {
        var v = value.coerceAtLeast(0)
        var len = 0
        var tmp = v
        do {
            len++
            tmp /= 10
        } while (tmp > 0)
        if (startPos + len > buf.size) return startPos
        for (i in (len - 1) downTo 0) {
            buf[startPos + i] = ('0'.code + (v % 10)).toChar()
            v /= 10
        }
        return startPos + len
    }

    private fun writeAsciiInto(buf: CharArray, startPos: Int, s: String): Int {
        var p = startPos
        for (i in 0 until s.length) {
            if (p >= buf.size) break
            buf[p++] = s[i]
        }
        return p
    }

    private fun updateFontsIfNeeded(s: AppSettings) {
        if (s.fontChoice == cachedFontChoice &&
            s.fontWeight == cachedFontWeight &&
            s.letterSpacingEm == cachedLetterSpacing
        ) {
            return
        }
        cachedFontChoice = s.fontChoice
        cachedFontWeight = s.fontWeight
        cachedLetterSpacing = s.letterSpacingEm

        mainTextPaint.typeface = fontManager.getTypeface(s.fontChoice, s.fontWeight, 32)
        mainTextPaint.letterSpacing = s.letterSpacingEm
        // HW-44: Never let fracWeight exceed main fontWeight when user selects light weights (< 210)
        val fracWeight = (s.fontWeight - 60).coerceIn(100, s.fontWeight)
        fracTextPaint.typeface = fontManager.getTypeface(s.fontChoice, fracWeight, 24)
        fracTextPaint.letterSpacing = s.letterSpacingEm * 0.6f
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val baseA = Color.alpha(color)
        val a = (baseA * alphaFraction.coerceIn(0f, 1f)).roundToInt().coerceIn(0, 255)
        return (a shl 24) or (color and 0x00FFFFFF)
    }

    /**
     * Premultiplied-alpha color interpolation (HW-46: avoids muddy mid-tones when blending translucent colors).
     */
    private fun blendColor(c1: Int, c2: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val inv = 1f - r
        val a1 = Color.alpha(c1) / 255f
        val a2 = Color.alpha(c2) / 255f
        val outA = a1 * inv + a2 * r
        if (outA <= 0.001f) return 0
        val outR = (Color.red(c1) * a1 * inv + Color.red(c2) * a2 * r) / outA
        val outG = (Color.green(c1) * a1 * inv + Color.green(c2) * a2 * r) / outA
        val outB = (Color.blue(c1) * a1 * inv + Color.blue(c2) * a2 * r) / outA
        return Color.argb(
            (outA * 255f).roundToInt().coerceIn(0, 255),
            outR.roundToInt().coerceIn(0, 255),
            outG.roundToInt().coerceIn(0, 255),
            outB.roundToInt().coerceIn(0, 255)
        )
    }

    private fun relativeLuminance(color: Int): Double {
        fun lin(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * lin(Color.red(color)) + 0.7152 * lin(Color.green(color)) + 0.0722 * lin(Color.blue(color))
    }

    companion object {
        private const val MAX_RING_LAP_DOTS = 60

        private val COS_60 = FloatArray(60) { i ->
            cos(((i * 6.0) - 90.0) * PI / 180.0).toFloat()
        }
        private val SIN_60 = FloatArray(60) { i ->
            sin(((i * 6.0) - 90.0) * PI / 180.0).toFloat()
        }
    }
}
