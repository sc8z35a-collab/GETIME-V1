package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Ultra-lightweight 16.7M-color HSV picker (2D Saturation/Value plane + Hue bar)
 * built purely on Android Canvas.
 */
class ColorPickerView(context: Context) : View(context) {

    var onColorChanged: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val hsv = floatArrayOf(20f, 1f, 1f)

    private val svRect = RectF()
    private val hueRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private var dragMode = 0 // 1 = SV, 2 = Hue

    fun setColor(color: Int) {
        Color.colorToHSV(color, hsv)
        invalidate()
    }

    fun getColor(): Int = Color.HSVToColor(hsv)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = resolveSize((184 * density).roundToInt(), heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val hueBarH = 26f * density
        val gap = 12f * density
        svRect.set(0f, 0f, w, (h - hueBarH - gap).coerceAtLeast(40f * density))
        hueRect.set(0f, svRect.bottom + gap, w, h)

        val corner = 8f * density

        // SV base hue gradient (horizontal white -> pure hue)
        val pureHue = Color.HSVToColor(floatArrayOf(hsv[0], 1f, 1f))
        paint.shader = LinearGradient(svRect.left, 0f, svRect.right, 0f, Color.WHITE, pureHue, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(svRect, corner, corner, paint)

        // SV vertical black overlay (transparent -> black)
        paint.shader = LinearGradient(0f, svRect.top, 0f, svRect.bottom, 0x00000000, Color.BLACK, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(svRect, corner, corner, paint)

        // Hue spectrum bar
        val hueColors = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED
        )
        paint.shader = LinearGradient(hueRect.left, 0f, hueRect.right, 0f, hueColors, null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(hueRect, hueBarH * 0.5f, hueBarH * 0.5f, paint)
        paint.shader = null

        // SV cursor
        val sx = svRect.left + hsv[1] * svRect.width()
        val sy = svRect.top + (1f - hsv[2]) * svRect.height()
        ringPaint.color = Color.BLACK
        canvas.drawCircle(sx, sy, 8.5f * density, ringPaint)
        ringPaint.color = Color.WHITE
        canvas.drawCircle(sx, sy, 6.8f * density, ringPaint)

        // Hue cursor
        val hx = hueRect.left + (hsv[0] / 360f) * hueRect.width()
        val hy = hueRect.centerY()
        ringPaint.color = Color.BLACK
        canvas.drawCircle(hx, hy, 9.5f * density, ringPaint)
        ringPaint.color = Color.WHITE
        canvas.drawCircle(hx, hy, 7.8f * density, ringPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                dragMode = if (event.y >= hueRect.top - 6f * density) 2 else 1
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateFromTouch(x: Float, y: Float) {
        if (dragMode == 1 && svRect.width() > 0f && svRect.height() > 0f) {
            hsv[1] = ((x - svRect.left) / svRect.width()).coerceIn(0f, 1f)
            hsv[2] = (1f - (y - svRect.top) / svRect.height()).coerceIn(0f, 1f)
        } else if (dragMode == 2 && hueRect.width() > 0f) {
            hsv[0] = (((x - hueRect.left) / hueRect.width()).coerceIn(0f, 1f) * 360f).coerceIn(0f, 359.9f)
        }
        invalidate()
        onColorChanged?.invoke(Color.HSVToColor(hsv))
    }
}
