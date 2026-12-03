package com.getime.v1.ui

import android.Manifest
import android.app.Activity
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
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.getime.v1.GetimeApp
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.hardware.DisplayGuard
import com.getime.v1.model.*
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.ui.sheet.HistoryDialog
import com.getime.v1.ui.sheet.LapAnalysisDialog
import com.getime.v1.ui.sheet.SettingsDialog
import com.getime.v1.ui.sheet.TimeAdjustDialog
import com.getime.v1.ui.sheet.UiKit
import com.getime.v1.ui.view.ChronoDialView
import com.getime.v1.ui.view.TactilePusherView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * GETIME V1 Main Activity.
 * - Pure Android 16/17+ Platform Activity (zero AppCompat/Compose bloat -> ultra-fast cold start)
 * - Zero permission popups on initial launch (Q41-A)
 * - 120Hz Choreographer synchronized rendering when active, 0 FPS idle CPU sleep
 * - 480Hz hardware-timestamped ACTION_DOWN zero-latency triggers strictly on pushers,
 *   plus upward swipe on open dial space for Lap Analysis Sheet (Q37-A)
 * - Physical Volume Up/Down triggers (Q10-A), Adaptive Portrait/Giant Landscape, HUD Mirror
 */
class MainActivity : Activity(), ChronoListener, TactilePusherView.ActionCallbacks {

    private lateinit var app: GetimeApp
    private lateinit var displayGuard: DisplayGuard

    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var dialContainer: FrameLayout
    private lateinit var dialView: ChronoDialView
    private lateinit var miniLapStrip: LinearLayout
    private lateinit var miniLapText: TextView
    private lateinit var miniLapCount: TextView
    private lateinit var pusherContainer: FrameLayout
    private lateinit var pusherView: TactilePusherView

    private val modeTabs = mutableMapOf<AppMode, TextView>()
    private var openLapDialog: LapAnalysisDialog? = null

    private val choreographer = Choreographer.getInstance()
    private var frameLoopRunning = false
    private var lastFrameNanos = 0L

    private var insetTop = 0
    private var insetBottom = 0
    private var insetLeft = 0
    private var insetRight = 0

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopRunning) return
            val dt = if (lastFrameNanos == 0L) 1f / 120f
            else ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameTimeNanos

            val settings = app.settingsStore.current
            val snap = app.engine.tick()
            displayGuard.update(settings, snap.state)
            val (sx, sy) = displayGuard.pixelShiftOffset(settings, snap.state)

            val dialNeedsMore = dialView.updateState(snap, sx, sy, dt)
            val pusherNeedsMore = pusherView.stepAnimation(dt)

            if (dialNeedsMore || pusherNeedsMore || snap.state == RunState.RUNNING || snap.state == RunState.PRESTART) {
                choreographer.postFrameCallback(this)
            } else {
                frameLoopRunning = false
                lastFrameNanos = 0L
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = GetimeApp.get(this)
        displayGuard = DisplayGuard(this)

        configureEdgeToEdgeWindow()
        buildLayout()
        applySettingsToUi()
    }

    override fun onResume() {
        super.onResume()
        app.isActivityInForeground = true
        app.engine.addListener(this)
        displayGuard.recordUserInteraction()
        applySettingsToUi()
        val snap = app.engine.tick()
        syncUiImmediate(snap)
        ensureFrameLoop()
    }

    override fun onPause() {
        app.isActivityInForeground = false
        stopFrameLoop()
        app.engine.removeListener(this)
        displayGuard.restoreBrightness()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyResponsiveLayout()
        dialView.invalidate()
        pusherView.requestLayout()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::displayGuard.isInitialized) {
            displayGuard.recordUserInteraction()
        }
    }

    /**
     * Q10-A: Physical Volume Up / Down hardware triggers (zero sensor drain, blind operation).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val settings = app.settingsStore.current
            val action = if (code == KeyEvent.KEYCODE_VOLUME_UP) settings.volumeUpAction else settings.volumeDownAction
            if (action != VolumeKeyAction.NONE) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    val nowNanos = SystemClock.elapsedRealtimeNanos()
                    displayGuard.recordUserInteraction()
                    when (action) {
                        VolumeKeyAction.START_STOP -> onPrimaryToggle(nowNanos)
                        VolumeKeyAction.LAP -> onSecondaryLap(nowNanos)
                        VolumeKeyAction.NONE -> {}
                    }
                }
                return true // Consume so system volume slider does not obstruct chronometer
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

        // Top ultra-minimal industrial bar: Mode switch (left) + micro actions (right)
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
                    ensureFrameLoop()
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
        topBar.addView(microAction("履歴") { HistoryDialog(this, app).show() })
        topBar.addView(microAction("小窓") { toggleFloatingOverlayWithPermissionCheck(!app.isFloatingOverlayRunning()) })
        topBar.addView(microAction("設定") { openSettingsSheet() })

        // Center 120Hz Chronograph Dial Canvas
        dialContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        dialView = ChronoDialView(this, app.fontManager)
        dialContainer.addView(
            dialView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        attachDialGestures()

        // Minimal 1-line latest lap preview strip (hidden when 0 laps -> pure minimalist canvas)
        miniLapStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = UiKit.roundedBox(this@MainActivity, 0xFF0B0B0B.toInt(), 0x22FFFFFF, 22f)
            setPadding(UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 7f), UiKit.dp(this@MainActivity, 14f), UiKit.dp(this@MainActivity, 7f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiKit.dp(this@MainActivity, 8f)
            }
            setOnClickListener {
                app.hapticEngine.playUiTick(app.settingsStore.current)
                openLapAnalysisSheet()
            }
        }
        miniLapText = TextView(this).apply {
            textSize = 11.5f
            setTextColor(0xCCFFFFFF.toInt())
            typeface = app.fontManager.mono(500)
            fontFeatureSettings = "tnum"
        }
        miniLapCount = TextView(this).apply {
            textSize = 10.5f
            setTextColor(0xFFFF5500.toInt())
            typeface = app.fontManager.mono(600)
            setPadding(UiKit.dp(this@MainActivity, 10f), 0, 0, 0)
        }
        miniLapStrip.addView(miniLapText)
        miniLapStrip.addView(miniLapCount)

        // Bottom ergonomic pusher area (Q9-A thumb offset + Q36-C morphing pushers)
        pusherContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        pusherView = TactilePusherView(this, app.fontManager).apply {
            callbacks = this@MainActivity
            onNeedAnimationFrame = { ensureFrameLoop() }
        }
        pusherContainer.addView(
            pusherView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        mainColumn.addView(topBar)
        mainColumn.addView(dialContainer)
        mainColumn.addView(miniLapStrip)
        mainColumn.addView(pusherContainer)

        rootFrame.addView(
            mainColumn,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        setContentView(rootFrame)
    }

    /**
     * Q37-A: Open dial area handles upward swipe for Lap Analysis Sheet & long press for Time Adjust,
     * and supports fullscreen 0ms tap when ButtonLayoutMode.FULLSCREEN_TAP is selected.
     */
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

        dialView.setOnTouchListener { v, ev ->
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
                        val exact = TactilePusherView.computeHardwareCompensatedElapsedNanos(ev)
                        onPrimaryToggle(exact)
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
                            val exact = TactilePusherView.computeHardwareCompensatedElapsedNanos(ev)
                            onPrimaryToggle(exact)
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
        dialView.setSettings(s)
        pusherView.update(s, app.engine.currentState(), app.engine.currentMode())
        pusherView.requestLayout()

        // Apply orientation lock (Q12-A)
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
        syncUiImmediate(app.engine.snapshot())
        ensureFrameLoop()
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

    private fun syncUiImmediate(snap: ChronoSnapshot) {
        val s = app.settingsStore.current
        dialView.updateState(snap, 0f, 0f, 1f / 120f)
        pusherView.update(s, snap.state, snap.mode)
        displayGuard.update(s, snap.state)

        // Update 1-line minimal lap preview strip
        if (snap.mode == AppMode.STOPWATCH && snap.laps.isNotEmpty()) {
            val latest = snap.laps.last()
            val prec = if (s.precisionMode == PrecisionMode.SECONDS) PrecisionMode.SECONDS else PrecisionMode.HUNDREDTHS
            val delta = latest.deltaFromPrevNanos?.let { "  (${TimeFormatter.formatDelta(it, prec)})" } ?: ""
            miniLapText.text = "#${latest.index.toString().padStart(2, '0')}  ${TimeFormatter.formatCompact(latest.lapNanos, prec)}$delta"
            miniLapCount.text = "▲ ${snap.laps.size}"
            miniLapCount.setTextColor(s.activeAccentColor)
            miniLapStrip.visibility = View.VISIBLE
        } else {
            miniLapStrip.visibility = View.GONE
        }

        openLapDialog?.takeIf { it.isShowing }?.refreshData()
    }

    private fun ensureFrameLoop() {
        if (!frameLoopRunning) {
            frameLoopRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun stopFrameLoop() {
        frameLoopRunning = false
        choreographer.removeFrameCallback(frameCallback)
    }

    // --- TactilePusherView.ActionCallbacks ---

    override fun onPrimaryToggle(exactElapsedNanos: Long) {
        displayGuard.recordUserInteraction()
        app.engine.toggleStartPause(exactElapsedNanos)
        ensureFrameLoop()
    }

    override fun onSecondaryLap(exactElapsedNanos: Long) {
        displayGuard.recordUserInteraction()
        val lap = app.engine.recordLap(exactElapsedNanos)
        if (lap != null) {
            dialView.triggerChronoPulse("LAP #${lap.index}")
            ensureFrameLoop()
        }
    }

    override fun onReset(exactElapsedNanos: Long) {
        displayGuard.recordUserInteraction()
        val ok = app.engine.reset(exactElapsedNanos)
        if (!ok) {
            Toast.makeText(this, "計測中はリセットできません（停止後にリセット）", Toast.LENGTH_SHORT).show()
        }
        ensureFrameLoop()
    }

    // --- ChronoListener ---

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        runOnUiThread {
            syncUiImmediate(snapshot)
            ensureFrameLoop()
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {
        runOnUiThread {
            when (event) {
                ChronoEvent.MILESTONE -> dialView.triggerChronoPulse("MARK $label")
                ChronoEvent.PHASE_CHANGE -> dialView.triggerChronoPulse(label)
                ChronoEvent.FINISHED -> dialView.triggerChronoPulse(label)
                ChronoEvent.LAP -> dialView.triggerChronoPulse("LAP $label")
                else -> {}
            }
            ensureFrameLoop()
        }
    }

    // --- Sheets & On-Demand OS Integrations (Q41-A: never asked at startup) ---

    private fun openLapAnalysisSheet() {
        val dlg = LapAnalysisDialog(this, app)
        openLapDialog = dlg
        dlg.setOnDismissListener { openLapDialog = null }
        dlg.show()
    }

    private fun openTimeAdjustSheet() {
        TimeAdjustDialog(this, app) {
            applySettingsToUi()
        }.show()
    }

    private fun openSettingsSheet() {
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
        ).show()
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
                startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                )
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
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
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
