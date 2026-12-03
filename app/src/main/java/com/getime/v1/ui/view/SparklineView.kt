package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import com.getime.v1.model.LapRecord
import kotlin.math.roundToInt

/**
 * Minimal high-precision lap trend sparkline with average dashed baseline,
 * best-lap accent node, and worst-lap subtle node.
 */
class SparklineView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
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
    private val avgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePath = Path()
    private val areaPath = Path()

    fun setData(laps: List<LapRecord>, avgNanos: Long, bestIndex: Int, worstIndex: Int, accentColor: Int) {
        this.laps = laps
        this.avgNanos = avgNanos
        this.bestIndex = bestIndex
        this.worstIndex = worstIndex
        this.accentColor = accentColor
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize((78 * density).roundToInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f || laps.size < 2) return

        val padH = 12f * density
        val padV = 12f * density
        val plotW = (w - padH * 2f).coerceAtLeast(1f)
        val plotH = (h - padV * 2f).coerceAtLeast(1f)

        var minV = Long.MAX_VALUE
        var maxV = Long.MIN_VALUE
        for (l in laps) {
            if (l.lapNanos < minV) minV = l.lapNanos
            if (l.lapNanos > maxV) maxV = l.lapNanos
        }
        val range = (maxV - minV).coerceAtLeast(1L).toDouble()

        // Note: Lower lap time is faster -> plot faster higher or natural? Natural (higher value = higher Y) is intuitive
        fun yFor(nanos: Long): Float {
            val norm = ((nanos - minV).toDouble() / range).toFloat()
            return padV + plotH * (1f - norm)
        }

        // Average baseline
        avgPaint.strokeWidth = 1f * density
        avgPaint.color = 0x44FFFFFF
        val avgY = yFor(avgNanos)
        canvas.drawLine(padH, avgY, w - padH, avgY, avgPaint)

        // Build polyline & subtle area fill
        linePath.reset()
        areaPath.reset()
        val count = laps.size
        for (i in 0 until count) {
            val x = padH + plotW * (i.toFloat() / (count - 1).toFloat())
            val y = yFor(laps[i].lapNanos)
            if (i == 0) {
                linePath.moveTo(x, y)
                areaPath.moveTo(x, h - padV)
                areaPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                areaPath.lineTo(x, y)
            }
        }
        areaPath.lineTo(padH + plotW, h - padV)
        areaPath.close()

        areaPaint.shader = LinearGradient(
            0f, padV, 0f, h - padV,
            (0x36 shl 24) or (accentColor and 0x00FFFFFF),
            0x00000000,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(areaPath, areaPaint)

        linePaint.strokeWidth = 1.6f * density
        linePaint.color = 0xCCFFFFFF.toInt()
        canvas.drawPath(linePath, linePaint)

        // Highlight best (fastest = accent) & worst (slowest = dim ring)
        for (i in 0 until count) {
            val lap = laps[i]
            val x = padH + plotW * (i.toFloat() / (count - 1).toFloat())
            val y = yFor(lap.lapNanos)
            when (lap.index) {
                bestIndex -> {
                    dotPaint.color = accentColor
                    canvas.drawCircle(x, y, 4.2f * density, dotPaint)
                }
                worstIndex -> {
                    dotPaint.color = 0xAAFFFFFF.toInt()
                    canvas.drawCircle(x, y, 3.4f * density, dotPaint)
                }
                else -> if (count <= 24) {
                    dotPaint.color = 0x66FFFFFF
                    canvas.drawCircle(x, y, 2.0f * density, dotPaint)
                }
            }
        }
    }
}
