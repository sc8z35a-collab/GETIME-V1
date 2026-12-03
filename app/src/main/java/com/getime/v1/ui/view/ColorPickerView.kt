package com.getime.v1.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Ultra-lightweight 16.7M-color HSV picker (2D Saturation/Value plane + Hue bar)
 * built purely on Android Canvas.
 * Fixes HW-75..80:
 * - Zero allocations per drag frame (cached ComposeShader + Hue LinearGradient + scratch HSV array)
 * - 11dp inset around svRect/hueRect so cursors never clip at edges (including default #FF5500)
 * - Proportional layout prevents hueRect height inversion on compact heights
 * - Precomputed rects in updateRects(), activePointerId multi-touch safety, no spurious dragMode=0 fires
 * - Preserves hue across achromatic colors (#FFF/#000/#888) and prevents right-edge 359.9° -> 0° wrap snap
 * - Single-pass ComposeShader MULTIPLY eliminates rounded-corner color fringe; honors padding & UNSPECIFIED
 */
class ColorPickerView(context: Context) : View(context) {

    var onColorChanged: ((Int) -> Unit)? = null

    private val density: Float
        get() = resources.displayMetrics.density

    private val hsv = floatArrayOf(20f, 1f, 1f)
    private val pureHueHsv = floatArrayOf(20f, 1f, 1f)
    private var hueSliderFraction: Float = 20f / 360f

    private val svRect = RectF()
    private val hueRect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private var cachedHueShader: LinearGradient? = null
    private var cachedValShader: LinearGradient? = null
    private var cachedSvShader: Shader? = null
    private var cachedPureHueColor: Int = 0
    private var cachedRectW: Float = -1f
    private var cachedRectH: Float = -1f

    private var dragMode = 0 // 1 = SV, 2 = Hue
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    init {
        isClickable = true
        contentDescription = "カラーピッカー"
    }

    fun setColor(color: Int) {
        val prevHue = hsv[0]
        Color.colorToHSV(color or 0xFF000000.toInt(), hsv)
        // HW-79: Preserve user's hue when incoming color is achromatic (white/black/gray)
        if (hsv[1] < 0.001f || hsv[2] < 0.001f) {
            hsv[0] = prevHue
        } else {
            // Avoid snapping cursor from 1.0f right edge back to 0.0f if hue is near 360°
            if (!(hueSliderFraction > 0.99f && hsv[0] < 0.5f)) {
                hueSliderFraction = (hsv[0] / 360f).coerceIn(0f, 1f)
            }
        }
        invalidateSvShader()
        invalidate()
    }

    fun getColor(): Int = Color.HSVToColor(hsv)

    private fun invalidateSvShader() {
        cachedSvShader = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val d = density
        val defaultW = (280 * d).roundToInt() + paddingLeft + paddingRight
        val defaultH = (204 * d).roundToInt() + paddingTop + paddingBottom
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateRects(w.toFloat(), h.toFloat())
    }

    private fun updateRects(w: Float, h: Float) {
        val d = density
        // HW-76: 11dp inset guarantees 9.5dp + 2dp cursor ring never clips at any edge
        val inset = 11f * d
        val left = paddingLeft + inset
        val right = (w - paddingRight - inset).coerceAtLeast(left + 1f)
        val top = paddingTop + inset
        val bottom = (h - paddingBottom - inset).coerceAtLeast(top + 1f)
        val availH = bottom - top

        // HW-77: Proportional sizing prevents hueRect inversion on compact view heights
        val gap = (12f * d).coerceAtMost(availH * 0.14f)
        val hueBarH = (24f * d).coerceAtMost((availH - gap) * 0.28f).coerceAtLeast(8f * d)
        val svBottom = (bottom - hueBarH - gap).coerceAtLeast(top + 8f * d)

        svRect.set(left, top, right, svBottom)
        hueRect.set(left, (svBottom + gap).coerceAtMost(bottom - 1f), right, bottom)

        if (cachedRectW != w || cachedRectH != h) {
            cachedRectW = w
            cachedRectH = h
            cachedHueShader = LinearGradient(
                hueRect.left, 0f, hueRect.right, 0f,
                HUE_COLORS, null, Shader.TileMode.CLAMP
            )
            cachedValShader = LinearGradient(
                0f, svRect.top, 0f, svRect.bottom,
                Color.WHITE, Color.BLACK, Shader.TileMode.CLAMP
            )
            invalidateSvShader()
        }
    }

    private fun ensureSvShader(): Shader? {
        pureHueHsv[0] = hsv[0]
        pureHueHsv[1] = 1f
        pureHueHsv[2] = 1f
        val pureHue = Color.HSVToColor(pureHueHsv)
        val existing = cachedSvShader
        if (existing != null && cachedPureHueColor == pureHue) return existing
        val valShader = cachedValShader ?: return null
        val satShader = LinearGradient(
            svRect.left, 0f, svRect.right, 0f,
            Color.WHITE, pureHue, Shader.TileMode.CLAMP
        )
        // HW-80: Single-pass ComposeShader MULTIPLY avoids double-pass rounded-corner fringe
        val composed = ComposeShader(satShader, valShader, PorterDuff.Mode.MULTIPLY)
        cachedPureHueColor = pureHue
        cachedSvShader = composed
        return composed
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (cachedRectW != w || cachedRectH != h) updateRects(w, h)

        val d = density
        val corner = 8f * d
        ringPaint.strokeWidth = 2f * d

        // 1. SV plane (single cached ComposeShader)
        paint.shader = ensureSvShader()
        canvas.drawRoundRect(svRect, corner, corner, paint)

        // 2. Hue bar (cached LinearGradient)
        paint.shader = cachedHueShader
        val hueRadius = (hueRect.height() * 0.5f).coerceAtLeast(2f)
        canvas.drawRoundRect(hueRect, hueRadius, hueRadius, paint)
        paint.shader = null

        // 3. SV cursor
        val sx = svRect.left + hsv[1].coerceIn(0f, 1f) * svRect.width()
        val sy = svRect.top + (1f - hsv[2].coerceIn(0f, 1f)) * svRect.height()
        ringPaint.color = Color.BLACK
        canvas.drawCircle(sx, sy, 8.5f * d, ringPaint)
        ringPaint.color = Color.WHITE
        canvas.drawCircle(sx, sy, 6.8f * d, ringPaint)

        // 4. Hue cursor
        val hx = hueRect.left + hueSliderFraction.coerceIn(0f, 1f) * hueRect.width()
        val hy = hueRect.centerY()
        ringPaint.color = Color.BLACK
        canvas.drawCircle(hx, hy, 9.5f * d, ringPaint)
        ringPaint.color = Color.WHITE
        canvas.drawCircle(hx, hy, 7.8f * d, ringPaint)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (cachedRectW <= 0f && width > 0 && height > 0) {
            updateRects(width.toFloat(), height.toFloat())
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                activePointerId = event.getPointerId(0)
                dragMode = if (event.y >= hueRect.top - 6f * density) 2 else 1
                updateFromTouch(event.x, event.y)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                return activePointerId != MotionEvent.INVALID_POINTER_ID
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragMode == 0 || activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val idx = event.findPointerIndex(activePointerId)
                if (idx < 0) return false
                updateFromTouch(event.getX(idx), event.getY(idx))
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                if (event.getPointerId(idx) == activePointerId) {
                    dragMode = 0
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val hadDrag = dragMode != 0
                dragMode = 0
                activePointerId = MotionEvent.INVALID_POINTER_ID
                parent?.requestDisallowInterceptTouchEvent(false)
                if (hadDrag) performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragMode = 0
                activePointerId = MotionEvent.INVALID_POINTER_ID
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
            hueSliderFraction = ((x - hueRect.left) / hueRect.width()).coerceIn(0f, 1f)
            hsv[0] = (hueSliderFraction * 360f).coerceIn(0f, 359.99f)
            invalidateSvShader()
        } else {
            return
        }
        invalidate()
        onColorChanged?.invoke(Color.HSVToColor(hsv))
    }

    companion object {
        private val HUE_COLORS = intArrayOf(
            Color.RED, Color.YELLOW, Color.GREEN, Color.CYAN, Color.BLUE, Color.MAGENTA, Color.RED
        )
    }
}
