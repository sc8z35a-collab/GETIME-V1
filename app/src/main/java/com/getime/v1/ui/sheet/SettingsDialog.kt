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
 * Braun precision grid settings studio with live-updating top ChronoDialView preview (Q41-A).
 * All permissions (Notifications, Live Updates promotion, Overlay, Battery Optimization)
 * are strictly requested on-demand here rather than interrupting first launch.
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

    private lateinit var previewDial: ChronoDialView
    private lateinit var scrollContent: LinearLayout
    private lateinit var headerTitleTv: TextView
    private lateinit var doneBtn: TextView

    private val demoSnapshot = ChronoSnapshot(
        mode = AppMode.STOPWATCH,
        state = RunState.RUNNING,
        displayNanos = 84_387_412_000L, // 01:24.387
        totalElapsedNanos = 84_387_412_000L,
        currentLapNanos = 19_215_000_000L,
        downtimeNanos = 3_400_000_000L,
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

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 10f))
        }
        headerTitleTv = TextView(context).apply {
            text = "GETIME V1 · STUDIO"
            textSize = 12f
            letterSpacing = 0.16f
            setTextColor(app.settingsStore.current.activeAccentColor)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(headerTitleTv)
        header.addView(UiKit.pillButton(context, app, "初期化", false, UiKit.TEXT_SECONDARY) {
            app.settingsStore.update { AppSettings() }
            refreshAll()
            Toast.makeText(context, "デフォルト設定に戻しました", Toast.LENGTH_SHORT).show()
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

        // Sticky real-time live preview card (Q41-A)
        val previewBox = FrameLayout(context).apply {
            background = UiKit.roundedBox(context, 0xFF000000.toInt(), UiKit.BORDER_HAIRLINE, 16f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(context, 152f)
            ).apply { bottomMargin = UiKit.dp(context, 10f) }
        }
        previewDial = ChronoDialView(context, app.fontManager)
        previewBox.addView(
            previewDial,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(previewBox)

        // Scrollable Braun precision controls
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        scrollContent = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 24f))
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
        previewDial.setSettings(s)
        previewDial.updateState(demoSnapshot, 0f, 0f, 0.016f)
        onSettingsApplied()
    }

    private fun refreshAll() {
        val s = app.settingsStore.current
        val accent = s.activeAccentColor
        refreshPreviewOnly()

        scrollContent.removeAllViews()

        // 1. ACCENT & COLOR (Q32-D: Braun Orange default + Swiss Red + Yellow + Pure White + 16.7M HEX)
        scrollContent.addView(UiKit.sectionHeader(context, app, "1. カラー & 1677万色アクセント", accent))
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "アクセントカラープリセット",
                AccentPreset.entries.map { it to it.jpLabel },
                s.accentPreset, accent
            ) { preset ->
                app.settingsStore.update { it.copy(accentPreset = preset) }
                refreshAll()
            }
        )

        if (s.accentPreset == AccentPreset.CUSTOM) {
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

        // 2. TYPOGRAPHY & DIAL (Q3-A, Q6-B, Q31-A, Q34-C, Q35-A)
        scrollContent.addView(UiKit.sectionHeader(context, app, "2. タイポグラフィ & クロノグラフ盤面", accent))
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "バリアブルフォント",
                FontChoice.entries.map { it to it.jpLabel },
                s.fontChoice, accent
            ) { choice ->
                app.settingsStore.update { it.copy(fontChoice = choice) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "フォントウェイト (細さ〜太さ)", { "$it" }, 100, 900, s.fontWeight, accent) { w ->
                app.settingsStore.update { it.copy(fontWeight = w) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "数字サイズ倍率", { "${it}%" }, 65, 145, (s.timeScale * 100f).roundToInt(), accent) { pct ->
                app.settingsStore.update { it.copy(timeScale = pct / 100f) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "小数点以下のサイズ比", { "${it}%" }, 28, 88, (s.decimalScaleRatio * 100f).roundToInt(), accent) { pct ->
                app.settingsStore.update { it.copy(decimalScaleRatio = pct / 100f) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "小数点以下の輝度", { "${it}%" }, 20, 100, (s.secondaryTextAlpha * 100f).roundToInt(), accent) { pct ->
                app.settingsStore.update { it.copy(secondaryTextAlpha = pct / 100f) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "字間 (トラッキング)", { String.format("%+.2f", it / 100f) }, -6, 12, (s.letterSpacingEm * 100f).roundToInt(), accent) { v ->
                app.settingsStore.update { it.copy(letterSpacingEm = v / 100f) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "表示精度 (桁数)",
                PrecisionMode.entries.map { it to it.jpLabel },
                s.precisionMode, accent
            ) { prec ->
                app.settingsStore.update { it.copy(precisionMode = prec) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "時間・日数表記 (上限なし)",
                HourDisplayMode.entries.map { it to it.jpLabel },
                s.hourDisplayMode, accent
            ) { hm ->
                app.settingsStore.update { it.copy(hourDisplayMode = hm) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "120Hz スイス式クロノグラフリング", "60秒精密目盛り＋鋭い1本針", s.showChronoRing, accent) { on ->
                app.settingsStore.update { it.copy(showChronoRing = on) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "リング上にラップ打刻点を刻印", "ラップごとに外周へマーカー点を配置", s.showLapMarkersOnRing, accent) { on ->
                app.settingsStore.update { it.copy(showLapMarkersOnRing = on) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "秒以上の桁に微細縦ロール遷移", "ミリ秒はブレゼロ瞬時更新を維持", s.digitRollTransition, accent) { on ->
                app.settingsStore.update { it.copy(digitRollTransition = on) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "現在ラップ & ダウンタイム小表示", "計測中ラップと一時停止合計を控えめに表示", s.showCurrentLapSubline, accent) { on ->
                app.settingsStore.update { it.copy(showCurrentLapSubline = on, showDowntimeSubline = on) }
                refreshPreviewOnly()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "HUD ミラー反転モード", "鏡越し・フロントガラス反射用の左右反転", s.hudMirrorMode, accent) { on ->
                app.settingsStore.update { it.copy(hudMirrorMode = on) }
                refreshPreviewOnly()
            }
        )

        // 3. INPUT & ERGONOMICS (Q7-A, Q9-A, Q10-A, Q12-A, Q36-C)
        scrollContent.addView(UiKit.sectionHeader(context, app, "3. 操作レスポンス & POCO F7 エルゴノミクス", accent))
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "タッチ発火タイミング (480Hz最適化)",
                TouchTriggerMode.entries.map { it to it.jpLabel },
                s.touchTriggerMode, accent
            ) { mode ->
                app.settingsStore.update { it.copy(touchTriggerMode = mode) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "下部プッシャーレイアウト",
                ButtonLayoutMode.entries.map { it to it.jpLabel },
                s.buttonLayoutMode, accent
            ) { layout ->
                app.settingsStore.update { it.copy(buttonLayoutMode = layout) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "プッシャー左右反転 (左利き対応)", "Start/Stop と Lap/Reset の左右を入れ替え", s.swapButtonsLeftRight, accent) { on ->
                app.settingsStore.update { it.copy(swapButtonsLeftRight = on) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.sliderRow(context, app, "親指ゾーン高さオフセット (6.83インチ調整)", { "${it}dp" }, -20, 68, s.bottomThumbOffsetDp, accent) { dpVal ->
                app.settingsStore.update { it.copy(bottomThumbOffsetDp = dpVal) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "物理 音量＋ ボタン割当",
                VolumeKeyAction.entries.map { it to it.jpLabel },
                s.volumeUpAction, accent
            ) { act ->
                app.settingsStore.update { it.copy(volumeUpAction = act) }
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "物理 音量− ボタン割当",
                VolumeKeyAction.entries.map { it to it.jpLabel },
                s.volumeDownAction, accent
            ) { act ->
                app.settingsStore.update { it.copy(volumeDownAction = act) }
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "画面の向きロック",
                OrientationLock.entries.map { it to it.jpLabel },
                s.orientationLock, accent
            ) { lock ->
                app.settingsStore.update { it.copy(orientationLock = lock) }
                onSettingsApplied()
            }
        )

        // 4. HAPTICS (Q13-A, Q38-A — Strictly silent, X-axis linear motor tuned)
        scrollContent.addView(UiKit.sectionHeader(context, app, "4. X軸リニアモーター触覚 (完全無音設計)", accent))
        scrollContent.addView(
            UiKit.toggleRow(context, app, "ハプティクス (触覚フィードバック)", "POCO F7 X軸リニアモーター最適化", s.hapticsEnabled, accent) { on ->
                app.settingsStore.update { it.copy(hapticsEnabled = on) }
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "触覚プロファイル",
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
            UiKit.toggleRow(context, app, "Start / Stop 時の触覚", null, s.hapticOnStartStop, accent) { on ->
                app.settingsStore.update { it.copy(hapticOnStartStop = on) }
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "Lap 打刻時の触覚", null, s.hapticOnLap, accent) { on ->
                app.settingsStore.update { it.copy(hapticOnLap = on) }
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "Reset 時の触覚", null, s.hapticOnReset, accent) { on ->
                app.settingsStore.update { it.copy(hapticOnReset = on) }
            }
        )
        scrollContent.addView(
            UiKit.pillButton(context, app, "現在の触覚プロファイルをテスト振動", false, accent) {
                app.hapticEngine.playStartStop(app.settingsStore.current, isStarting = true)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 8f)
                }
            }
        )

        // 5. HISTORY & AMOLED PROTECTION (Q20-B, Q26-A)
        scrollContent.addView(UiKit.sectionHeader(context, app, "5. 履歴 & AMOLED 画面保護", accent))
        scrollContent.addView(
            UiKit.toggleRow(context, app, "リセット時に自動で履歴へ保存", "ローカルSQLiteに無制限保存", s.autoArchiveOnReset, accent) { on ->
                app.settingsStore.update { it.copy(autoArchiveOnReset = on) }
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "計測中は画面を常時点灯", "Keep Screen On", s.keepScreenOnWhileRunning, accent) { on ->
                app.settingsStore.update { it.copy(keepScreenOnWhileRunning = on) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.optionChipsRow(
                context, app, "無操作時の自動輝度ディム",
                listOf(0 to "OFF", 60 to "1分後", 180 to "3分後", 300 to "5分後"),
                s.autoDimAfterSeconds, accent
            ) { sec ->
                app.settingsStore.update { it.copy(autoDimAfterSeconds = sec) }
                onSettingsApplied()
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(context, app, "AMOLED 焼付き防止ピクセルシフト", "15秒ごとに視認不可レベルの1〜2px微細移動", s.amoledPixelShift, accent) { on ->
                app.settingsStore.update { it.copy(amoledPixelShift = on) }
                onSettingsApplied()
            }
        )

        // 6. ANDROID 16/17 & HYPEROS 3 INTEGRATION (Q22-A, Q23-A, Q24-A, Q41-A)
        scrollContent.addView(UiKit.sectionHeader(context, app, "6. Android 16/17 & HyperOS 3 統合", accent))
        val notifGranted = ChronoForegroundService.hasNotificationPermission(context)
        val livePromoted = ChronoForegroundService.canPostLiveUpdates(context)
        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "Live Updates & Hyper Island 通知",
                when {
                    !notifGranted -> "ONにすると通知権限をリクエストします"
                    livePromoted -> "昇格済み (ステータスバー・ロック画面・Hyper Island稼働)"
                    else -> "通知許可済み (下のボタンからLive Updates昇格を確認可能)"
                },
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
            UiKit.pillButton(context, app, "Live Updates 昇格設定を開く (Android 16/17)", false, accent) {
                onOpenLiveUpdatesSettings()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 7f)
                }
            }
        )
        scrollContent.addView(
            UiKit.toggleRow(
                context, app,
                "フローティング小窓 (オーバーレイ)",
                "他アプリ上に純黒半透明ピルを表示（未使用時リソース消費0）",
                app.isFloatingOverlayRunning(), accent
            ) { on ->
                onToggleFloatingOverlay(on)
            }
        )
        scrollContent.addView(
            UiKit.pillButton(context, app, "HyperOS 省電力制限の除外設定を開く", false, accent) {
                onOpenBatteryOptimization()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 12f)
                }
            }
        )

        scrollContent.addView(TextView(context).apply {
            text = "GETIME V1 (1.0.0) · 100% ローカル駆動 · ネットワーク権限なし · Android 16/17+ Native"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.mono(450)
            setPadding(0, UiKit.dp(context, 8f), 0, UiKit.dp(context, 8f))
        })
    }
}
