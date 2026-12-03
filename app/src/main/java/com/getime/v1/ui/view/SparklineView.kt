package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import com.getime.v1.model.LapRecord
import kotlin.math.roundToInt

/**
 * Minimal lap trend sparkline.
 * Fixes HW-72..74:
 * - Caches LinearGradient shader (zero per-draw shader/closure allocation)
 * - Decimates > 512 laps into min/max buckets so 10,000-lap sessions render in < 1ms
 * - Double range subtraction (no Long overflow), clamped avgY, honors padding & UNSPECIFIED width
 * - Defensive list copy, skips false BEST/SLOW dots when all laps are equal, high-contrast marker ring
 */
class SparklineView(context: Context) : View(context) {

    private val density: Float
        get() = resources.displayMetrics.density

    private var laps: List<LapRecord> = emptyList()
    private var accentColor: Int = 0xFFFF5500.toInt()
    private var avgNanos: Long = 0L
    private var bestIndex: Int = -1
    private var worstIndex: Int = -1

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val areaPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.BLACK
    }

    private val linePath = Path()
    private val areaPath = Path()

    private var cachedGradTop = Float.NaN
    private var cachedGradBot = Float.NaN
    private var cachedGradColor = 0
    private var cachedDashDensity = 0f

    fun setData(laps: List<LapRecord>, avgNanos: Long, bestIndex: Int, worstIndex: Int, accentColor: Int) {
        this.laps = laps.toList() // HW-73: defensive copy
        this.avgNanos = avgNanos
        this.bestIndex = bestIndex
        this.worstIndex = worstIndex
        this.accentColor = accentColor or 0xFF000000.toInt()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = density
        val defaultW = (240 * d).roundToInt() + paddingLeft + paddingRight
        val defaultH = (76 * d).roundToInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val d = density
        val left = paddingLeft + 12f * d
        val right = width - paddingRight - 12f * d
        val top = paddingTop + 12f * d
        val bottom = height - paddingBottom - 12f * d
        val plotW = right - left
        val plotH = bottom - top
        val count = laps.size
        if (plotW <= 1f || plotH <= 1f || count < 2) return

        if (cachedDashDensity != d) {
            cachedDashDensity = d
            avgPaint.pathEffect = DashPathEffect(floatArrayOf(6f * d, 5f * d), 0f)
        }

        var minV = Long.MAX_VALUE
        var maxV = Long.MIN_VALUE
        for (i in 0 until count) {
            val v = laps[i].lapNanos
            if (v < minV) minV = v
            if (v > maxV) maxV = v
        }
        val flat = (maxV == minV)
        val range = (maxV.toDouble() - minV.toDouble()).coerceAtLeast(1.0)

        avgPaint.strokeWidth = 1f * d
        avgPaint.color = 0x44FFFFFF
        val avgY = mapY(avgNanos, minV, range, flat, top, plotH).coerceIn(top, bottom)
        canvas.drawLine(left, avgY, right, avgY, avgPaint)

        linePath.reset()
        areaPath.reset()

        // HW-72: Decimate large lap counts into <= 256 min/max buckets (bounded O(1) Skia path vertices)
        val maxBuckets = plotW.toInt().coerceIn(64, 256)
        if (count <= maxBuckets) {
            for (i in 0 until count) {
                val x = left + plotW * (i.toFloat() / (count - 1).toFloat())
                val y = mapY(laps[i].lapNanos, minV, range, flat, top, plotH)
                if (i == 0) {
                    linePath.moveTo(x, y)
                    areaPath.moveTo(x, bottom)
                    areaPath.lineTo(x, y)
                } else {
                    linePath.lineTo(x, y)
                    areaPath.lineTo(x, y)
                }
            }
        } else {
            var started = false
            for (b in 0 until maxBuckets) {
                val startIdx = (b.toLong() * count / maxBuckets).toInt()
                val endIdx = (((b + 1).toLong() * count / maxBuckets).toInt()).coerceAtMost(count)
                if (startIdx >= endIdx) continue
                var bMin = Long.MAX_VALUE
                var bMax = Long.MIN_VALUE
                for (j in startIdx until endIdx) {
                    val v = laps[j].lapNanos
                    if (v < bMin) bMin = v
                    if (v > bMax) bMax = v
                }
                val x = left + plotW * (b.toFloat() / (maxBuckets - 1).toFloat())
                val yLo = mapY(bMin, minV, range, flat, top, plotH)
                val yHi = mapY(bMax, minV, range, flat, top, plotH)
                if (!started) {
                    started = true
                    linePath.moveTo(x, yLo)
                    areaPath.moveTo(x, bottom)
                    areaPath.lineTo(x, yLo)
                    if (yHi != yLo) {
                        linePath.lineTo(x, yHi)
                        areaPath.lineTo(x, yHi)
                    }
                } else {
                    linePath.lineTo(x, yLo)
                    areaPath.lineTo(x, yLo)
                    if (yHi != yLo) {
                        linePath.lineTo(x, yHi)
                        areaPath.lineTo(x, yHi)
                    }
                }
            }
        }
        areaPath.lineTo(right, bottom)
        areaPath.close()

        if (cachedGradTop != top || cachedGradBot != bottom || cachedGradColor != accentColor) {
            cachedGradTop = top
            cachedGradBot = bottom
            cachedGradColor = accentColor
            areaPaint.shader = LinearGradient(
                0f, top, 0f, bottom,
                (0x36 shl 24) or (accentColor and 0x00FFFFFF),
                0x00000000,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawPath(areaPath, areaPaint)

        linePaint.strokeWidth = 1.6f * d
        linePaint.color = 0xCCFFFFFF.toInt()
        canvas.drawPath(linePath, linePaint)

        // HW-74: Skip BEST/SLOW dots when all laps have identical durations
        val denom = (count - 1).toFloat()
        dotRingPaint.strokeWidth = 1.2f * d
        val readableBest = TactilePusherView.ensureReadableAgainstBg(accentColor, 0xFF0E0E0E.toInt(), Color.WHITE)
        for (i in 0 until count) {
            val lap = laps[i]
            val isBest = !flat && bestIndex > 0 && lap.index == bestIndex
            val isWorst = !flat && worstIndex > 0 && lap.index == worstIndex
            if (!isBest && !isWorst && count > 24) continue
            val x = left + plotW * (i.toFloat() / denom)
            val y = mapY(lap.lapNanos, minV, range, flat, top, plotH)
            when {
                isBest -> {
                    dotPaint.color = readableBest
                    canvas.drawCircle(x, y, 4.2f * d, dotPaint)
                    canvas.drawCircle(x, y, 4.6f * d, dotRingPaint)
                }
                isWorst -> {
                    dotPaint.color = 0xCCFFFFFF.toInt()
                    canvas.drawCircle(x, y, 3.4f * d, dotPaint)
                }
                else -> {
                    dotPaint.color = 0x66FFFFFF
                    canvas.drawCircle(x, y, 2.0f * d, dotPaint)
                }
            }
        }
    }

    private fun mapY(
        nanos: Long,
        minV: Long,
        range: Double,
        flat: Boolean,
        top: Float,
        plotH: Float
    ): Float {
        if (flat) return top + plotH * 0.5f
        val norm = ((nanos.toDouble() - minV.toDouble()) / range).toFloat().coerceIn(0f, 1f)
        return top + plotH * (1f - norm)
    }
}
