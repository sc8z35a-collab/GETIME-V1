package com.getime.v1.ui

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.getime.v1.GetimeApp
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.DisplayGuard
import com.getime.v1.hardware.PerformanceManager
import com.getime.v1.model.*
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.ui.sheet.HistoryDialog
import com.getime.v1.ui.sheet.LapAnalysisDialog
import com.getime.v1.ui.sheet.SettingsDialog
import com.getime.v1.ui.sheet.TimeAdjustDialog
import com.getime.v1.ui.sheet.UiKit
import com.getime.v1.ui.view.ChronoSurfaceView
import com.getime.v1.ui.view.TactilePusherView
import kotlin.math.abs

/**
 * GETIME V1 Main Activity (v2.1.0 — Android 17.2 / POCO F7 Extreme Minimalist Architecture).
 *
 * Strictly displays ONLY:
 *   1) Top minimal bar (SW/TMR/INT + 調整/履歴/小窓/設定)
 *   2) Dedicated-thread 120Hz hardware SurfaceView (60-tick clock graphic + live count ONLY)
 *   3) Dual tactile pushers (STOP/START/RESUME & LAP/RESET)
 *
 * Fixes UI-001..UI-020:
 * - Moves ChronoListener, SurfaceView render loop, and ADPF session to onStart()/onStop() so
 *   split-screen & system dialogs never freeze live timing (UI-001)
 * - Auto-starts floating overlay on return from permission screen + live active highlight on 小窓 button (UI-002, UI-012)
 * - Handles notification permission grant/denial for RUNNING/PRESTART/PAUSED + pending promotion continuation + SettingsDialog refresh (UI-003)
 * - Places WindowInsets listener on rootFrame AFTER setContentView() with requestApplyInsets() (UI-005, UI-013)
 * - Cancels dial longPressRunnable on pause/stop & tracks multi-touch pointerId (UI-006)
 * - Guards openTrackedDialog with isFinishing/isDestroyed & re-entrancy debounce (UI-007, UI-009)
 * - Responsive top bar with >= 44dp touch targets, overflow scroll safety, isSelected & contentDescription (UI-008)
 * - Fixes FULLSCREEN_TAP swipe/release haptic, horizontal swipe guard, duplicate lap pulse, volume-key lag & kick,
 *   bottomThumbOffsetDp dead zone, mode-switch warning, settings churn, and dialog interaction DisplayGuard refresh
 */
class MainActivity : Activity(), ChronoListener, TactilePusherView.ActionCallbacks {

    private lateinit var app: GetimeApp
    private lateinit var displayGuard: DisplayGuard
    private lateinit var perfManager: PerformanceManager

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var dialContainer: FrameLayout
    private lateinit var surfaceView: ChronoSurfaceView
    private lateinit var pusherContainer: FrameLayout
    private lateinit var pusherView: TactilePusherView
    private lateinit var adjustBtn: TextView
    private lateinit var overlayBtn: TextView

    private val modeTabs = mutableMapOf<AppMode, TextView>()
    private var activeDialog: Dialog? = null
    private var openLapDialog: LapAnalysisDialog? = null
    private var openSettingsDialog: SettingsDialog? = null

    private var lastAppliedSettings: AppSettings? = null
    private var lastDialogOpenElapsedMs: Long = 0L
    private var lastResetToastMs: Long = 0L
    private var pendingOverlayAutoStart: Boolean = false
    private var pendingOpenPromotionSettings: Boolean = false

    private var dialLongPressRunnable: Runnable? = null

    // Lightweight UI-thread Choreographer strictly for pusher springs/shockwaves
    private val uiChoreographer = Choreographer.getInstance()
    private var pusherLoopRunning = false
    private var lastPusherFrameNanos = 0L

    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0

    private val overlayStateListener: (Boolean) -> Unit = { running ->
        if (!isFinishing && !isDestroyed) {
            updateOverlayButtonVisual(running)
            openSettingsDialog?.takeIf { it.isShowing }?.refreshSystemStatus()
        }
    }

    private val pusherFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!pusherLoopRunning) return
            val hz = perfManager.activeRefreshRateHz.coerceIn(30f, 240f)
            val dt = if (lastPusherFrameNanos == 0L) 1f / hz
            else ((frameTimeNanos - lastPusherFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastPusherFrameNanos = frameTimeNanos

            val needsMore = pusherView.stepAnimation(dt)
            if (needsMore) {
                uiChoreographer.postFrameCallback(this)
            } else {
                pusherLoopRunning = false
                lastPusherFrameNanos = 0L
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = GetimeApp.get(this)
        displayGuard = DisplayGuard(this)
        perfManager = PerformanceManager(this)

        buildLayout()
        configureEdgeToEdgeWindow()

        displayGuard.onDimStateChanged = { dimmed ->
            if (!isFinishing && !isDestroyed) {
                topBar.alpha = if (dimmed) 0.32f else 1f
                pusherView.alpha = if (dimmed) 0.52f else 1f
                surfaceView.setAmbientDim(dimmed)
            }
        }
        perfManager.onPowerModeChanged = { save ->
            displayGuard.setBatterySaverActive(save)
            surfaceView.requestRenderFrame()
        }

        applySettingsToUi(force = true)
    }

    override fun onStart() {
        super.onStart()
        // UI-001: Keep live rendering & engine updates active across split-screen / system dialogs
        perfManager.attach()
        displayGuard.setBatterySaverActive(perfManager.isPowerSaveMode)
        app.engine.addListener(this)
        app.addOverlayStateListener(overlayStateListener)
        surfaceView.resumeRendering()
        applySettingsToUi(force = false)
        val snap = app.engine.tick()
        syncUiState(snap)
        updateOverlayButtonVisual(app.isFloatingOverlayRunning())
    }

    override fun onResume() {
        super.onResume()
        app.setActivityForeground(true)
        displayGuard.onResume()

        // UI-002: Auto-start floating overlay after user grants SYSTEM_ALERT_WINDOW and returns
        if (pendingOverlayAutoStart) {
            pendingOverlayAutoStart = false
            if (Settings.canDrawOverlays(this)) {
                val started = app.toggleFloatingOverlay(true)
                if (started) {
                    Toast.makeText(this, "フローティング小窓を起動しました（長押しで調整・終了）", Toast.LENGTH_SHORT).show()
                }
            }
        }
        updateOverlayButtonVisual(app.isFloatingOverlayRunning())
        openSettingsDialog?.takeIf { it.isShowing }?.refreshSystemStatus()
    }

    override fun onPause() {
        cancelPendingDialGestures()
        app.setActivityForeground(false)
        displayGuard.onPause()
        super.onPause()
    }

    override fun onStop() {
        stopPusherLoop()
        surfaceView.pauseRendering()
        app.engine.removeListener(this)
        app.removeOverlayStateListener(overlayStateListener)
        perfManager.detach()
        app.settingsStore.flush(sync = false)
        super.onStop()
    }

    override fun onDestroy() {
        cancelPendingDialGestures()
        dismissTrackedDialogs()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveLayout()
        rootFrame.requestApplyInsets()
        surfaceView.requestRenderFrame()
        pusherView.requestLayout()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        notifyUserInteraction()
    }

    fun notifyUserInteraction() {
        if (::displayGuard.isInitialized) {
            displayGuard.recordUserInteraction()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (activeDialog?.isShowing == true) {
            return super.dispatchKeyEvent(event)
        }

        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val settings = app.settingsStore.current
            val action = if (code == KeyEvent.KEYCODE_VOLUME_UP) settings.volumeUpAction else settings.volumeDownAction
            if (action != VolumeKeyAction.NONE) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val nowNanos = SystemClock.elapsedRealtimeNanos()
                    displayGuard.recordUserInteraction()
                    when (action) {
                        VolumeKeyAction.START_STOP -> {
                            onPusherPressImpact(0.018f)
                            // UI-016: Pass NaN lag so hardware key presses do not overwrite touch latency HUD with 0ms
                            onPrimaryToggle(nowNanos, Float.NaN)
                        }
                        VolumeKeyAction.LAP -> {
                            // UI-016: Only kick dial if lap was actually recorded
                            if (app.engine.recordLap(nowNanos) != null) {
                                onPusherPressImpact(0.012f)
                                ensurePusherLoop()
                            }
                        }
                        VolumeKeyAction.NONE -> {}
                    }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun configureEdgeToEdgeWindow() {
        // UI-005 & OS-65: Configure window after setContentView(), attach insets listener on rootFrame
        window.decorView.setBackgroundColor(Color.BLACK)
        window.isNavigationBarContrastEnforced = false
        window.insetsController?.setSystemBarsAppearance(
            0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
        rootFrame.setOnApplyWindowInsetsListener { _, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            insetTop = sys.top
            insetBottom = sys.bottom
            insetLeft = sys.left
            insetRight = sys.right
            applyInsetsPadding()
            insets
        }
        rootFrame.requestApplyInsets()
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // 1. Top minimal bar (kept clean and responsive with >= 44dp touch targets, UI-008)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 4f), UiKit.dp(this@MainActivity, 12f), UiKit.dp(this@MainActivity, 4f))
        }

        val modeGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val tabLabels = listOf(AppMode.STOPWATCH to "SW", AppMode.TIMER to "TMR", AppMode.INTERVAL to "INT")
        for ((mode, label) in tabLabels) {
            val tv = TextView(this).apply {
                text = label
                contentDescription = "${mode.jpLabel}モード"
                textSize = 11f
                letterSpacing = 0.14f
                gravity = Gravity.CENTER
                minHeight = UiKit.dp(this@MainActivity, 44f)
                minWidth = UiKit.dp(this@MainActivity, 40f)
                typeface = app.fontManager.mono(600)
                setPadding(UiKit.dp(this@MainActivity, 9f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 9f), UiKit.dp(this@MainActivity, 8f))
                setOnClickListener {
                    handleModeTabClick(mode)
                }
            }
            modeTabs[mode] = tv
            modeGroup.addView(tv)
        }
        topBar.addView(modeGroup)

        val actionsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END)
        }

        fun microAction(label: String, desc: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            contentDescription = desc
            textSize = 11f
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            minHeight = UiKit.dp(this@MainActivity, 44f)
            minWidth = UiKit.dp(this@MainActivity, 42f)
            setTextColor(0x99FFFFFF.toInt())
            typeface = app.fontManager.uiRegular(500)
            setPadding(UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 8f))
            setOnClickListener {
                notifyUserInteraction()
                onClick()
                app.hapticEngine.playUiTick(app.settingsStore.current)
            }
        }

        adjustBtn = microAction("調整", "時間を調整") { openTimeAdjustSheet() }
        actionsRow.addView(adjustBtn)
        actionsRow.addView(microAction("履歴", "保存済み履歴を開く") { openTrackedDialog(HistoryDialog(this, app)) })
        overlayBtn = microAction("小窓", "フローティング小窓を切替") {
            toggleFloatingOverlayWithPermissionCheck(!app.isFloatingOverlayRunning())
        }
        actionsRow.addView(overlayBtn)
        actionsRow.addView(microAction("設定", "設定スタジオを開く") { openSettingsSheet() })

        actionsScroll.addView(actionsRow)
        topBar.addView(actionsScroll)

        // 2. Center dedicated-thread 120Hz Hardware SurfaceView (clock graphic + live count ONLY)
        dialContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        surfaceView = ChronoSurfaceView(this, app, displayGuard, perfManager)
        dialContainer.addView(
            surfaceView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        attachDialGestures()

        // 3. Bottom tactile pusher bar (STOP/START & LAP/RESET ONLY)
        pusherContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        pusherView = TactilePusherView(this, app.fontManager).apply {
            callbacks = this@MainActivity
            onNeedAnimationFrame = { ensurePusherLoop() }
        }
        pusherContainer.addView(
            pusherView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        mainColumn.addView(topBar)
        mainColumn.addView(dialContainer)
        mainColumn.addView(pusherContainer)

        rootFrame.addView(
            mainColumn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootFrame)
    }

    private fun handleModeTabClick(targetMode: AppMode) {
        notifyUserInteraction()
        // UI-018: Ignore re-tap on active mode tab
        if (app.engine.currentMode() == targetMode) return
        val curState = app.engine.currentState()
        if (curState == RunState.RUNNING) {
            Toast.makeText(this, "計測中の記録を履歴に保存して切替えました", Toast.LENGTH_SHORT).show()
        }
        commitModeSwitch(targetMode)
    }

    private fun commitModeSwitch(mode: AppMode) {
        app.hapticEngine.playUiTick(app.settingsStore.current)
        app.engine.setMode(mode)
        refreshModeTabs()
        surfaceView.requestRenderFrame()
    }

    private fun updateOverlayButtonVisual(running: Boolean) {
        if (!::overlayBtn.isInitialized) return
        val accent = TactilePusherView.ensureReadableAgainstBg(
            app.settingsStore.current.activeAccentColor,
            app.settingsStore.current.backgroundColor,
            Color.WHITE
        )
        overlayBtn.isSelected = running
        overlayBtn.setTextColor(if (running) accent else 0x99FFFFFF.toInt())
        overlayBtn.background = if (running) {
            UiKit.roundedBox(this, 0x14FFFFFF, (0x66 shl 24) or (accent and 0x00FFFFFF), 14f, 1f)
        } else null
    }

    private fun cancelPendingDialGestures() {
        dialLongPressRunnable?.let {
            if (::surfaceView.isInitialized) surfaceView.removeCallbacks(it)
        }
    }

    private fun attachDialGestures() {
        var activePointerId = MotionEvent.INVALID_POINTER_ID
        var downX = 0f
        var downY = 0f
        var downTimeMs = 0L
        var handledSwipeOrLong = false
        var firedFullscreenDown = false

        val longPressRunnable = Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            if (app.engine.currentMode() == AppMode.STOPWATCH) return@Runnable
            handledSwipeOrLong = true
            app.hapticEngine.playUiTick(app.settingsStore.current)
            openTimeAdjustSheet()
        }
        dialLongPressRunnable = longPressRunnable

        surfaceView.setOnTouchListener { v, ev ->
            val d = resources.displayMetrics.density
            val settings = app.settingsStore.current
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = ev.getPointerId(0)
                    downX = ev.x
                    downY = ev.y
                    downTimeMs = SystemClock.uptimeMillis()
                    handledSwipeOrLong = false
                    firedFullscreenDown = false
                    displayGuard.recordUserInteraction()

                    if (settings.buttonLayoutMode == ButtonLayoutMode.FULLSCREEN_TAP &&
                        settings.touchTriggerMode == TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY
                    ) {
                        val (exact, lagMs) = TactilePusherView.computeHardwareCompensatedTiming(ev)
                        onPusherPressImpact(0.018f)
                        onPrimaryToggle(exact, lagMs)
                        firedFullscreenDown = true
                        return@setOnTouchListener true
                    }
                    if (app.engine.currentMode() != AppMode.STOPWATCH) {
                        v.postDelayed(longPressRunnable, 460L)
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // UI-006: Cancel long press on multi-touch and keep tracking initial pointer
                    v.removeCallbacks(longPressRunnable)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activePointerId == MotionEvent.INVALID_POINTER_ID) return@setOnTouchListener false
                    val idx = ev.findPointerIndex(activePointerId)
                    if (idx < 0) return@setOnTouchListener false
                    val dy = ev.getY(idx) - downY
                    val dx = ev.getX(idx) - downX
                    if (abs(dy) > 14f * d || abs(dx) > 14f * d) {
                        v.removeCallbacks(longPressRunnable)
                    }
                    // UI-010: Allow upward swipe to open Lap Analysis even in FULLSCREEN_TAP
                    if (!handledSwipeOrLong && dy < -56f * d && abs(dy) > abs(dx) * 1.4f) {
                        handledSwipeOrLong = true
                        v.removeCallbacks(longPressRunnable)
                        app.hapticEngine.playUiTick(settings)
                        openLapAnalysisSheet()
                    }
                    true
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val idx = ev.actionIndex
                    if (ev.getPointerId(idx) == activePointerId) {
                        v.removeCallbacks(longPressRunnable)
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        ev.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
                    } else 0
                    v.removeCallbacks(longPressRunnable)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (firedFullscreenDown) {
                        // UI-010: Fire stage-2 release haptic on lift after FULLSCREEN_TAP ACTION_DOWN
                        if (!handledSwipeOrLong) onPusherReleased()
                    } else if (!handledSwipeOrLong && settings.buttonLayoutMode == ButtonLayoutMode.FULLSCREEN_TAP) {
                        val dt = SystemClock.uptimeMillis() - downTimeMs
                        val dx = abs(ev.getX(idx) - downX)
                        val dy = abs(ev.getY(idx) - downY)
                        // UI-011: Reject horizontal swipes as taps
                        if (dt < 360L && dx < 18f * d && dy < 18f * d) {
                            val (exact, lagMs) = TactilePusherView.computeHardwareCompensatedTiming(ev)
                            onPusherPressImpact(0.018f)
                            onPrimaryToggle(exact, lagMs)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPressRunnable)
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    true
                }
                else -> false
            }
        }
    }

    private fun applySettingsToUi(force: Boolean = false) {
        val s = app.settingsStore.current
        // UI-019: Skip redundant UI churn when settings haven't actually changed
        if (!force && lastAppliedSettings == s) return
        val layoutChanged = lastAppliedSettings?.buttonLayoutMode != s.buttonLayoutMode
        lastAppliedSettings = s

        rootFrame.setBackgroundColor(s.backgroundColor)
        surfaceView.applySettings(s)
        pusherView.update(s, app.engine.currentState(), app.engine.currentMode())
        if (layoutChanged) {
            pusherView.requestLayout()
        }

        val desiredOrientation = when (s.orientationLock) {
            OrientationLock.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            OrientationLock.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            OrientationLock.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != desiredOrientation) {
            requestedOrientation = desiredOrientation
        }

        refreshModeTabs()
        updateOverlayButtonVisual(app.isFloatingOverlayRunning())
        applyInsetsPadding()
        applyResponsiveLayout()
        syncUiState(app.engine.snapshot())
        ensurePusherLoop()
    }

    private fun applyInsetsPadding() {
        val s = app.settingsStore.current
        // UI-017: Base 24dp eliminates dead zone for negative bottomThumbOffsetDp (-24..68dp)
        val extraBottom = UiKit.dp(this, (24 + s.bottomThumbOffsetDp).toFloat()).coerceAtLeast(0)
        mainColumn.setPadding(
            insetLeft,
            insetTop + UiKit.dp(this, 2f),
            insetRight,
            insetBottom + extraBottom
        )
    }

    private fun applyResponsiveLayout() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val topPadV = if (isLandscape) UiKit.dp(this, 2f) else UiKit.dp(this, 4f)
        topBar.setPadding(UiKit.dp(this, 12f), topPadV, UiKit.dp(this, 12f), topPadV)
    }

    private fun refreshModeTabs() {
        val currentMode = app.engine.currentMode()
        val s = app.settingsStore.current
        val accent = TactilePusherView.ensureReadableAgainstBg(s.activeAccentColor, s.backgroundColor, Color.WHITE)
        for ((mode, tv) in modeTabs) {
            val active = (mode == currentMode)
            tv.isSelected = active
            tv.setTextColor(if (active) accent else 0x55FFFFFF)
            tv.background = if (active) {
                UiKit.roundedBox(this, 0x14FFFFFF, (0x66 shl 24) or (accent and 0x00FFFFFF), 14f, 1f)
            } else null
        }
        // v2.2.0: STOPWATCH has no adjustment panel — hide "調整" cleanly in SW mode
        if (::adjustBtn.isInitialized) {
            adjustBtn.visibility = if (currentMode == AppMode.STOPWATCH) View.GONE else View.VISIBLE
        }
    }

    private fun syncUiState(snap: ChronoSnapshot) {
        val s = app.settingsStore.current
        pusherView.update(s, snap.state, snap.mode)
        displayGuard.updateOnUiThread(s, snap.state)
        surfaceView.requestRenderFrame()
        openLapDialog?.takeIf { it.isShowing }?.refreshData()
    }

    private fun ensurePusherLoop() {
        if (!pusherLoopRunning) {
            pusherLoopRunning = true
            lastPusherFrameNanos = 0L
            uiChoreographer.postFrameCallback(pusherFrameCallback)
        }
    }

    private fun stopPusherLoop() {
        pusherLoopRunning = false
        uiChoreographer.removeFrameCallback(pusherFrameCallback)
    }

    // --- TactilePusherView.ActionCallbacks ---

    override fun onPrimaryToggle(exactElapsedNanos: Long, touchLagMs: Float) {
        displayGuard.recordUserInteraction()
        if (touchLagMs.isFinite()) surfaceView.recordTouchLatencyMs(touchLagMs)
        app.engine.toggleStartPause(exactElapsedNanos)
        ensurePusherLoop()
    }

    override fun onSecondaryLap(exactElapsedNanos: Long, touchLagMs: Float) {
        displayGuard.recordUserInteraction()
        if (touchLagMs.isFinite()) surfaceView.recordTouchLatencyMs(touchLagMs)
        // UI-015: Single ChronoPulse triggered via onEvent(ChronoEvent.LAP) — no duplicate here
        app.engine.recordLap(exactElapsedNanos)
        ensurePusherLoop()
    }

    override fun onReset(exactElapsedNanos: Long, touchLagMs: Float) {
        displayGuard.recordUserInteraction()
        if (touchLagMs.isFinite()) surfaceView.recordTouchLatencyMs(touchLagMs)
        val ok = app.engine.reset(exactElapsedNanos)
        if (!ok) {
            val st = app.engine.currentState()
            val nowMs = SystemClock.elapsedRealtime()
            if ((st == RunState.RUNNING || st == RunState.PRESTART) && nowMs - lastResetToastMs > 1_500L) {
                lastResetToastMs = nowMs
                val msg = if (st == RunState.PRESTART) {
                    "準備カウントダウン中はリセットできません"
                } else {
                    "計測中はリセットできません（STOP後にリセット）"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
        ensurePusherLoop()
    }

    override fun onPusherPressImpact(strength: Float) {
        surfaceView.triggerMechanicalKick(strength)
    }

    override fun onPusherReleased() {
        app.hapticEngine.playPusherRelease(app.settingsStore.current)
    }

    // --- ChronoListener ---

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                refreshModeTabs()
                syncUiState(snapshot)
                ensurePusherLoop()
            }
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        when (event) {
            ChronoEvent.MILESTONE -> surfaceView.triggerChronoPulse(isMilestone = true)
            ChronoEvent.PHASE_CHANGE, ChronoEvent.FINISHED, ChronoEvent.LAP ->
                surfaceView.triggerChronoPulse(isMilestone = false)
            else -> {}
        }
    }

    // --- Tracked Dialogs (UI-007, UI-009 safe lifecycle) ---

    private fun dismissTrackedDialogs() {
        try {
            activeDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeDialog = null
        openLapDialog = null
        openSettingsDialog = null
    }

    private fun openTrackedDialog(dialog: Dialog, onShown: (() -> Unit)? = null) {
        if (isFinishing || isDestroyed) return
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastDialogOpenElapsedMs < 180L) return
        lastDialogOpenElapsedMs = nowMs

        try {
            activeDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            if (openLapDialog === dialog) openLapDialog = null
            if (openSettingsDialog === dialog) openSettingsDialog = null
        }
        try {
            dialog.show()
            onShown?.invoke()
        } catch (_: Exception) {
            if (activeDialog === dialog) activeDialog = null
        }
    }

    private fun openLapAnalysisSheet() {
        val dlg = LapAnalysisDialog(this, app)
        openTrackedDialog(dlg) { openLapDialog = dlg }
    }

    private fun openTimeAdjustSheet() {
        if (app.engine.currentMode() == AppMode.STOPWATCH) return
        openTrackedDialog(TimeAdjustDialog(this, app) { applySettingsToUi(force = false) })
    }

    private fun openSettingsSheet() {
        val dlg = SettingsDialog(
            context = this,
            app = app,
            onRequestNotificationPermission = {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            },
            onOpenLiveUpdatesSettings = { openLiveUpdatesPromotionSettings() },
            onToggleFloatingOverlay = { enable -> toggleFloatingOverlayWithPermissionCheck(enable) },
            onOpenBatteryOptimization = { openHyperOsBatterySettings() },
            onSettingsApplied = { applySettingsToUi(force = false) }
        )
        openTrackedDialog(dlg) { openSettingsDialog = dlg }
    }

    private fun toggleFloatingOverlayWithPermissionCheck(enable: Boolean): Boolean {
        if (!enable) {
            app.toggleFloatingOverlay(false)
            updateOverlayButtonVisual(false)
            Toast.makeText(this, "フローティング小窓を閉じました", Toast.LENGTH_SHORT).show()
            return true
        }
        if (Settings.canDrawOverlays(this)) {
            val ok = app.toggleFloatingOverlay(true)
            if (ok) {
                Toast.makeText(this, "フローティング小窓を起動しました（長押しで調整・終了）", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "フローティング小窓の起動に失敗しました", Toast.LENGTH_SHORT).show()
            }
            return ok
        } else {
            pendingOverlayAutoStart = true
            Toast.makeText(this, "「他のアプリの上に重ねて表示」を許可してください", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                pendingOverlayAutoStart = false
            }
            return false
        }
    }

    private fun openLiveUpdatesPromotionSettings() {
        if (!ChronoForegroundService.hasNotificationPermission(this)) {
            pendingOpenPromotionSettings = true
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        launchPromotionSettingsIntent()
    }

    private fun launchPromotionSettingsIntent() {
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun openHyperOsBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_NOTIF) return
        val granted = ChronoForegroundService.hasNotificationPermission(this)
        val shouldOpenPromo = pendingOpenPromotionSettings
        pendingOpenPromotionSettings = false

        if (granted) {
            // UI-003 & OS-25: Reconcile RUNNING, PRESTART, PAUSED & FINISHED cleanly
            app.reconcileLiveUpdateService(allowFgsStart = true)
            Toast.makeText(this, "Live Updates 通知が有効になりました", Toast.LENGTH_SHORT).show()
            if (shouldOpenPromo) launchPromotionSettingsIntent()
        } else {
            Toast.makeText(this, "通知権限が拒否されました（設定から許可できます）", Toast.LENGTH_LONG).show()
        }
        openSettingsDialog?.takeIf { it.isShowing }?.refreshSystemStatus()
    }

    companion object {
        private const val REQ_NOTIF = 9001
    }
}
