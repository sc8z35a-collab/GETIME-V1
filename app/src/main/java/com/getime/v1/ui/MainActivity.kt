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
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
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
 * GETIME V1 Main Activity (v2.0.0 — Android 17.2 / POCO F7 Extreme Minimalist Architecture).
 *
 * Strictly displays ONLY:
 *   1) Top minimal bar (SW/TMR/INT + 調整/履歴/小窓/設定)
 *   2) Dedicated-thread 120Hz hardware SurfaceView (60-tick clock graphic + live count ONLY)
 *   3) Dual tactile pushers (STOP/START/RESUME & LAP/RESET)
 *
 * - ADPF PerformanceHintManager (UI + dedicated render thread) + 120Hz native display mode lock
 * - 480Hz unbuffered touch + hardware timestamp lag compensation + two-stage mechanical haptics
 * - BUG-17 fixed: tracked dialog dismissal in onDestroy() prevents WindowLeaked
 * - BUG-18 fixed: volume key triggers yield cleanly while dialogs are open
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

    private val modeTabs = mutableMapOf<AppMode, TextView>()
    private var activeDialog: Dialog? = null
    private var openLapDialog: LapAnalysisDialog? = null

    // Lightweight UI-thread Choreographer strictly for pusher springs/shockwaves (sleeps at 0 FPS when settled)
    private val uiChoreographer = Choreographer.getInstance()
    private var pusherLoopRunning = false
    private var lastPusherFrameNanos = 0L

    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0

    private val pusherFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!pusherLoopRunning) return
            val dt = if (lastPusherFrameNanos == 0L) 1f / 120f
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

        configureEdgeToEdgeWindow()
        buildLayout()
        applySettingsToUi()
    }

    override fun onResume() {
        super.onResume()
        app.isActivityInForeground = true
        perfManager.attach()
        app.engine.addListener(this)
        displayGuard.recordUserInteraction()
        applySettingsToUi()
        val snap = app.engine.tick()
        syncUiState(snap)
        surfaceView.requestRenderFrame()
    }

    override fun onPause() {
        app.isActivityInForeground = false
        stopPusherLoop()
        surfaceView.pauseRendering()
        app.engine.removeListener(this)
        perfManager.detach()
        displayGuard.restoreBrightness()
        super.onPause()
    }

    override fun onDestroy() {
        // BUG-17 fix: cleanly dismiss any open dialog before activity destruction
        try {
            activeDialog?.dismiss()
        } catch (_: Throwable) {
        }
        activeDialog = null
        openLapDialog = null
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveLayout()
        surfaceView.requestRenderFrame()
        pusherView.requestLayout()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::displayGuard.isInitialized) {
            displayGuard.recordUserInteraction()
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // BUG-18 fix: do not hijack volume buttons while a modal dialog is open
        if (activeDialog?.isShowing == true) return super.dispatchKeyEvent(event)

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
                            onPrimaryToggle(nowNanos, 0f)
                        }
                        VolumeKeyAction.LAP -> {
                            onPusherPressImpact(0.012f)
                            onSecondaryLap(nowNanos, 0f)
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
        window.decorView.setBackgroundColor(Color.BLACK)
        window.decorView.setOnApplyWindowInsetsListener { _, insets ->
            val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            insetTop = sys.top
            insetBottom = sys.bottom
            insetLeft = sys.left
            insetRight = sys.right
            applyInsetsPadding()
            insets
        }
        window.insetsController?.setSystemBarsAppearance(
            0,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        )
    }

    private fun buildLayout() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // 1. Top minimal bar (kept exactly as requested)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 6f), UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 4f))
        }

        val modeGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val tabLabels = listOf(AppMode.STOPWATCH to "SW", AppMode.TIMER to "TMR", AppMode.INTERVAL to "INT")
        for ((mode, label) in tabLabels) {
            val tv = TextView(this).apply {
                text = label
                textSize = 11f
                letterSpacing = 0.14f
                typeface = app.fontManager.mono(600)
                setPadding(UiKit.dp(this@MainActivity, 9f), UiKit.dp(this@MainActivity, 7f), UiKit.dp(this@MainActivity, 9f), UiKit.dp(this@MainActivity, 7f))
                setOnClickListener {
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                    app.engine.setMode(mode)
                    refreshModeTabs()
                    surfaceView.requestRenderFrame()
                }
            }
            modeTabs[mode] = tv
            modeGroup.addView(tv)
        }
        topBar.addView(modeGroup)

        fun microAction(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
            text = label
            textSize = 11f
            letterSpacing = 0.06f
            setTextColor(0x99FFFFFF.toInt())
            typeface = app.fontManager.uiRegular(500)
            setPadding(UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 7f), UiKit.dp(this@MainActivity, 8f), UiKit.dp(this@MainActivity, 7f))
            setOnClickListener {
                app.hapticEngine.playUiTick(app.settingsStore.current)
                onClick()
            }
        }

        topBar.addView(microAction("調整") { openTimeAdjustSheet() })
        topBar.addView(microAction("履歴") { openTrackedDialog(HistoryDialog(this, app)) })
        topBar.addView(microAction("小窓") { toggleFloatingOverlayWithPermissionCheck(!app.isFloatingOverlayRunning()) })
        topBar.addView(microAction("設定") { openSettingsSheet() })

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

        // 3. Bottom tactile pusher bar (STOP/START & LAP/RESET ONLY — zero lap strip clutter!)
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

    private fun attachDialGestures() {
        val density = resources.displayMetrics.density
        var downX = 0f
        var downY = 0f
        var downTimeMs = 0L
        var handledSwipeOrLong = false

        val longPressRunnable = Runnable {
            handledSwipeOrLong = true
            app.hapticEngine.playUiTick(app.settingsStore.current)
            openTimeAdjustSheet()
        }

        surfaceView.setOnTouchListener { v, ev ->
            val settings = app.settingsStore.current
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downTimeMs = SystemClock.uptimeMillis()
                    handledSwipeOrLong = false
                    displayGuard.recordUserInteraction()

                    if (settings.buttonLayoutMode == ButtonLayoutMode.FULLSCREEN_TAP &&
                        settings.touchTriggerMode == TouchTriggerMode.ACTION_DOWN_ZERO_LATENCY
                    ) {
                        val (exact, lagMs) = TactilePusherView.computeHardwareCompensatedTiming(ev)
                        onPusherPressImpact(0.018f)
                        onPrimaryToggle(exact, lagMs)
                        handledSwipeOrLong = true
                        return@setOnTouchListener true
                    }
                    v.postDelayed(longPressRunnable, 460L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = ev.y - downY
                    val dx = ev.x - downX
                    if (abs(dy) > 14f * density || abs(dx) > 14f * density) {
                        v.removeCallbacks(longPressRunnable)
                    }
                    if (!handledSwipeOrLong && dy < -52f * density && abs(dy) > abs(dx) * 1.4f) {
                        handledSwipeOrLong = true
                        v.removeCallbacks(longPressRunnable)
                        app.hapticEngine.playUiTick(settings)
                        openLapAnalysisSheet()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    if (!handledSwipeOrLong && settings.buttonLayoutMode == ButtonLayoutMode.FULLSCREEN_TAP) {
                        val dt = SystemClock.uptimeMillis() - downTimeMs
                        if (dt < 360L && abs(ev.y - downY) < 18f * density) {
                            val (exact, lagMs) = TactilePusherView.computeHardwareCompensatedTiming(ev)
                            onPusherPressImpact(0.018f)
                            onPrimaryToggle(exact, lagMs)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun applySettingsToUi() {
        val s = app.settingsStore.current
        rootFrame.setBackgroundColor(s.backgroundColor)
        surfaceView.applySettings(s)
        pusherView.update(s, app.engine.currentState(), app.engine.currentMode())
        pusherView.requestLayout()

        val desiredOrientation = when (s.orientationLock) {
            OrientationLock.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            OrientationLock.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            OrientationLock.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (requestedOrientation != desiredOrientation) {
            requestedOrientation = desiredOrientation
        }

        refreshModeTabs()
        applyInsetsPadding()
        applyResponsiveLayout()
        syncUiState(app.engine.snapshot())
        ensurePusherLoop()
    }

    private fun applyInsetsPadding() {
        val s = app.settingsStore.current
        val extraBottom = UiKit.dp(this, (12 + s.bottomThumbOffsetDp).toFloat()).coerceAtLeast(0)
        mainColumn.setPadding(
            insetLeft,
            insetTop + UiKit.dp(this, 4f),
            insetRight,
            insetBottom + extraBottom
        )
    }

    private fun applyResponsiveLayout() {
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val topPadV = if (isLandscape) UiKit.dp(this, 2f) else UiKit.dp(this, 6f)
        topBar.setPadding(UiKit.dp(this, 14f), topPadV, UiKit.dp(this, 14f), topPadV)
    }

    private fun refreshModeTabs() {
        val currentMode = app.engine.currentMode()
        val accent = app.settingsStore.current.activeAccentColor
        for ((mode, tv) in modeTabs) {
            val active = (mode == currentMode)
            tv.setTextColor(if (active) accent else 0x55FFFFFF)
            tv.background = if (active) {
                UiKit.roundedBox(this, 0x14FFFFFF, (0x66 shl 24) or (accent and 0x00FFFFFF), 14f, 1f)
            } else null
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
        surfaceView.recordTouchLatencyMs(touchLagMs)
        app.engine.toggleStartPause(exactElapsedNanos)
        ensurePusherLoop()
    }

    override fun onSecondaryLap(exactElapsedNanos: Long, touchLagMs: Float) {
        displayGuard.recordUserInteraction()
        surfaceView.recordTouchLatencyMs(touchLagMs)
        val lap = app.engine.recordLap(exactElapsedNanos)
        if (lap != null) {
            surfaceView.triggerChronoPulse()
        }
        ensurePusherLoop()
    }

    override fun onReset(exactElapsedNanos: Long, touchLagMs: Float) {
        displayGuard.recordUserInteraction()
        surfaceView.recordTouchLatencyMs(touchLagMs)
        val ok = app.engine.reset(exactElapsedNanos)
        if (!ok && app.engine.currentState() == RunState.RUNNING) {
            Toast.makeText(this, "計測中はリセットできません（STOP後にリセット）", Toast.LENGTH_SHORT).show()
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
                syncUiState(snapshot)
                ensurePusherLoop()
            }
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        if (event == ChronoEvent.MILESTONE || event == ChronoEvent.PHASE_CHANGE ||
            event == ChronoEvent.FINISHED || event == ChronoEvent.LAP
        ) {
            surfaceView.triggerChronoPulse()
        }
    }

    // --- Tracked Dialogs (BUG-17 safe lifecycle) ---

    private fun openTrackedDialog(dialog: Dialog) {
        try {
            activeDialog?.dismiss()
        } catch (_: Throwable) {
        }
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) activeDialog = null
            if (openLapDialog === dialog) openLapDialog = null
        }
        dialog.show()
    }

    private fun openLapAnalysisSheet() {
        val dlg = LapAnalysisDialog(this, app)
        openLapDialog = dlg
        openTrackedDialog(dlg)
    }

    private fun openTimeAdjustSheet() {
        openTrackedDialog(TimeAdjustDialog(this, app) { applySettingsToUi() })
    }

    private fun openSettingsSheet() {
        openTrackedDialog(
            SettingsDialog(
                context = this,
                app = app,
                onRequestNotificationPermission = {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                },
                onOpenLiveUpdatesSettings = { openLiveUpdatesPromotionSettings() },
                onToggleFloatingOverlay = { enable -> toggleFloatingOverlayWithPermissionCheck(enable) },
                onOpenBatteryOptimization = { openHyperOsBatterySettings() },
                onSettingsApplied = { applySettingsToUi() }
            )
        )
    }

    private fun toggleFloatingOverlayWithPermissionCheck(enable: Boolean) {
        if (!enable) {
            app.toggleFloatingOverlay(false)
            Toast.makeText(this, "フローティング小窓を閉じました", Toast.LENGTH_SHORT).show()
            return
        }
        if (Settings.canDrawOverlays(this)) {
            app.toggleFloatingOverlay(true)
            Toast.makeText(this, "フローティング小窓を起動しました（長押しで調整・終了）", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "「他のアプリの上に重ねて表示」を許可してください", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
            }
        }
    }

    private fun openLiveUpdatesPromotionSettings() {
        if (!ChronoForegroundService.hasNotificationPermission(this)) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            return
        }
        try {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        } catch (_: Throwable) {
            try {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun openHyperOsBatterySettings() {
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIF && ChronoForegroundService.hasNotificationPermission(this)) {
            val snap = app.engine.snapshot()
            if (snap.state == RunState.RUNNING || snap.state == RunState.PAUSED) {
                ChronoForegroundService.sync(this)
            }
            Toast.makeText(this, "Live Updates 通知が有効になりました", Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REQ_NOTIF = 9001
    }
}
