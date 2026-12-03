package com.getime.v1.system

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.getime.v1.GetimeApp
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure-black translucent minimal pill floating stopwatch overlay.
 * Fixes:
 * - BUG-08: Always dispatches ChronoListener callbacks onto mainHandler (zero CalledFromWrongThreadException).
 * - BUG-09: Clamps drag coordinates safely inside visible screen bounds & uses cancellable Choreographer snap.
 * - BUG-10: Explicit START_NOT_STICKY & guarded WindowManager.addView() against revoked overlay permission.
 */
class FloatingOverlayService : Service(), ChronoListener {

    private lateinit var wm: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillView: FloatingPillCanvasView
    private lateinit var controlsBar: LinearLayout
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val choreographer = Choreographer.getInstance()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var frameLoopActive = false
    private var flashPulse = 0f
    private var controlsVisible = false

    // Cancellable edge snap state (BUG-09 fix)
    private var snapActive = false
    private var snapStartX = 0
    private var snapTargetX = 0
    private var snapProgress = 1f

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopActive) return
            val app = GetimeApp.get(this@FloatingOverlayService)
            val snap = app.engine.tick()
            if (flashPulse > 0f) {
                flashPulse = (flashPulse - 0.06f).coerceAtLeast(0f)
            }
            if (snapActive && ::rootContainer.isInitialized && rootContainer.isAttachedToWindow) {
                snapProgress = (snapProgress + 0.10f).coerceAtMost(1f)
                val ease = 1f - (1f - snapProgress) * (1f - snapProgress) * (1f - snapProgress)
                layoutParams.x = (snapStartX + (snapTargetX - snapStartX) * ease).roundToInt()
                try {
                    wm.updateViewLayout(rootContainer, layoutParams)
                } catch (_: Throwable) {
                }
                if (snapProgress >= 1f) snapActive = false
            }

            pillView.updateSnapshot(snap, flashPulse)

            if (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART || flashPulse > 0f || snapActive) {
                choreographer.postFrameCallback(this)
            } else {
                frameLoopActive = false
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // BUG-10 fix: never auto-restart as zombie if OS kills service or permission is revoked
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            isRunning = false
            stopSelf()
            return
        }
        wm = getSystemService(WindowManager::class.java)
        val app = GetimeApp.get(this)

        val density = resources.displayMetrics.density
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        pillView = FloatingPillCanvasView(this, app)
        controlsBar = buildMiniControlsBar(app, density).apply {
            visibility = View.GONE
        }

        rootContainer.addView(pillView)
        rootContainer.addView(controlsBar)

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * density).roundToInt()
            y = (120 * density).roundToInt()
        }

        attachPillTouchHandlers(app, density)
        try {
            wm.addView(rootContainer, layoutParams)
            isRunning = true
        } catch (_: Throwable) {
            isRunning = false
            stopSelf()
            return
        }
        app.engine.addListener(this)
        pillView.updateSnapshot(app.engine.snapshot(), 0f)
        ensureFrameLoop()
    }

    override fun onDestroy() {
        frameLoopActive = false
        snapActive = false
        choreographer.removeFrameCallback(frameCallback)
        mainHandler.removeCallbacksAndMessages(null)
        try {
            GetimeApp.get(this).engine.removeListener(this)
        } catch (_: Throwable) {
        }
        if (::rootContainer.isInitialized && rootContainer.isAttachedToWindow) {
            try {
                wm.removeView(rootContainer)
            } catch (_: Throwable) {
            }
        }
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        // BUG-08 fix: always marshal onto main thread
        mainHandler.post {
            if (!isRunning || !::pillView.isInitialized) return@post
            pillView.updateSnapshot(snapshot, flashPulse)
            ensureFrameLoop()
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        if (event == ChronoEvent.LAP || event == ChronoEvent.MILESTONE || event == ChronoEvent.PHASE_CHANGE || event == ChronoEvent.FINISHED) {
            mainHandler.post {
                if (!isRunning) return@post
                flashPulse = 1f
                ensureFrameLoop()
            }
        }
    }

    private fun ensureFrameLoop() {
        val snap = GetimeApp.get(this).engine.snapshot()
        if (!frameLoopActive && (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART || flashPulse > 0f || snapActive)) {
            frameLoopActive = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun attachPillTouchHandlers(app: GetimeApp, density: Float) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var longPressed = false
        var lastTapMs = 0L
        var pendingSingleTap: Runnable? = null

        val longPressRunnable = Runnable {
            longPressed = true
            controlsVisible = !controlsVisible
            controlsBar.visibility = if (controlsVisible) View.VISIBLE else View.GONE
            app.hapticEngine.playUiTick(app.settingsStore.current)
        }

        val dragThreshold = 8f * density

        pillView.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapActive = false // BUG-09 fix: cancel any active edge snap immediately on touch
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    isDragging = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 420L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!isDragging && (abs(dx) > dragThreshold || abs(dy) > dragThreshold)) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        val metrics = resources.displayMetrics
                        val viewW = rootContainer.width.coerceAtLeast((120 * density).roundToInt())
                        val viewH = rootContainer.height.coerceAtLeast((44 * density).roundToInt())
                        val minY = (36 * density).roundToInt()
                        val maxY = (metrics.heightPixels - viewH - (48 * density).roundToInt()).coerceAtLeast(minY)
                        val maxX = (metrics.widthPixels - viewW).coerceAtLeast(0)
                        layoutParams.x = (initialX + dx).roundToInt().coerceIn(0, maxX)
                        layoutParams.y = (initialY + dy).roundToInt().coerceIn(minY, maxY)
                        try {
                            wm.updateViewLayout(rootContainer, layoutParams)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        startSnapToEdge(density)
                    } else if (!longPressed && ev.actionMasked == MotionEvent.ACTION_UP) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastTapMs < 240L) {
                            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                            pendingSingleTap = null
                            lastTapMs = 0L
                            app.engine.recordLap()
                            flashPulse = 1f
                            ensureFrameLoop()
                        } else {
                            lastTapMs = now
                            val single = Runnable {
                                app.engine.toggleStartPause()
                                ensureFrameLoop()
                            }
                            pendingSingleTap = single
                            mainHandler.postDelayed(single, 240L)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun startSnapToEdge(density: Float) {
        val screenW = resources.displayMetrics.widthPixels
        val margin = (10 * density).roundToInt()
        val viewW = rootContainer.width.coerceAtLeast((130 * density).roundToInt())
        val center = layoutParams.x + viewW / 2
        snapStartX = layoutParams.x
        snapTargetX = if (center < screenW / 2) margin else (screenW - viewW - margin).coerceAtLeast(margin)
        snapProgress = 0f
        snapActive = true
        ensureFrameLoop()
    }

    private fun buildMiniControlsBar(app: GetimeApp, density: Float): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val padH = (6 * density).roundToInt()
            val padV = (4 * density).roundToInt()
            setPadding(padH, padV, padH, padV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xEB0A0A0A.toInt())
                cornerRadius = 16 * density
                setStroke((1 * density).roundToInt(), 0x44FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * density).roundToInt() }
        }

        fun makeChip(label: String, color: Int = 0xFFFFFFFF.toInt(), onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                textSize = 11f
                setTextColor(color)
                typeface = app.fontManager.mono(550)
                val pH = (8 * density).roundToInt()
                val pV = (4 * density).roundToInt()
                setPadding(pH, pV, pH, pV)
                setOnClickListener {
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                    onClick()
                }
            }
        }

        bar.addView(makeChip("S-") {
            app.settingsStore.update { it.copy(floatingPillScale = (it.floatingPillScale - 0.1f).coerceIn(0.75f, 1.45f)) }
            pillView.requestLayout()
            pillView.invalidate()
        })
        bar.addView(makeChip("S+") {
            app.settingsStore.update { it.copy(floatingPillScale = (it.floatingPillScale + 0.1f).coerceIn(0.75f, 1.45f)) }
            pillView.requestLayout()
            pillView.invalidate()
        })
        bar.addView(makeChip("α") {
            app.settingsStore.update {
                val next = if (it.floatingPillAlpha > 0.85f) 0.60f else if (it.floatingPillAlpha > 0.55f) 0.38f else 0.92f
                it.copy(floatingPillAlpha = next)
            }
            pillView.invalidate()
        })
        bar.addView(makeChip("開く") {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        })
        bar.addView(makeChip("✕", 0xFFFF5500.toInt()) {
            stopSelf()
        })

        return bar
    }

    private class FloatingPillCanvasView(
        context: Context,
        private val app: GetimeApp
    ) : View(context) {

        private val density = resources.displayMetrics.density
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
        private val rect = RectF()
        private var snap: ChronoSnapshot = app.engine.snapshot()
        private var flash = 0f

        fun updateSnapshot(s: ChronoSnapshot, flashAmt: Float) {
            snap = s
            flash = flashAmt
            invalidate()
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val scale = app.settingsStore.current.floatingPillScale
            val w = (156 * density * scale).roundToInt()
            val h = (42 * density * scale).roundToInt()
            setMeasuredDimension(w, h)
        }

        override fun onDraw(canvas: Canvas) {
            val settings = app.settingsStore.current
            val scale = settings.floatingPillScale
            val w = width.toFloat()
            val h = height.toFloat()
            val stroke = 1f * density
            rect.set(stroke, stroke, w - stroke, h - stroke)

            val alphaInt = (settings.floatingPillAlpha * 255f).roundToInt().coerceIn(80, 250)
            bgPaint.color = (alphaInt shl 24) or 0x000000
            canvas.drawRoundRect(rect, h / 2f, h / 2f, bgPaint)

            val accent = settings.activeAccentColor
            borderPaint.strokeWidth = stroke * (1f + flash * 0.9f)
            borderPaint.color = if (flash > 0.05f) {
                val a = (80 + flash * 175).roundToInt().coerceIn(0, 255)
                (a shl 24) or (accent and 0x00FFFFFF)
            } else {
                0x3DFFFFFF
            }
            canvas.drawRoundRect(rect, h / 2f, h / 2f, borderPaint)

            val dotR = 3.5f * density * scale
            val dotX = 16f * density * scale
            val dotY = h / 2f
            dotPaint.color = when (snap.state) {
                RunState.RUNNING, RunState.PRESTART -> accent
                RunState.PAUSED -> 0x99FFFFFF.toInt()
                else -> 0x44FFFFFF
            }
            canvas.drawCircle(dotX, dotY, dotR, dotPaint)

            textPaint.typeface = app.fontManager.getTypeface(settings.fontChoice, 500, 18)
            textPaint.textSize = 15.5f * density * scale
            textPaint.color = if (snap.state == RunState.PAUSED) 0xB3FFFFFF.toInt() else 0xFFFFFFFF.toInt()
            val prec = if (settings.precisionMode == PrecisionMode.SECONDS) PrecisionMode.SECONDS else PrecisionMode.HUNDREDTHS
            val text = TimeFormatter.formatCompact(snap.displayNanos, prec)
            val fm = textPaint.fontMetrics
            val baseline = h / 2f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(text, dotX + 11f * density * scale, baseline, textPaint)
        }
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
