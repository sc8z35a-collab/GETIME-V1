package com.getime.v1.system

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.PowerCadencePolicy
import com.getime.v1.model.AppMode
import com.getime.v1.model.AppSettings
import com.getime.v1.model.FontChoice
import com.getime.v1.model.IntervalPhase
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeCharBuffer
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import com.getime.v1.ui.view.TactilePusherView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Ultra-low-power pure-black translucent minimal pill floating stopwatch overlay (v2.3.0).
 * - Suspends rendering completely (0 wakeups) while screen is OFF (ACTION_SCREEN_OFF / ACTION_SCREEN_ON)
 * - Uses event-driven Handler.postAtTime() (1Hz SECONDS / 10Hz TENTHS / 20Hz ms / 10Hz Battery Saver)
 *   instead of continuous 120Hz Choreographer VSYNC wakeups; reserves Choreographer strictly for brief
 *   flashPulse / edge-snap animations (~250ms)
 * - Eliminates duplicate formatCombinedIntoChars() per frame inside FloatingPillCanvasView.onDraw()
 */
class FloatingOverlayService : Service(), ChronoListener {

    private lateinit var wm: WindowManager
    private lateinit var rootContainer: LinearLayout
    private lateinit var pillView: FloatingPillCanvasView
    private lateinit var controlsBar: LinearLayout
    private lateinit var layoutParams: WindowManager.LayoutParams

    private val choreographer = Choreographer.getInstance()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isViewAdded = false
    private var foregroundStarted = false
    private var frameLoopActive = false
    private var lastFrameNanos = 0L
    private var flashPulse = 0f
    private var controlsVisible = false
    private var controlsAbove = false
    private var isScreenInteractive = true
    private var isBatterySaver = false
    private var powerReceiverRegistered = false

    // Time-based edge snap state (refresh-rate-independent, OS-54)
    private var snapActive = false
    private var snapStartX = 0
    private var snapTargetX = 0
    private var snapProgress = 1f

    private val screenAndPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    stopOverlayLoop()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenInteractive = true
                    if (isViewAdded && ::pillView.isInitialized) {
                        val app = GetimeApp.get(this@FloatingOverlayService)
                        pillView.updateSnapshot(app.engine.snapshot(), flashPulse)
                        ensureFrameLoop()
                    }
                }
                PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                    isBatterySaver = try {
                        getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
                    } catch (_: Exception) {
                        false
                    }
                }
            }
        }
    }

    private val settingsListener: (AppSettings) -> Unit = { _ ->
        mainHandler.post {
            if (!isRunning || !::pillView.isInitialized) return@post
            pillView.invalidateSizeAndRedraw()
            reclampWindowBounds(snapToEdgeAfter = false)
            ensureFrameLoop()
        }
    }

    private val lowPowerTickRunnable = Runnable {
        if (!frameLoopActive || !isViewAdded || !isScreenInteractive) return@Runnable
        stepOverlayFrame(SystemClock.uptimeNanos())
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopActive || !isViewAdded || !isScreenInteractive) return
            stepOverlayFrame(frameTimeNanos)
        }
    }

    private fun stepOverlayFrame(frameTimeNanos: Long) {
        val dt = if (lastFrameNanos == 0L) 1f / 60f
        else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastFrameNanos = frameTimeNanos

        val app = GetimeApp.get(this)
        val snap = if (app.isActivityInForeground) app.engine.snapshot() else app.engine.tick()
        val settings = app.settingsStore.current

        if (flashPulse > 0f) {
            flashPulse = (flashPulse - dt * 3.8f).coerceAtLeast(0f)
        }
        if (snapActive && ::rootContainer.isInitialized && isViewAdded) {
            snapProgress = (snapProgress + dt * 5.2f).coerceAtMost(1f)
            val ease = 1f - (1f - snapProgress) * (1f - snapProgress) * (1f - snapProgress)
            layoutParams.x = (snapStartX + (snapTargetX - snapStartX) * ease).roundToInt()
            safeUpdateViewLayout()
            if (snapProgress >= 1f) {
                snapActive = false
                persistNormalizedPosition(app)
            }
        }

        pillView.updateSnapshot(snap, flashPulse)

        val animating = flashPulse > 0f || snapActive
        val targetFps = PowerCadencePolicy.targetOverlayFps(
            state = snap.state,
            precision = settings.precisionMode,
            hasActiveAnimations = animating,
            isBatterySaver = isBatterySaver
        )

        if (targetFps <= 0f || !isScreenInteractive) {
            stopOverlayLoop()
            return
        }

        if (animating) {
            mainHandler.removeCallbacks(lowPowerTickRunnable)
            choreographer.postFrameCallback(frameCallback)
        } else {
            choreographer.removeFrameCallback(frameCallback)
            val e1 = SystemClock.elapsedRealtimeNanos()
            val nowUptimeMs = SystemClock.uptimeMillis()
            val e2 = SystemClock.elapsedRealtimeNanos()
            val nowMidNs = e1 + ((e2 - e1) ushr 1)
            val delayMs = PowerCadencePolicy.computeLowPowerDelayMs(
                targetFps = targetFps,
                mode = snap.mode,
                displayNanos = snap.displayNanos,
                isOvertime = snap.isOvertime,
                nowElapsedNanos = nowMidNs,
                nextDeadlineElapsedNanos = app.engine.nextDeadlineElapsedNanos(nowMidNs)
            )
            mainHandler.removeCallbacks(lowPowerTickRunnable)
            mainHandler.postAtTime(lowPowerTickRunnable, nowUptimeMs + delayMs)
        }
    }

    private fun stopOverlayLoop() {
        frameLoopActive = false
        lastFrameNanos = 0L
        choreographer.removeFrameCallback(frameCallback)
        mainHandler.removeCallbacks(lowPowerTickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // OS-50: Fulfill specialUse FGS contract so Android 16/17 & HyperOS 3 never kill active overlay
        ensureForeground()
        if (!Settings.canDrawOverlays(this) || !isViewAdded) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf(startId)
    }

    override fun onCreate() {
        super.onCreate()
        ensureForeground()
        val pm = getSystemService(PowerManager::class.java)
        isScreenInteractive = try { pm?.isInteractive != false } catch (_: Exception) { true }
        isBatterySaver = try { pm?.isPowerSaveMode == true } catch (_: Exception) { false }

        val app = GetimeApp.get(this)
        if (!Settings.canDrawOverlays(this)) {
            isRunning = false
            app.notifyOverlayRunningChanged(false)
            stopSelf()
            return
        }
        wm = getSystemService(WindowManager::class.java)

        rootContainer = object : LinearLayout(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                // OS-56d: Collapse controlsBar when user taps anywhere outside the overlay
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && controlsVisible) {
                    setControlsBarVisible(false)
                    return true
                }
                return super.onTouchEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        pillView = FloatingPillCanvasView(this, app)
        controlsBar = buildMiniControlsBar(app).apply {
            visibility = View.GONE
        }

        rootContainer.addView(pillView)
        rootContainer.addView(controlsBar)

        val safeRect = computeSafeDisplayRect()
        val settings = app.settingsStore.current
        val d = resources.displayMetrics.density
        val defaultX = safeRect.left + (12 * d).roundToInt()
        val defaultY = safeRect.top + (80 * d).roundToInt()
        val initX = if (settings.floatingPillXFraction >= 0f) {
            safeRect.left + (settings.floatingPillXFraction * (safeRect.width() - (156 * d))).roundToInt()
        } else defaultX
        val initY = if (settings.floatingPillYFraction >= 0f) {
            safeRect.top + (settings.floatingPillYFraction * (safeRect.height() - (48 * d))).roundToInt()
        } else defaultY

        layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            x = initX.coerceIn(safeRect.left, (safeRect.right - (120 * d).roundToInt()).coerceAtLeast(safeRect.left))
            y = initY.coerceIn(safeRect.top, (safeRect.bottom - (44 * d).roundToInt()).coerceAtLeast(safeRect.top))
        }

        attachPillTouchHandlers(app)
        try {
            wm.addView(rootContainer, layoutParams)
            isViewAdded = true
            isRunning = true
            app.notifyOverlayRunningChanged(true)
        } catch (_: Exception) {
            isViewAdded = false
            isRunning = false
            app.notifyOverlayRunningChanged(false)
            stopSelf()
            return
        }

        val powerFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        try {
            registerReceiver(screenAndPowerReceiver, powerFilter, RECEIVER_NOT_EXPORTED)
            powerReceiverRegistered = true
        } catch (_: Exception) {
        }

        app.engine.addListener(this)
        app.settingsStore.addListener(settingsListener)
        pillView.updateSnapshot(app.engine.snapshot(), 0f)
        reclampWindowBounds(snapToEdgeAfter = false)
        ensureFrameLoop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        snapActive = false
        if (::pillView.isInitialized) {
            pillView.invalidateSizeAndRedraw()
        }
        reclampWindowBounds(snapToEdgeAfter = true)
    }

    override fun onDestroy() {
        stopOverlayLoop()
        snapActive = false
        mainHandler.removeCallbacksAndMessages(null)
        if (powerReceiverRegistered) {
            powerReceiverRegistered = false
            try {
                unregisterReceiver(screenAndPowerReceiver)
            } catch (_: Exception) {
            }
        }
        val app = GetimeApp.get(this)
        try {
            app.engine.removeListener(this)
            app.settingsStore.removeListener(settingsListener)
        } catch (_: Exception) {
        }
        if (isViewAdded && ::rootContainer.isInitialized) {
            isViewAdded = false
            try {
                wm.removeViewImmediate(rootContainer)
            } catch (_: Exception) {
            }
        }
        if (foregroundStarted) {
            foregroundStarted = false
            try {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
        }
        isRunning = false
        app.notifyOverlayRunningChanged(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        mainHandler.post {
            if (!isRunning || !::pillView.isInitialized) return@post
            pillView.updateSnapshot(snapshot, flashPulse)
            ensureFrameLoop()
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        if (event == ChronoEvent.LAP || event == ChronoEvent.MILESTONE || event == ChronoEvent.PHASE_CHANGE || event == ChronoEvent.FINISHED) {
            mainHandler.post {
                if (!isRunning || !isScreenInteractive) return@post
                flashPulse = 1f
                ensureFrameLoop()
            }
        }
    }

    private fun ensureForeground() {
        if (foregroundStarted) return
        try {
            val openIntent = PendingIntent.getActivity(
                this,
                301,
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = Notification.Builder(this, GetimeApp.CHANNEL_LIVE_CHRONO)
                .setSmallIcon(R.drawable.ic_chrono_stat)
                .setContentTitle("GETIME · フローティング小窓")
                .setContentText("画面上にミニマルタイマーを表示中")
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build()
            startForeground(
                OVERLAY_NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
            foregroundStarted = true
        } catch (_: Exception) {
        }
    }

    /**
     * OS-51: Safe visible bounds using WindowManager.currentWindowMetrics + systemBars + displayCutout insets.
     */
    private fun computeSafeDisplayRect(): Rect {
        val metrics = wm.currentWindowMetrics
        val bounds = Rect(metrics.bounds)
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
        )
        val d = resources.displayMetrics.density
        val pad = (6 * d).roundToInt()
        val left = bounds.left + insets.left + pad
        val top = bounds.top + insets.top + pad
        val right = (bounds.right - insets.right - pad).coerceAtLeast(left + 1)
        val bottom = (bounds.bottom - insets.bottom - pad).coerceAtLeast(top + 1)
        return Rect(left, top, right, bottom)
    }

    private fun setControlsBarVisible(visible: Boolean) {
        if (controlsVisible == visible) return
        controlsVisible = visible
        val safeRect = computeSafeDisplayRect()
        val d = resources.displayMetrics.density
        val estBarH = (56 * d).roundToInt()
        val nearBottom = (layoutParams.y + rootContainer.height + estBarH) > safeRect.bottom

        // OS-52: Flip controlsBar ABOVE pillView when near bottom edge so controls stay accessible
        if (visible && nearBottom != controlsAbove) {
            controlsAbove = nearBottom
            rootContainer.removeAllViews()
            if (controlsAbove) {
                rootContainer.addView(controlsBar)
                rootContainer.addView(pillView)
            } else {
                rootContainer.addView(pillView)
                rootContainer.addView(controlsBar)
            }
        }
        controlsBar.visibility = if (visible) View.VISIBLE else View.GONE
        reclampWindowBounds(snapToEdgeAfter = false)
    }

    private fun reclampWindowBounds(snapToEdgeAfter: Boolean) {
        if (!isViewAdded || !::rootContainer.isInitialized) return
        rootContainer.post {
            if (!isViewAdded) return@post
            val safeRect = computeSafeDisplayRect()
            val d = resources.displayMetrics.density
            rootContainer.measure(
                View.MeasureSpec.makeMeasureSpec(safeRect.width(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(safeRect.height(), View.MeasureSpec.AT_MOST)
            )
            val viewW = maxOf(rootContainer.width, rootContainer.measuredWidth, (120 * d).roundToInt())
            val viewH = maxOf(rootContainer.height, rootContainer.measuredHeight, (44 * d).roundToInt())
            val maxX = (safeRect.right - viewW).coerceAtLeast(safeRect.left)
            val maxY = (safeRect.bottom - viewH).coerceAtLeast(safeRect.top)
            layoutParams.x = layoutParams.x.coerceIn(safeRect.left, maxX)
            layoutParams.y = layoutParams.y.coerceIn(safeRect.top, maxY)
            safeUpdateViewLayout()
            if (snapToEdgeAfter) {
                startSnapToEdge()
            }
        }
    }

    private fun persistNormalizedPosition(app: GetimeApp) {
        if (!isViewAdded) return
        val safeRect = computeSafeDisplayRect()
        val viewW = rootContainer.width.coerceAtLeast(1)
        val viewH = rootContainer.height.coerceAtLeast(1)
        val spanX = (safeRect.width() - viewW).coerceAtLeast(1)
        val spanY = (safeRect.height() - viewH).coerceAtLeast(1)
        val fx = ((layoutParams.x - safeRect.left).toFloat() / spanX.toFloat()).coerceIn(0f, 1f)
        val fy = ((layoutParams.y - safeRect.top).toFloat() / spanY.toFloat()).coerceIn(0f, 1f)
        app.settingsStore.update {
            it.copy(floatingPillXFraction = fx, floatingPillYFraction = fy)
        }
    }

    private fun safeUpdateViewLayout() {
        if (!isViewAdded) return
        try {
            wm.updateViewLayout(rootContainer, layoutParams)
        } catch (_: Exception) {
        }
    }

    private fun ensureFrameLoop() {
        if (!isScreenInteractive || !isViewAdded) return
        val snap = GetimeApp.get(this).engine.snapshot()
        val active = snap.state == RunState.RUNNING || snap.state == RunState.PRESTART || flashPulse > 0f || snapActive
        if (!active) {
            stopOverlayLoop()
            return
        }
        mainHandler.removeCallbacks(lowPowerTickRunnable)
        choreographer.removeFrameCallback(frameCallback)
        frameLoopActive = true
        lastFrameNanos = 0L
        choreographer.postFrameCallback(frameCallback)
    }

    private fun attachPillTouchHandlers(app: GetimeApp) {
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var isDragging = false
        var longPressed = false
        var lastTapMs = 0L
        var pendingSingleTap: Runnable? = null

        val cancelPendingSingleTap = {
            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
            pendingSingleTap = null
        }

        val longPressRunnable = Runnable {
            longPressed = true
            cancelPendingSingleTap()
            lastTapMs = 0L
            setControlsBarVisible(!controlsVisible)
            app.hapticEngine.playUiTick(app.settingsStore.current)
        }

        pillView.setOnTouchListener { v, ev ->
            val dragThreshold = 8f * resources.displayMetrics.density
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapActive = false
                    activePointerId = ev.getPointerId(0)
                    initialX = layoutParams.x
                    initialY = layoutParams.y
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    isDragging = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 420L)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // OS-53: Ignore secondary fingers so rawX/rawY never teleports pill
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) ev.findPointerIndex(activePointerId) else -1
                    if (idx < 0) return@setOnTouchListener true
                    val curRawX = ev.getRawX(idx)
                    val curRawY = ev.getRawY(idx)
                    val dx = curRawX - downRawX
                    val dy = curRawY - downRawY
                    if (!isDragging && (abs(dx) > dragThreshold || abs(dy) > dragThreshold)) {
                        isDragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                        // OS-53: Cancel any armed single-tap before dragging starts
                        cancelPendingSingleTap()
                        lastTapMs = 0L
                    }
                    if (isDragging) {
                        val safeRect = computeSafeDisplayRect()
                        val d = resources.displayMetrics.density
                        val viewW = rootContainer.width.coerceAtLeast((120 * d).roundToInt())
                        val viewH = rootContainer.height.coerceAtLeast((44 * d).roundToInt())
                        val maxX = (safeRect.right - viewW).coerceAtLeast(safeRect.left)
                        val maxY = (safeRect.bottom - viewH).coerceAtLeast(safeRect.top)
                        layoutParams.x = (initialX + dx).roundToInt().coerceIn(safeRect.left, maxX)
                        layoutParams.y = (initialY + dy).roundToInt().coerceIn(safeRect.top, maxY)
                        safeUpdateViewLayout()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val idx = ev.actionIndex
                    if (ev.getPointerId(idx) == activePointerId) {
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        mainHandler.removeCallbacks(longPressRunnable)
                        if (isDragging) startSnapToEdge()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (isDragging) {
                        startSnapToEdge()
                    } else if (!longPressed && ev.actionMasked == MotionEvent.ACTION_UP) {
                        v.performClick()
                        val isStopwatch = app.engine.currentMode() == AppMode.STOPWATCH
                        val now = SystemClock.uptimeMillis()
                        if (isStopwatch && now - lastTapMs < 240L) {
                            cancelPendingSingleTap()
                            lastTapMs = 0L
                            // OS-53: Record lap only in STOPWATCH; ChronoListener.onEvent(LAP) triggers single flash
                            if (app.engine.recordLap() != null) {
                                ensureFrameLoop()
                            }
                        } else if (!isStopwatch) {
                            // OS-53: Zero 240ms tap delay in Timer/Interval modes
                            lastTapMs = 0L
                            app.engine.toggleStartPause()
                            ensureFrameLoop()
                        } else {
                            lastTapMs = now
                            val single = Runnable {
                                pendingSingleTap = null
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

    private fun startSnapToEdge() {
        val safeRect = computeSafeDisplayRect()
        val d = resources.displayMetrics.density
        val viewW = rootContainer.width.coerceAtLeast((130 * d).roundToInt())
        val center = layoutParams.x + viewW / 2
        snapStartX = layoutParams.x
        snapTargetX = if (center < safeRect.centerX()) {
            safeRect.left
        } else {
            (safeRect.right - viewW).coerceAtLeast(safeRect.left)
        }
        snapProgress = 0f
        snapActive = true
        ensureFrameLoop()
    }

    private fun buildMiniControlsBar(app: GetimeApp): LinearLayout {
        val d = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val padH = (6 * d).roundToInt()
            val padV = (4 * d).roundToInt()
            setPadding(padH, padV, padH, padV)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xEB0A0A0A.toInt())
                cornerRadius = 20 * d
                setStroke((1 * d).roundToInt(), 0x44FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6 * d).roundToInt()
                bottomMargin = (6 * d).roundToInt()
            }
        }

        // OS-57: >= 42dp touch targets & DIP text sizing consistent with pill Canvas scaling
        fun makeChip(label: String, desc: String, color: Int = Color.WHITE, onClick: () -> Unit): TextView {
            return TextView(this).apply {
                text = label
                contentDescription = desc
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
                setTextColor(color)
                typeface = app.fontManager.mono(550)
                gravity = Gravity.CENTER
                minWidth = (42 * d).roundToInt()
                minHeight = (42 * d).roundToInt()
                val pH = (8 * d).roundToInt()
                setPadding(pH, 0, pH, 0)
                setOnClickListener {
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                    onClick()
                }
            }
        }

        bar.addView(makeChip("S-", "小窓を縮小") {
            app.settingsStore.update { it.copy(floatingPillScale = (it.floatingPillScale - 0.1f).coerceIn(0.75f, 1.45f)) }
        })
        bar.addView(makeChip("S+", "小窓を拡大") {
            app.settingsStore.update { it.copy(floatingPillScale = (it.floatingPillScale + 0.1f).coerceIn(0.75f, 1.45f)) }
        })
        bar.addView(makeChip("α", "透明度切替") {
            app.settingsStore.update {
                val next = if (it.floatingPillAlpha > 0.85f) 0.60f else if (it.floatingPillAlpha > 0.55f) 0.38f else 0.92f
                it.copy(floatingPillAlpha = next)
            }
        })
        bar.addView(makeChip("開く", "メイン画面を開く") {
            setControlsBarVisible(false)
            try {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
            } catch (_: Exception) {
            }
        })
        bar.addView(makeChip("✕", "小窓を閉じる", 0xFFFF5500.toInt()) {
            stopSelf()
        })

        return bar
    }

    private class FloatingPillCanvasView(
        context: Context,
        private val app: GetimeApp
    ) : View(context) {

        private val density: Float
            get() = resources.displayMetrics.density

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { fontFeatureSettings = "tnum" }
        private val reusableFm = Paint.FontMetrics()
        private val timeBuf = TimeCharBuffer()
        private val combinedChars = CharArray(48)
        private val rect = RectF()

        private var cachedFontChoice: FontChoice? = null
        private var cachedTypeface: Typeface? = null
        private var lastCharCount: Int = 0
        private var cachedFormattedLen: Int = 0

        private var snap: ChronoSnapshot = app.engine.snapshot()
        private var flash = 0f

        init {
            isClickable = true
            layoutDirection = LAYOUT_DIRECTION_LTR
            contentDescription = "フローティング計測ピル"
        }

        override fun performClick(): Boolean {
            return super.performClick()
        }

        fun invalidateSizeAndRedraw() {
            cachedFormattedLen = 0
            requestLayout()
            invalidate()
        }

        fun updateSnapshot(s: ChronoSnapshot, flashAmt: Float) {
            snap = s
            flash = flashAmt
            val len = formatCombinedIntoChars(app.settingsStore.current)
            cachedFormattedLen = len
            if (len != lastCharCount) {
                lastCharCount = len
                requestLayout()
            }
            invalidate()
        }

        private fun ensureTypeface(choice: FontChoice) {
            if (choice != cachedFontChoice || cachedTypeface == null) {
                cachedFontChoice = choice
                cachedTypeface = app.fontManager.getTypeface(choice, 500, 18)
                textPaint.typeface = cachedTypeface
            }
        }

        private fun formatCombinedIntoChars(settings: AppSettings): Int {
            val prec = if (settings.precisionMode == PrecisionMode.SECONDS) PrecisionMode.SECONDS else PrecisionMode.HUNDREDTHS
            val roundUp = snap.mode != AppMode.STOPWATCH && !snap.isOvertime && snap.state == RunState.RUNNING
            TimeFormatter.formatInto(snap.displayNanos, prec, settings.hourDisplayMode, timeBuf, roundUpForCountdown = roundUp)
            var p = 0
            if (timeBuf.daysLen > 0) {
                System.arraycopy(timeBuf.daysChars, 0, combinedChars, p, timeBuf.daysLen)
                p += timeBuf.daysLen
                combinedChars[p++] = ' '
            }
            System.arraycopy(timeBuf.mainChars, 0, combinedChars, p, timeBuf.mainLen)
            p += timeBuf.mainLen
            if (timeBuf.fracLen > 0) {
                System.arraycopy(timeBuf.fracChars, 0, combinedChars, p, timeBuf.fracLen)
                p += timeBuf.fracLen
            }
            return p
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val settings = app.settingsStore.current
            val scale = settings.floatingPillScale
            val d = density
            ensureTypeface(settings.fontChoice)
            textPaint.textSize = 15.5f * d * scale
            val len = formatCombinedIntoChars(settings)
            cachedFormattedLen = len
            lastCharCount = len
            val textW = textPaint.measureText(combinedChars, 0, len)
            // OS-55: Dynamic pill width adapts cleanly to HH:MM:SS.cc & negative overtime
            val desiredW = maxOf(148f * d * scale, (32f * d * scale) + textW + (16f * d * scale)).roundToInt()
            val desiredH = (42f * d * scale).roundToInt()
            setMeasuredDimension(desiredW, desiredH)
        }

        override fun onDraw(canvas: Canvas) {
            val settings = app.settingsStore.current
            val scale = settings.floatingPillScale
            val d = density
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val stroke = 1f * d
            rect.set(stroke, stroke, w - stroke, h - stroke)

            // OS-57: Match full 0.30..1.0 alpha range (77..255)
            val alphaInt = (settings.floatingPillAlpha * 255f).roundToInt().coerceIn(77, 255)
            bgPaint.color = (alphaInt shl 24) or 0x000000
            canvas.drawRoundRect(rect, h / 2f, h / 2f, bgPaint)

            val safeAccent = TactilePusherView.ensureReadableAgainstBg(settings.activeAccentColor, Color.BLACK, Color.WHITE)
            borderPaint.strokeWidth = stroke * (1f + flash * 0.9f)
            borderPaint.color = if (flash > 0.05f) {
                val a = (80 + flash * 175).roundToInt().coerceIn(0, 255)
                (a shl 24) or (safeAccent and 0x00FFFFFF)
            } else if (snap.isOvertime) {
                (0x99 shl 24) or (safeAccent and 0x00FFFFFF)
            } else {
                0x3DFFFFFF
            }
            canvas.drawRoundRect(rect, h / 2f, h / 2f, borderPaint)

            // OS-57: Differentiate PRESTART, Overtime, REST, PAUSED, and IDLE dot/text colors
            val dotR = 3.5f * d * scale
            val dotX = 16f * d * scale
            val dotY = h / 2f
            dotPaint.color = when {
                snap.state == RunState.PRESTART -> 0xFFFFD000.toInt()
                snap.isOvertime -> safeAccent
                snap.state == RunState.RUNNING && snap.mode == AppMode.INTERVAL && snap.intervalPhase == IntervalPhase.REST ->
                    0xFFCFD8DC.toInt()
                snap.state == RunState.RUNNING -> safeAccent
                snap.state == RunState.PAUSED -> 0x99FFFFFF.toInt()
                else -> 0x44FFFFFF
            }
            canvas.drawCircle(dotX, dotY, dotR, dotPaint)

            ensureTypeface(settings.fontChoice)
            textPaint.textSize = 15.5f * d * scale
            textPaint.color = when {
                snap.isOvertime -> safeAccent
                snap.state == RunState.PRESTART -> 0xFFFFD000.toInt()
                snap.state == RunState.PAUSED -> 0xB3FFFFFF.toInt()
                else -> Color.WHITE
            }

            val len = if (cachedFormattedLen > 0) cachedFormattedLen else formatCombinedIntoChars(settings).also { cachedFormattedLen = it }
            textPaint.getFontMetrics(reusableFm)
            val baseline = h / 2f - (reusableFm.ascent + reusableFm.descent) * 0.5f
            canvas.drawText(combinedChars, 0, len, dotX + 11f * d * scale, baseline, textPaint)
        }
    }

    companion object {
        private const val OVERLAY_NOTIFICATION_ID = 1002

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
