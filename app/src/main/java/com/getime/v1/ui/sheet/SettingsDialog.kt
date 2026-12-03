package com.getime.v1.ui.sheet

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.*
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.ui.MainActivity
import com.getime.v1.ui.view.ChronoDialView
import com.getime.v1.ui.view.ColorPickerView
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Simplified 3-tab Braun Precision Studio.
 * Fixes UI-031..UI-043, OS-25, OS-61, OS-66:
 * - Opaque Theme.Getime.Sheet + dynamic WindowInsets padding (status/nav/cutout/IME)
 * - Circular 60-tick Swiss ring preview (forceCircularMode=true) with landscape side-by-side split
 * - Preserves scrollY on accordion & color changes; resets scroll only on tab switch
 * - Confirmation dialog before resetting all settings + engine/service sync
 * - Custom color picker preserves hexInput cursor, re-tints header/tabs cleanly, flushes prefs on dismiss
 * - System tab dynamically refreshes notification/Live Updates/overlay status via refreshSystemStatus()
 *   and offers direct permission grant button when POST_NOTIFICATIONS is missing
 * - Only invokes onSettingsApplied() on actual mutations (not on open/tab/accordion)
 * - Dims disabled haptic sub-controls & guides test button when haptics OFF or 0%; clarifies Auto-dim dependency
 * - Pins Locale.US on String.format() & explains large-screen orientation lock override (Android 16/17)
 */
class SettingsDialog(
    context: Context,
    private val app: GetimeApp,
    private val onRequestNotificationPermission: () -> Unit,
    private val onOpenLiveUpdatesSettings: () -> Unit,
    private val onToggleFloatingOverlay: (Boolean) -> Boolean,
    private val onOpenBatteryOptimization: () -> Unit,
    private val onSettingsApplied: () -> Unit
) : Dialog(context, R.style.Theme_Getime_Sheet) {

    private enum class Tab(val label: String) {
        VISUAL("見た目"),
        CONTROL("操作・触覚"),
        SYSTEM("システム")
    }

    private var currentTab: Tab = Tab.VISUAL
    private var showAdvancedVisual = false
    private var showAdvancedControl = false
    private var showAdvancedSystem = false
    private var isLandscapeLayout = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var bodyContainer: LinearLayout
    private lateinit var previewBox: FrameLayout
    private lateinit var rightPane: LinearLayout
    private lateinit var previewDial: ChronoDialView
    private lateinit var scrollView: ScrollView
    private lateinit var scrollContent: LinearLayout
    private lateinit var headerTitleTv: TextView
    private lateinit var doneBtn: TextView
    private val tabViews = mutableMapOf<Tab, TextView>()

    private var activeConfirmDialog: AlertDialog? = null

    private val demoSnapshot = ChronoSnapshot(
        mode = AppMode.STOPWATCH,
        state = RunState.RUNNING,
        displayNanos = 84_387_412_000L,
        totalElapsedNanos = 84_387_412_000L,
        currentLapNanos = 19_215_000_000L,
        downtimeNanos = 0L,
        prestartRemainingNanos = 0L,
        dialProgressFraction = 24.387f / 60f,
        laps = listOf(
            LapRecord(1, 31_120_000_000L, 31_120_000_000L, null),
            LapRecord(2, 65_172_000_000L, 34_052_000_000L, 2_932_000_000L)
        ),
        intervalPhase = IntervalPhase.WORK,
        intervalCurrentSet = 1,
        intervalTotalSets = 8,
        isOvertime = false
    )

    init {
        buildRoot()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        (context as? MainActivity)?.notifyUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.isNavigationBarContrastEnforced = false
        updateResponsiveOrientation()
    }

    override fun onStop() {
        dismissChildDialog()
        app.settingsStore.flush(sync = false)
        super.onStop()
    }

    override fun dismiss() {
        dismissChildDialog()
        app.settingsStore.flush(sync = false)
        super.dismiss()
    }

    private fun dismissChildDialog() {
        try {
            activeConfirmDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeConfirmDialog = null
    }

    /**
     * Called from MainActivity on permission return or overlay status change (UI-038).
     */
    fun refreshSystemStatus() {
        if (currentTab == Tab.SYSTEM && ::scrollContent.isInitialized) {
            rebuildTabContent(preserveScroll = true)
        }
    }

    private fun buildRoot() {
        rootLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
                val land = (r - l) > (b - t)
                if (land != isLandscapeLayout) {
                    applyBodyOrientation(land)
                }
            }
        }
        UiKit.applySheetWindowInsets(rootLayout, baseLeftDp = 16f, baseTopDp = 10f, baseRightDp = 16f, baseBottomDp = 14f)

        // Top Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 10f))
        }
        headerTitleTv = TextView(context).apply {
            text = "STUDIO"
            textSize = 12.5f
            letterSpacing = 0.18f
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(headerTitleTv)
        header.addView(UiKit.pillButton(context, app, "初期化", false, UiKit.TEXT_SECONDARY) {
            showResetConfirmDialog()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 8f)
            }
        })
        doneBtn = UiKit.pillButton(context, app, "完了", true, app.settingsStore.current.activeAccentColor) {
            dismiss()
        }
        header.addView(doneBtn)
        rootLayout.addView(header)

        // Responsive body (Portrait: vertical stacked, Landscape: horizontal split, UI-034/UI-043)
        bodyContainer = LinearLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // Sticky live circular 60-tick preview (UI-032)
        previewBox = FrameLayout(context).apply {
            background = UiKit.roundedBox(context, Color.BLACK, UiKit.BORDER_HAIRLINE, 16f)
        }
        previewDial = ChronoDialView(context, app.fontManager).apply {
            forceCircularMode = true
            drawSettingsBackground = false
        }
        previewBox.addView(
            previewDial,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        rightPane = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Clean 3-tab segmented bar
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 14f)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 4f), UiKit.dp(context, 4f), UiKit.dp(context, 4f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 10f) }
        }
        for (tab in Tab.entries) {
            val tv = TextView(context).apply {
                text = tab.label
                textSize = 12f
                gravity = Gravity.CENTER
                minHeight = UiKit.dp(context, 40f)
                setPadding(0, UiKit.dp(context, 8f), 0, UiKit.dp(context, 8f))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentTab != tab) {
                        currentTab = tab
                        app.hapticEngine.playUiTick(app.settingsStore.current)
                        refreshPreviewVisuals()
                        rebuildTabContent(preserveScroll = false)
                    }
                }
            }
            tabViews[tab] = tv
            tabBar.addView(tv)
        }
        rightPane.addView(tabBar)

        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 20f))
        }
        scrollView.addView(scrollContent)
        rightPane.addView(scrollView)

        bodyContainer.addView(previewBox)
        bodyContainer.addView(rightPane)
        rootLayout.addView(bodyContainer)

        setContentView(rootLayout)
        updateResponsiveOrientation()
        refreshPreviewVisuals()
        rebuildTabContent(preserveScroll = false)
    }

    private fun updateResponsiveOrientation() {
        val land = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        applyBodyOrientation(land)
    }

    private fun applyBodyOrientation(landscape: Boolean) {
        isLandscapeLayout = landscape
        if (landscape) {
            bodyContainer.orientation = LinearLayout.HORIZONTAL
            previewBox.layoutParams = LinearLayout.LayoutParams(
                UiKit.dp(context, 190f),
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { marginEnd = UiKit.dp(context, 12f) }
            rightPane.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        } else {
            bodyContainer.orientation = LinearLayout.VERTICAL
            previewBox.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(context, 168f)
            ).apply { bottomMargin = UiKit.dp(context, 10f) }
            rightPane.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
    }

    /**
     * UI-035: Confirmation before wiping all 42 settings + full engine/service sync.
     */
    private fun showResetConfirmDialog() {
        dismissChildDialog()
        activeConfirmDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("設定を初期化しますか？")
            .setMessage("外観・触覚・システム設定をすべてデフォルト値に戻します（履歴データは消えません）。")
            .setPositiveButton("初期化する") { _, _ ->
                app.settingsStore.update { AppSettings() }
                app.settingsStore.flush(sync = false)
                app.engine.syncModeConfigFromSettings()
                app.reconcileLiveUpdateService(allowFgsStart = true)
                refreshPreviewVisuals()
                rebuildTabContent(preserveScroll = false)
                onSettingsApplied()
                Toast.makeText(context, "デフォルトに戻しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    /**
     * UI-039: Refreshes preview, header, and tab accent visuals WITHOUT redundantly firing onSettingsApplied().
     */
    private fun refreshPreviewVisuals() {
        val s = app.settingsStore.current
        val accent = s.activeAccentColor
        headerTitleTv.setTextColor(accent)
        doneBtn.background = UiKit.rippleRoundedBox(context, accent, accent, 20f)
        doneBtn.setTextColor(if (UiKit.isLight(accent)) Color.BLACK else Color.WHITE)

        val lightAccent = UiKit.isLight(accent)
        for ((tab, tv) in tabViews) {
            val sel = (tab == currentTab)
            tv.isSelected = sel
            tv.typeface = app.fontManager.uiRegular(if (sel) 600 else 450)
            tv.setTextColor(if (sel) (if (lightAccent) Color.BLACK else Color.WHITE) else UiKit.TEXT_SECONDARY)
            tv.background = if (sel) UiKit.roundedBox(context, accent, accent, 10f, 0f) else null
        }

        previewBox.background = UiKit.roundedBox(context, s.backgroundColor, UiKit.BORDER_HAIRLINE, 16f)
        previewDial.setSettings(s)
        previewDial.updatePreview(demoSnapshot)
    }

    private fun applyVisualMutation() {
        refreshPreviewVisuals()
        onSettingsApplied()
    }

    /**
     * UI-033: Preserves scroll position on same-tab accordion/preset updates, resets to top on tab switches.
     */
    private fun rebuildTabContent(preserveScroll: Boolean) {
        val savedScrollY = if (preserveScroll) scrollView.scrollY else 0
        val s = app.settingsStore.current
        val accent = s.activeAccentColor
        scrollContent.removeAllViews()

        when (currentTab) {
            Tab.VISUAL -> buildVisualTab(s, accent)
            Tab.CONTROL -> buildControlTab(s, accent)
            Tab.SYSTEM -> buildSystemTab(s, accent)
        }

        scrollView.post {
            scrollView.scrollTo(0, if (preserveScroll) savedScrollY else 0)
        }
    }

    private fun accordionButton(label: String, expanded: Boolean, accent: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = if (expanded) "▾  $label" else "▸  $label"
            textSize = 11.5f
            letterSpacing = 0.06f
            minHeight = UiKit.dp(context, 44f)
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(accent)
            typeface = app.fontManager.mono(600)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 10f), UiKit.dp(context, 4f), UiKit.dp(context, 10f))
            setOnClickListener {
                onClick()
                app.hapticEngine.playUiTick(app.settingsStore.current)
            }
        }
    }

    private fun buildVisualTab(s: AppSettings, accent: Int) {
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "アクセントカラー",
                AccentPreset.entries.map { it to it.jpLabel },
                s.accentPreset, accent
            ) { preset ->
                app.settingsStore.update { it.copy(accentPreset = preset) }
                applyVisualMutation()
                rebuildTabContent(preserveScroll = true)
            }
        )

        if (s.accentPreset == AccentPreset.CUSTOM) {
            buildCustomColorPicker(s)
        }

        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "フォント",
                FontChoice.entries.map { it to it.jpLabel },
                s.fontChoice, accent
            ) { choice ->
                app.settingsStore.update { it.copy(fontChoice = choice) }
                applyVisualMutation()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "文字の太さ", { "$it" }, 100, 900, s.fontWeight, accent) { w ->
                app.settingsStore.update { it.copy(fontWeight = w) }
                applyVisualMutation()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "表示桁数",
                PrecisionMode.entries.map { it to it.jpLabel },
                s.precisionMode, accent
            ) { prec ->
                app.settingsStore.update { it.copy(precisionMode = prec) }
                applyVisualMutation()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "時計グラフィック (60秒リング)", null, s.showChronoRing, accent) { on ->
                app.settingsStore.update { it.copy(showChronoRing = on) }
                applyVisualMutation()
            }
        )

        scrollContent.addView(accordionButton("詳細デザイン設定", showAdvancedVisual, accent) {
            showAdvancedVisual = !showAdvancedVisual
            rebuildTabContent(preserveScroll = true)
        })
        if (showAdvancedVisual) {
            scrollContent.addView(
                UiKit.sliderRow(context, app, "数字サイズ倍率", { "${it}%" }, 65, 145, (s.timeScale * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(timeScale = pct / 100f) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "小数点サイズ比", { "${it}%" }, 28, 88, (s.decimalScaleRatio * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(decimalScaleRatio = pct / 100f) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "小数点の輝度", { "${it}%" }, 20, 100, (s.secondaryTextAlpha * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(secondaryTextAlpha = pct / 100f) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "字間", { String.format(Locale.US, "%+.2f", it / 100f) }, -6, 12, (s.letterSpacingEm * 100f).roundToInt(), accent) { v ->
                    app.settingsStore.update { it.copy(letterSpacingEm = v / 100f) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "時間・日数表記",
                    HourDisplayMode.entries.map { it to it.jpLabel },
                    s.hourDisplayMode, accent
                ) { hm ->
                    app.settingsStore.update { it.copy(hourDisplayMode = hm) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "リング上にラップ打刻点を表示", null, s.showLapMarkersOnRing, accent) { on ->
                    app.settingsStore.update { it.copy(showLapMarkersOnRing = on) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "秒以上の縦ロール遷移", null, s.digitRollTransition, accent) { on ->
                    app.settingsStore.update { it.copy(digitRollTransition = on) }
                    applyVisualMutation()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "HUD ミラー反転", "鏡・フロントガラス反射用", s.hudMirrorMode, accent) { on ->
                    app.settingsStore.update { it.copy(hudMirrorMode = on) }
                    applyVisualMutation()
                }
            )
        }
    }

    private fun buildControlTab(s: AppSettings, accent: Int) {
        val hapticSubAlpha = if (s.hapticsEnabled) 1f else 0.45f

        scrollContent.addView(
            UiKit.toggleRow(context, app, "X軸リニアモーター触覚", "機械式プッシャーの精密クリック感", s.hapticsEnabled, accent) { on ->
                app.settingsStore.update { it.copy(hapticsEnabled = on) }
                rebuildTabContent(preserveScroll = true)
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "触覚キャラクター",
                HapticProfile.entries.map { it to it.jpLabel },
                s.hapticProfile, accent,
                playHaptic = false // UI-023: profile preview plays its own signature vibration
            ) { prof ->
                val updated = app.settingsStore.update { it.copy(hapticProfile = prof) }
                app.hapticEngine.playStartStop(updated, isStarting = true)
            }.apply { alpha = hapticSubAlpha }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "触覚の強さ", { "${it}%" }, 0, 100, (s.hapticIntensity * 100f).roundToInt(), accent) { pct ->
                app.settingsStore.update { it.copy(hapticIntensity = pct / 100f) }
            }.apply { alpha = hapticSubAlpha }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "2段階リリース触覚 (バネ戻り)", "指を離した瞬間にも微細クリックを返す", s.hapticOnRelease, accent) { on ->
                app.settingsStore.update { it.copy(hapticOnRelease = on) }
            }.apply { alpha = hapticSubAlpha }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "480Hz タッチ発火タイミング",
                TouchTriggerMode.entries.map { it to it.jpLabel },
                s.touchTriggerMode, accent
            ) { mode ->
                app.settingsStore.update { it.copy(touchTriggerMode = mode) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.pillButton(context, app, "触覚をテストする", false, accent, playHaptic = false) {
                val cur = app.settingsStore.current
                // UI-040: Inform user clearly if haptics are muted/disabled
                if (!cur.hapticsEnabled) {
                    Toast.makeText(context, "触覚がOFFになっています（上のスイッチをONにしてください）", Toast.LENGTH_SHORT).show()
                } else if (cur.hapticIntensity < 0.005f) {
                    Toast.makeText(context, "触覚の強さが 0% です", Toast.LENGTH_SHORT).show()
                } else {
                    app.hapticEngine.playStartStop(cur, isStarting = true)
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 6f)
                }
            }
        )

        scrollContent.addView(accordionButton("詳細操作・ボタン・物理キー", showAdvancedControl, accent) {
            showAdvancedControl = !showAdvancedControl
            rebuildTabContent(preserveScroll = true)
        })
        if (showAdvancedControl) {
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "ボタンレイアウト",
                    ButtonLayoutMode.entries.map { it to it.jpLabel },
                    s.buttonLayoutMode, accent
                ) { layout ->
                    app.settingsStore.update { it.copy(buttonLayoutMode = layout) }
                    onSettingsApplied()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "ボタン左右反転 (左利き)", null, s.swapButtonsLeftRight, accent) { on ->
                    app.settingsStore.update { it.copy(swapButtonsLeftRight = on) }
                    onSettingsApplied()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "親指ゾーン高さオフセット", { "${it}dp" }, -24, 68, s.bottomThumbOffsetDp, accent) { dpVal ->
                    app.settingsStore.update { it.copy(bottomThumbOffsetDp = dpVal) }
                    onSettingsApplied()
                }
            )
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "音量＋ ボタン",
                    VolumeKeyAction.entries.map { it to it.jpLabel },
                    s.volumeUpAction, accent
                ) { act -> app.settingsStore.update { it.copy(volumeUpAction = act) } }
            )
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "音量− ボタン",
                    VolumeKeyAction.entries.map { it to it.jpLabel },
                    s.volumeDownAction, accent
                ) { act -> app.settingsStore.update { it.copy(volumeDownAction = act) } }
            )
            val isLargeScreen = context.resources.configuration.smallestScreenWidthDp >= 600
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "画面向きロック",
                    OrientationLock.entries.map { it to it.jpLabel },
                    s.orientationLock, accent,
                    subtitle = if (isLargeScreen) "※大画面/マルチウィンドウ時は Android 16/17 仕様によりOS設定が優先されます" else null
                ) { lock ->
                    app.settingsStore.update { it.copy(orientationLock = lock) }
                    onSettingsApplied()
                }
            )
        }
    }

    private fun buildSystemTab(s: AppSettings, accent: Int) {
        val notifGranted = ChronoForegroundService.hasNotificationPermission(context)
        val livePromoted = ChronoForegroundService.canPostLiveUpdates(context)

        // OS-25: Explicit permission grant CTA when POST_NOTIFICATIONS is not yet granted
        if (!notifGranted) {
            scrollContent.addView(
                UiKit.pillButton(context, app, "通知権限を許可して Live Updates を有効化", true, accent) {
                    onRequestNotificationPermission()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(context, 8f)
                    }
                }
            )
        }

        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "Live Updates & Hyper Island",
                when {
                    !notifGranted -> "通知権限が未許可です（上のボタンで許可）"
                    livePromoted -> "昇格済み (Android 17 MetricStyle対応)"
                    else -> "通知許可済み（バックグラウンド計測通知）"
                },
                s.liveUpdatesEnabled, accent
            ) { on ->
                app.settingsStore.update { it.copy(liveUpdatesEnabled = on) }
                if (on) {
                    if (!ChronoForegroundService.hasNotificationPermission(context)) {
                        onRequestNotificationPermission()
                    } else {
                        // UI-037: Immediately restart FGS if active/paused when toggling Live Updates back ON
                        app.reconcileLiveUpdateService(allowFgsStart = true)
                    }
                } else {
                    ChronoForegroundService.stop(context)
                }
            }
        )

        // UI-021 & UI-038: Controlled overlay switch reflects actual launch outcome (doesn't fake ON if permission needed)
        scrollContent.addView(
            UiKit.toggleRowControlled(
                context, app,
                "フローティング小窓",
                "他アプリ上に純黒半透明ピルを表示",
                app.isFloatingOverlayRunning(), accent
            ) { on ->
                onToggleFloatingOverlay(on)
            }.view
        )

        scrollContent.addView(
            UiKit.toggleRow(context, app, "計測中は画面を常時点灯", null, s.keepScreenOnWhileRunning, accent) { on ->
                app.settingsStore.update { it.copy(keepScreenOnWhileRunning = on) }
                onSettingsApplied()
                rebuildTabContent(preserveScroll = true)
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "パフォーマンス実測 HUD",
                "FPS / フレーム描画μs / タッチ遅延ms を盤面下に極小表示",
                s.showPerfHud, accent
            ) { on ->
                app.settingsStore.update { it.copy(showPerfHud = on) }
                onSettingsApplied()
            }
        )

        scrollContent.addView(accordionButton("詳細OS連携・AMOLED保護", showAdvancedSystem, accent) {
            showAdvancedSystem = !showAdvancedSystem
            rebuildTabContent(preserveScroll = true)
        })
        if (showAdvancedSystem) {
            scrollContent.addView(
                UiKit.toggleRow(context, app, "リセット・モード切替時に自動履歴保存", null, s.autoArchiveOnReset, accent) { on ->
                    app.settingsStore.update { it.copy(autoArchiveOnReset = on) }
                }
            )
            // UI-041: Clearly indicate Auto-Dim requires Keep Screen On
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "無操作時の自動輝度ディム",
                    listOf(0 to "OFF", 60 to "1分", 180 to "3分", 300 to "5分"),
                    s.autoDimAfterSeconds, accent,
                    subtitle = if (s.keepScreenOnWhileRunning) "常時点灯中の無操作で自動減光" else "※「計測中は画面を常時点灯」ON時に動作します"
                ) { sec ->
                    app.settingsStore.update { it.copy(autoDimAfterSeconds = sec) }
                    onSettingsApplied()
                }.apply { alpha = if (s.keepScreenOnWhileRunning) 1f else 0.55f }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "AMOLED 焼付き防止ピクセルシフト", null, s.amoledPixelShift, accent) { on ->
                    app.settingsStore.update { it.copy(amoledPixelShift = on) }
                    onSettingsApplied()
                }
            )
            scrollContent.addView(
                UiKit.pillButton(context, app, "Live Updates 昇格設定を開く", false, accent) {
                    onOpenLiveUpdatesSettings()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(context, 7f)
                    }
                }
            )
            scrollContent.addView(
                UiKit.pillButton(context, app, "HyperOS 省電力制限の除外設定を開く", false, accent) {
                    onOpenBatteryOptimization()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(context, 10f)
                    }
                }
            )
        }

        scrollContent.addView(TextView(context).apply {
            text = "GETIME V1 (v2.1.0) · Android 17.2 API · 120Hz HW Surface · 0-Net"
            textSize = 9.5f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.mono(450)
            setPadding(0, UiKit.dp(context, 14f), 0, UiKit.dp(context, 4f))
        })
    }

    private fun buildCustomColorPicker(s: AppSettings) {
        val pickerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            setPadding(UiKit.dp(context, 12f), UiKit.dp(context, 12f), UiKit.dp(context, 12f), UiKit.dp(context, 12f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 8f)
            }
        }
        var updatingFromPicker = false
        val hexInput = UiKit.darkEditText(
            context, app, "#FF5500",
            String.format(Locale.US, "#%06X", 0xFFFFFF and s.customAccentColor),
            maxLength = 7
        )
        val colorPicker = ColorPickerView(context).apply {
            setColor(s.customAccentColor)
            onColorChanged = { col ->
                app.settingsStore.update { it.copy(customAccentColor = col, accentPreset = AccentPreset.CUSTOM) }
                val hexStr = String.format(Locale.US, "#%06X", 0xFFFFFF and col)
                if (hexInput.text.toString().uppercase(Locale.US) != hexStr) {
                    updatingFromPicker = true
                    hexInput.setText(hexStr)
                    hexInput.setSelection(hexStr.length)
                    updatingFromPicker = false
                }
                applyVisualMutation()
            }
        }
        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun onTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun afterTextChanged(e: Editable?) {
                if (updatingFromPicker) return
                val raw = e?.toString()?.trim() ?: return
                if (raw.length == 7 && raw.startsWith("#")) {
                    try {
                        val parsed = Color.parseColor(raw) or 0xFF000000.toInt()
                        if (parsed != app.settingsStore.current.customAccentColor) {
                            app.settingsStore.update { it.copy(customAccentColor = parsed, accentPreset = AccentPreset.CUSTOM) }
                            colorPicker.setColor(parsed)
                            applyVisualMutation()
                        }
                    } catch (_: IllegalArgumentException) {
                    }
                }
            }
        })
        pickerBox.addView(colorPicker)
        pickerBox.addView(hexInput.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = UiKit.dp(context, 10f)
            }
        })
        scrollContent.addView(pickerBox)
    }
}
