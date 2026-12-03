package com.getime.v1.ui.sheet

import android.app.Dialog
import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.model.*

/**
 * Simplified tactile stepper TimeAdjustDialog (4-A):
 * Eliminates cluttered EditText boxes in favor of large digital readouts,
 * one-tap +/- steppers, and clean Braun presets.
 */
class TimeAdjustDialog(
    context: Context,
    private val app: GetimeApp,
    private val onApplied: () -> Unit
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    private val content: LinearLayout

    init {
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = UiKit.roundedBox(context, UiKit.BG_SHEET, UiKit.BORDER_HAIRLINE, 20f)
        }
        content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(context, 18f), UiKit.dp(context, 18f), UiKit.dp(context, 18f), UiKit.dp(context, 24f))
        }
        scroll.addView(content)
        setContentView(scroll)
        render()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.BOTTOM)
    }

    private fun render() {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor
        val mode = app.engine.currentMode()
        val state = app.engine.currentState()

        content.removeAllViews()

        // Clean header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 12f))
        }
        header.addView(TextView(context).apply {
            text = "${mode.shortLabel} · 調整"
            textSize = 12f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "完了", true, accent) { dismiss() })
        content.addView(header)

        when (mode) {
            AppMode.STOPWATCH -> renderStopwatchPanel(settings, state, accent)
            AppMode.TIMER -> renderTimerPanel(settings, accent)
            AppMode.INTERVAL -> renderIntervalPanel(settings, accent)
        }

        // Common Pre-start selector (1 clean chip row)
        content.addView(
            UiKit.optionChipsRow(
                context, app, "開始前カウントダウン (プレスタート)",
                listOf(0 to "OFF", 3 to "3秒", 5 to "5秒", 10 to "10秒"),
                settings.prestartSeconds, accent
            ) { sec ->
                app.settingsStore.update { it.copy(prestartSeconds = sec) }
                onApplied()
            }
        )
    }

    private fun renderStopwatchPanel(settings: AppSettings, state: RunState, accent: Int) {
        val snap = app.engine.snapshot()
        // Big digital readout card
        val readout = TimeFormatter.formatCompact(
            if (state == RunState.IDLE) settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND else snap.displayNanos,
            PrecisionMode.SECONDS
        )
        content.addView(bigDisplayCard(if (state == RunState.IDLE) "開始オフセット" else "現在の停止タイム", readout, accent))

        // Clean tactile stepper bar
        if (state == RunState.IDLE) {
            content.addView(stepperBar(accent, listOf(-300L to "-5m", -60L to "-1m", -10L to "-10s", 10L to "+10s", 60L to "+1m", 300L to "+5m")) { delta ->
                val next = (app.settingsStore.current.startOffsetSeconds + delta).coerceAtLeast(0L)
                app.settingsStore.update { it.copy(startOffsetSeconds = next) }
                app.engine.setStartOffsetSeconds(next)
                onApplied()
                render()
            })
            if (settings.startOffsetSeconds > 0L) {
                content.addView(UiKit.pillButton(context, app, "オフセットを 00:00 に戻す", false, UiKit.TEXT_SECONDARY) {
                    app.settingsStore.update { it.copy(startOffsetSeconds = 0L) }
                    app.engine.setStartOffsetSeconds(0L)
                    onApplied()
                    render()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = UiKit.dp(context, 10f)
                    }
                })
            }
        } else if (state == RunState.PAUSED) {
            content.addView(stepperBar(accent, listOf(-60L to "-1m", -10L to "-10s", -1L to "-1s", 1L to "+1s", 10L to "+10s", 60L to "+1m")) { delta ->
                app.engine.adjustTimeNanos(delta * TimeFormatter.NANOS_PER_SECOND)
                onApplied()
                render()
            })
        }

        // Clean Milestone controls
        content.addView(
            UiKit.toggleRow(
                context, app, "マイルストーン通知",
                "指定間隔ごとにリング発光＋X軸2連振動",
                settings.milestone.enabled, accent
            ) { on ->
                app.settingsStore.update { it.copy(milestone = it.milestone.copy(enabled = on)) }
                onApplied()
                render()
            }
        )
        if (settings.milestone.enabled) {
            content.addView(
                UiKit.optionChipsRow(
                    context, app, "通知間隔",
                    listOf(10 to "10秒", 30 to "30秒", 60 to "1分", 180 to "3分", 300 to "5分", 600 to "10分"),
                    settings.milestone.intervalSeconds, accent
                ) { sec ->
                    app.settingsStore.update { it.copy(milestone = it.milestone.copy(intervalSeconds = sec)) }
                    onApplied()
                }
            )
        }
    }

    private fun renderTimerPanel(settings: AppSettings, accent: Int) {
        val durSec = settings.timerDurationSeconds
        content.addView(
            bigDisplayCard(
                "タイマー設定",
                TimeFormatter.formatCompact(durSec * TimeFormatter.NANOS_PER_SECOND, PrecisionMode.SECONDS),
                accent
            )
        )
        content.addView(stepperBar(accent, listOf(-300L to "-5m", -60L to "-1m", -10L to "-10s", 10L to "+10s", 60L to "+1m", 300L to "+5m")) { delta ->
            val next = (app.settingsStore.current.timerDurationSeconds + delta).coerceAtLeast(1L)
            app.settingsStore.update { it.copy(timerDurationSeconds = next) }
            app.engine.reset(force = true)
            app.engine.syncModeConfigFromSettings()
            onApplied()
            render()
        })

        content.addView(
            UiKit.optionChipsRow(
                context, app, "クイックプリセット",
                listOf(60L to "1分", 180L to "3分", 300L to "5分", 600L to "10分", 1500L to "25分", 3600L to "60分"),
                durSec, accent
            ) { sec ->
                app.settingsStore.update { it.copy(timerDurationSeconds = sec) }
                app.engine.reset(force = true)
                app.engine.syncModeConfigFromSettings()
                onApplied()
                render()
            }
        )
        content.addView(
            UiKit.toggleRow(
                context, app, "時間超過 (Overtime) 継続",
                "00:00 到達後もマイナス経過をカウント",
                settings.timerAllowOvertime, accent
            ) { on ->
                app.settingsStore.update { it.copy(timerAllowOvertime = on) }
                onApplied()
            }
        )
    }

    private fun renderIntervalPanel(settings: AppSettings, accent: Int) {
        val cfg = settings.intervalConfig
        val setLabel = if (cfg.totalSets == 0) "∞" else "${cfg.totalSets}"
        content.addView(bigDisplayCard("インターバル", "${cfg.workSeconds}s / ${cfg.restSeconds}s  × $setLabel", accent))

        content.addView(
            UiKit.sliderRow(context, app, "WORK (ワーク)", { "${it}秒" }, 5, 300, cfg.workSeconds.coerceIn(5, 300), accent) { w ->
                app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w)) }
                app.engine.reset(force = true)
                onApplied()
            }
        )
        content.addView(
            UiKit.sliderRow(context, app, "REST (レスト)", { "${it}秒" }, 0, 180, cfg.restSeconds.coerceIn(0, 180), accent) { r ->
                app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(restSeconds = r)) }
                app.engine.reset(force = true)
                onApplied()
            }
        )
        content.addView(
            UiKit.optionChipsRow(
                context, app, "セット数",
                listOf(0 to "無限 ∞", 4 to "4", 6 to "6", 8 to "8", 10 to "10", 12 to "12"),
                cfg.totalSets, accent
            ) { sets ->
                app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(totalSets = sets)) }
                app.engine.reset(force = true)
                onApplied()
                render()
            }
        )
        content.addView(
            UiKit.optionChipsRow(
                context, app, "プリセット",
                listOf(
                    Triple(20, 10, 8) to "タバタ 20/10×8",
                    Triple(45, 15, 8) to "HIIT 45/15×8",
                    Triple(60, 15, 0) to "無限 60/15×∞"
                ),
                Triple(cfg.workSeconds, cfg.restSeconds, cfg.totalSets), accent
            ) { (w, r, sets) ->
                app.settingsStore.update {
                    it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w, restSeconds = r, totalSets = sets))
                }
                app.engine.reset(force = true)
                onApplied()
                render()
            }
        )
    }

    private fun bigDisplayCard(label: String, value: String, accent: Int): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBox(context, 0xFF000000.toInt(), UiKit.BORDER_HAIRLINE, 16f)
            setPadding(UiKit.dp(context, 16f), UiKit.dp(context, 14f), UiKit.dp(context, 16f), UiKit.dp(context, 14f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 10f)
            }
            addView(TextView(context).apply {
                text = label
                textSize = 10.5f
                letterSpacing = 0.10f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(500)
            })
            addView(TextView(context).apply {
                text = value
                textSize = 32f
                setTextColor(accent)
                typeface = app.fontManager.getTypeface(app.settingsStore.current.fontChoice, 380, 32)
                fontFeatureSettings = "tnum"
                setPadding(0, UiKit.dp(context, 4f), 0, 0)
            })
        }
    }

    private fun stepperBar(accent: Int, steps: List<Pair<Long, String>>, onStep: (Long) -> Unit): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 10f)
            }
            for ((idx, pair) in steps.withIndex()) {
                val (delta, lbl) = pair
                addView(UiKit.pillButton(context, app, lbl, false, accent) { onStep(delta) }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < steps.lastIndex) marginEnd = UiKit.dp(context, 4f)
                    }
                })
            }
        }
    }
}
