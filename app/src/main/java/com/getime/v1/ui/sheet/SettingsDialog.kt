package com.getime.v1.ui.sheet

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.*
import com.getime.v1.system.ChronoForegroundService
import com.getime.v1.ui.view.ChronoDialView
import com.getime.v1.ui.view.ColorPickerView
import kotlin.math.roundToInt

/**
 * Simplified 3-tab Braun Precision Studio (4-A):
 * - Sticky live ChronoDialView preview at top
 * - Clean 3-tab segmented switcher: 見た目 / 操作・触覚 / システム
 * - Core daily settings immediately visible; fine-grained expert tuning tucked in clean collapsible accordions
 */
class SettingsDialog(
    context: Context,
    private val app: GetimeApp,
    private val onRequestNotificationPermission: () -> Unit,
    private val onOpenLiveUpdatesSettings: () -> Unit,
    private val onToggleFloatingOverlay: (Boolean) -> Unit,
    private val onOpenBatteryOptimization: () -> Unit,
    private val onSettingsApplied: () -> Unit
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    private enum class Tab(val label: String) {
        VISUAL("見た目"),
        CONTROL("操作・触覚"),
        SYSTEM("システム")
    }

    private var currentTab: Tab = Tab.VISUAL
    private var showAdvancedVisual = false
    private var showAdvancedControl = false
    private var showAdvancedSystem = false

    private lateinit var previewDial: ChronoDialView
    private lateinit var scrollContent: LinearLayout
    private lateinit var headerTitleTv: TextView
    private lateinit var doneBtn: TextView
    private val tabViews = mutableMapOf<Tab, TextView>()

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

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    private fun buildRoot() {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            setPadding(UiKit.dp(context, 16f), UiKit.dp(context, 38f), UiKit.dp(context, 16f), UiKit.dp(context, 16f))
        }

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
            app.settingsStore.update { AppSettings() }
            refreshAll()
            Toast.makeText(context, "デフォルトに戻しました", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 8f)
            }
        })
        doneBtn = UiKit.pillButton(context, app, "完了", true, app.settingsStore.current.activeAccentColor) {
            dismiss()
        }
        header.addView(doneBtn)
        root.addView(header)

        // Sticky live preview
        val previewBox = FrameLayout(context).apply {
            background = UiKit.roundedBox(context, Color.BLACK, UiKit.BORDER_HAIRLINE, 16f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(context, 136f)
            ).apply { bottomMargin = UiKit.dp(context, 12f) }
        }
        previewDial = ChronoDialView(context, app.fontManager)
        previewBox.addView(
            previewDial,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(previewBox)

        // Clean 3-tab segmented bar
        val tabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 14f)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 4f), UiKit.dp(context, 4f), UiKit.dp(context, 4f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 12f) }
        }
        for (tab in Tab.entries) {
            val tv = TextView(context).apply {
                text = tab.label
                textSize = 12f
                gravity = Gravity.CENTER
                setPadding(0, UiKit.dp(context, 8f), 0, UiKit.dp(context, 8f))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    if (currentTab != tab) {
                        currentTab = tab
                        app.hapticEngine.playUiTick(app.settingsStore.current)
                        refreshAll()
                    }
                }
            }
            tabViews[tab] = tv
            tabBar.addView(tv)
        }
        root.addView(tabBar)

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 20f))
        }
        scroll.addView(scrollContent)
        root.addView(scroll)

        setContentView(root)
        refreshAll()
    }

    private fun refreshPreviewOnly() {
        val s = app.settingsStore.current
        val accent = s.activeAccentColor
        headerTitleTv.setTextColor(accent)
        doneBtn.background = UiKit.roundedBox(context, accent, accent, 20f)
        doneBtn.setTextColor(if (UiKit.isLight(accent)) Color.BLACK else Color.WHITE)

        val lightAccent = UiKit.isLight(accent)
        for ((tab, tv) in tabViews) {
            val sel = (tab == currentTab)
            tv.typeface = app.fontManager.uiRegular(if (sel) 600 else 450)
            tv.setTextColor(if (sel) (if (lightAccent) Color.BLACK else Color.WHITE) else UiKit.TEXT_SECONDARY)
            tv.background = if (sel) UiKit.roundedBox(context, accent, accent, 10f, 0f) else null
        }

        previewDial.setSettings(s)
        previewDial.updatePreview(demoSnapshot)
        onSettingsApplied()
    }

    private fun refreshAll() {
        val s = app.settingsStore.current
        val accent = s.activeAccentColor
        refreshPreviewOnly()
        scrollContent.removeAllViews()

        when (currentTab) {
            Tab.VISUAL -> buildVisualTab(s, accent)
            Tab.CONTROL -> buildControlTab(s, accent)
            Tab.SYSTEM -> buildSystemTab(s, accent)
        }
    }

    private fun accordionButton(label: String, expanded: Boolean, accent: Int, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = if (expanded) "▾  $label" else "▸  $label"
            textSize = 11.5f
            letterSpacing = 0.06f
            setTextColor(accent)
            typeface = app.fontManager.mono(600)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 14f), UiKit.dp(context, 4f), UiKit.dp(context, 10f))
            setOnClickListener {
                app.hapticEngine.playUiTick(app.settingsStore.current)
                onClick()
            }
        }
    }

    private fun buildVisualTab(s: AppSettings, accent: Int) {
        // Core 4 visual items
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "アクセントカラー",
                AccentPreset.entries.map { it to it.jpLabel },
                s.accentPreset, accent
            ) { preset ->
                app.settingsStore.update { it.copy(accentPreset = preset) }
                refreshAll()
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
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "文字の太さ", { "$it" }, 100, 900, s.fontWeight, accent) { w ->
                app.settingsStore.update { it.copy(fontWeight = w) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "表示桁数",
                PrecisionMode.entries.map { it to it.jpLabel },
                s.precisionMode, accent
            ) { prec ->
                app.settingsStore.update { it.copy(precisionMode = prec) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "時計グラフィック (60秒リング)", null, s.showChronoRing, accent) { on ->
                app.settingsStore.update { it.copy(showChronoRing = on) }
                refreshPreviewOnly()
            }
        )

        // Collapsible expert typography & display tuning
        scrollContent.addView(accordionButton("詳細デザイン設定", showAdvancedVisual, accent) {
            showAdvancedVisual = !showAdvancedVisual
            refreshAll()
        })
        if (showAdvancedVisual) {
            scrollContent.addView(
                UiKit.sliderRow(context, app, "数字サイズ倍率", { "${it}%" }, 65, 145, (s.timeScale * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(timeScale = pct / 100f) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "小数点サイズ比", { "${it}%" }, 28, 88, (s.decimalScaleRatio * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(decimalScaleRatio = pct / 100f) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "小数点の輝度", { "${it}%" }, 20, 100, (s.secondaryTextAlpha * 100f).roundToInt(), accent) { pct ->
                    app.settingsStore.update { it.copy(secondaryTextAlpha = pct / 100f) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.sliderRow(context, app, "字間", { String.format("%+.2f", it / 100f) }, -6, 12, (s.letterSpacingEm * 100f).roundToInt(), accent) { v ->
                    app.settingsStore.update { it.copy(letterSpacingEm = v / 100f) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "時間・日数表記",
                    HourDisplayMode.entries.map { it to it.jpLabel },
                    s.hourDisplayMode, accent
                ) { hm ->
                    app.settingsStore.update { it.copy(hourDisplayMode = hm) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "リング上にラップ打刻点を表示", null, s.showLapMarkersOnRing, accent) { on ->
                    app.settingsStore.update { it.copy(showLapMarkersOnRing = on) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "秒以上の縦ロール遷移", null, s.digitRollTransition, accent) { on ->
                    app.settingsStore.update { it.copy(digitRollTransition = on) }
                    refreshPreviewOnly()
                }
            )
            scrollContent.addView(
                UiKit.toggleRow(context, app, "HUD ミラー反転", "鏡・フロントガラス反射用", s.hudMirrorMode, accent) { on ->
                    app.settingsStore.update { it.copy(hudMirrorMode = on) }
                    refreshPreviewOnly()
                }
            )
        }
    }

    private fun buildControlTab(s: AppSettings, accent: Int) {
        // Core haptic & touch feel
        scrollContent.addView(
            UiKit.toggleRow(context, app, "X軸リニアモーター触覚", "機械式プッシャーの精密クリック感", s.hapticsEnabled, accent) { on ->
                app.settingsStore.update { it.copy(hapticsEnabled = on) }
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "触覚キャラクター",
                HapticProfile.entries.map { it to it.jpLabel },
                s.hapticProfile, accent
            ) { prof ->
                val updated = app.settingsStore.update { it.copy(hapticProfile = prof) }
                app.hapticEngine.playStartStop(updated, isStarting = true)
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "触覚の強さ", { "${it}%" }, 0, 100, (s.hapticIntensity * 100f).roundToInt(), accent) { pct ->
                app.settingsStore.update { it.copy(hapticIntensity = pct / 100f) }
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "2段階リリース触覚 (バネ戻り)", "指を離した瞬間にも微細クリックを返す", s.hapticOnRelease, accent) { on ->
                app.settingsStore.update { it.copy(hapticOnRelease = on) }
            }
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
            UiKit.pillButton(context, app, "触覚をテストする", false, accent) {
                app.hapticEngine.playStartStop(app.settingsStore.current, isStarting = true)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 6f)
                }
            }
        )

        // Collapsible ergonomics & hardware keys
        scrollContent.addView(accordionButton("詳細操作・ボタン・物理キー", showAdvancedControl, accent) {
            showAdvancedControl = !showAdvancedControl
            refreshAll()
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
                UiKit.sliderRow(context, app, "親指ゾーン高さオフセット", { "${it}dp" }, -20, 68, s.bottomThumbOffsetDp, accent) { dpVal ->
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
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "画面向きロック",
                    OrientationLock.entries.map { it to it.jpLabel },
                    s.orientationLock, accent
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

        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "Live Updates & Hyper Island",
                if (!notifGranted) "ONで通知権限を許可" else if (livePromoted) "昇格済み (Android 17 MetricStyle対応)" else "通知許可済み",
                s.liveUpdatesEnabled, accent
            ) { on ->
                app.settingsStore.update { it.copy(liveUpdatesEnabled = on) }
                if (on && !ChronoForegroundService.hasNotificationPermission(context)) {
                    onRequestNotificationPermission()
                }
                if (!on) ChronoForegroundService.stop(context)
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "フローティング小窓",
                "他アプリ上に純黒半透明ピルを表示",
                app.isFloatingOverlayRunning(), accent
            ) { on -> onToggleFloatingOverlay(on) }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "計測中は画面を常時点灯", null, s.keepScreenOnWhileRunning, accent) { on ->
                app.settingsStore.update { it.copy(keepScreenOnWhileRunning = on) }
                onSettingsApplied()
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
            refreshAll()
        })
        if (showAdvancedSystem) {
            scrollContent.addView(
                UiKit.toggleRow(context, app, "リセット・モード切替時に自動履歴保存", null, s.autoArchiveOnReset, accent) { on ->
                    app.settingsStore.update { it.copy(autoArchiveOnReset = on) }
                }
            )
            scrollContent.addView(
                UiKit.optionChipsRow(
                    context, app, "無操作時の自動輝度ディム",
                    listOf(0 to "OFF", 60 to "1分", 180 to "3分", 300 to "5分"),
                    s.autoDimAfterSeconds, accent
                ) { sec ->
                    app.settingsStore.update { it.copy(autoDimAfterSeconds = sec) }
                    onSettingsApplied()
                }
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
            text = "GETIME V1 (v2.0.0) · Android 17.2 API · 120Hz HW Surface · 0-Net"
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
        val hexInput = UiKit.darkEditText(context, app, "#FF5500", String.format("#%06X", 0xFFFFFF and s.customAccentColor))
        val colorPicker = ColorPickerView(context).apply {
            setColor(s.customAccentColor)
            onColorChanged = { col ->
                app.settingsStore.update { it.copy(customAccentColor = col, accentPreset = AccentPreset.CUSTOM) }
                val hexStr = String.format("#%06X", 0xFFFFFF and col)
                if (hexInput.text.toString().uppercase() != hexStr) {
                    hexInput.setText(hexStr)
                }
                refreshPreviewOnly()
            }
        }
        hexInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun onTextChanged(p0: CharSequence?, p1: Int, p2: Int, p3: Int) {}
            override fun afterTextChanged(e: Editable?) {
                val raw = e?.toString()?.trim() ?: return
                if (raw.length == 7 && raw.startsWith("#")) {
                    try {
                        val parsed = Color.parseColor(raw)
                        if (parsed != app.settingsStore.current.customAccentColor) {
                            app.settingsStore.update { it.copy(customAccentColor = parsed, accentPreset = AccentPreset.CUSTOM) }
                            colorPicker.setColor(parsed)
                            refreshPreviewOnly()
                        }
                    } catch (_: Throwable) {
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
