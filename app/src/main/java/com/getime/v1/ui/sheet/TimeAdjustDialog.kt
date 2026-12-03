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
 * Precision measurement studio dialog (Q15-A, Q18-B, Q19-B):
 * - Stopwatch: Start offset, Pre-start (3-2-1), Manual time adjustment (+/- when paused), Milestones (interval & custom timestamps)
 * - Timer: Unlimited H:M:S duration, quick presets, Overtime toggle
 * - Interval: Work / Rest / Unlimited Sets (0 = infinite), quick presets (Tabata, HIIT, Pomodoro)
 */
class TimeAdjustDialog(
    context: Context,
    private val app: GetimeApp,
    private val onApplied: () -> Unit
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    init {
        buildUi()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.BOTTOM)
    }

    private fun buildUi() {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor
        val mode = app.engine.currentMode()
        val state = app.engine.currentState()

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = UiKit.roundedBox(context, UiKit.BG_SHEET, UiKit.BORDER_HAIRLINE, 20f)
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(context, 18f), UiKit.dp(context, 18f), UiKit.dp(context, 18f), UiKit.dp(context, 24f))
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(context).apply {
            text = "${mode.shortLabel} · 計測ツール"
            textSize = 12f
            letterSpacing = 0.14f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "閉じる", false, accent) { dismiss() })
        content.addView(header)

        // Mode-specific primary controls
        when (mode) {
            AppMode.STOPWATCH -> buildStopwatchControls(content, settings, state, accent)
            AppMode.TIMER -> buildTimerControls(content, settings, accent)
            AppMode.INTERVAL -> buildIntervalControls(content, settings, accent)
        }

        // Common Pre-start countdown (Q18-B)
        content.addView(UiKit.sectionHeader(context, app, "プレスタート準備 (カウントダウン)", accent))
        content.addView(
            UiKit.optionChipsRow(
                context,
                app,
                "開始前カウントダウン秒数",
                listOf(0 to "OFF", 3 to "3秒", 5 to "5秒", 10 to "10秒"),
                settings.prestartSeconds,
                accent
            ) { sec ->
                app.settingsStore.update { it.copy(prestartSeconds = sec) }
                onApplied()
            }
        )

        // Manual time fine adjustment while paused/idle (Q18-B)
        if (state == RunState.PAUSED || state == RunState.IDLE) {
            content.addView(UiKit.sectionHeader(context, app, "停止中の手動タイム微調整", accent))
            val adjRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val steps = listOf(-60L to "-1m", -10L to "-10s", -1L to "-1s", 1L to "+1s", 10L to "+10s", 60L to "+1m")
            for ((sec, label) in steps) {
                adjRow.addView(UiKit.pillButton(context, app, label, false, accent) {
                    app.engine.adjustTimeNanos(sec * TimeFormatter.NANOS_PER_SECOND)
                    onApplied()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = UiKit.dp(context, 4f)
                    }
                })
            }
            content.addView(adjRow)
        }

        scroll.addView(content)
        setContentView(scroll)
    }

    private fun buildStopwatchControls(
        content: LinearLayout,
        settings: AppSettings,
        state: RunState,
        accent: Int
    ) {
        // Start offset (Q18-B)
        content.addView(UiKit.sectionHeader(context, app, "開始オフセット (途中時刻スタート)", accent))
        val offRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val offInput = UiKit.darkEditText(context, app, "開始秒数 (例: 600 = 10分)", settings.startOffsetSeconds.toString(), numeric = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(context, 8f)
            }
        }
        offRow.addView(offInput)
        offRow.addView(UiKit.pillButton(context, app, "適用", true, accent) {
            val sec = offInput.text.toString().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            app.settingsStore.update { it.copy(startOffsetSeconds = sec) }
            if (state == RunState.IDLE) {
                app.engine.setStartOffsetSeconds(sec)
            }
            onApplied()
            Toast.makeText(context, "開始オフセットを ${sec}秒 に設定しました", Toast.LENGTH_SHORT).show()
        })
        content.addView(offRow)

        // Milestones (Q15-A, Q39-A)
        content.addView(UiKit.sectionHeader(context, app, "マイルストーン通知 (振動 + クロノ光)", accent))
        content.addView(
            UiKit.toggleRow(
                context, app,
                "マイルストーン通知を有効化",
                "指定間隔・任意時刻にリング発光＆X軸2連振動",
                settings.milestone.enabled, accent
            ) { enabled ->
                app.settingsStore.update { it.copy(milestone = it.milestone.copy(enabled = enabled)) }
                onApplied()
            }
        )
        content.addView(
            UiKit.optionChipsRow(
                context, app,
                "定期通知の間隔",
                listOf(0 to "なし", 10 to "10秒", 30 to "30秒", 60 to "1分", 300 to "5分", 600 to "10分"),
                settings.milestone.intervalSeconds,
                accent
            ) { intervalSec ->
                app.settingsStore.update { it.copy(milestone = it.milestone.copy(enabled = true, intervalSeconds = intervalSec)) }
                onApplied()
            }
        )

        val customRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(context, 4f), 0, UiKit.dp(context, 6f))
        }
        val customInput = UiKit.darkEditText(
            context, app,
            "カスタム秒リスト (例: 15, 45, 120)",
            settings.milestone.customSecondsList.joinToString(", ")
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(context, 8f)
            }
        }
        customRow.addView(customInput)
        customRow.addView(UiKit.pillButton(context, app, "保存", false, accent) {
            val parsed = customInput.text.toString().split(",", " ", "、")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it > 0 }
                .distinct()
                .sorted()
            app.settingsStore.update {
                it.copy(milestone = it.milestone.copy(enabled = true, customSecondsList = parsed))
            }
            onApplied()
            Toast.makeText(context, "カスタム時刻を ${parsed.size}件 保存しました", Toast.LENGTH_SHORT).show()
        })
        content.addView(customRow)

        content.addView(
            UiKit.toggleRow(
                context, app,
                "クロノ・パルス発光 (150ms)",
                "リング全体と画面四隅エッジが鋭く発光",
                settings.milestone.visualFlash, accent
            ) { on ->
                app.settingsStore.update { it.copy(milestone = it.milestone.copy(visualFlash = on)) }
                onApplied()
            }
        )
    }

    private fun buildTimerControls(content: LinearLayout, settings: AppSettings, accent: Int) {
        content.addView(UiKit.sectionHeader(context, app, "カウントダウン時間設定 (上限なし)", accent))

        val totalSec = settings.timerDurationSeconds
        val h0 = totalSec / 3600L
        val m0 = (totalSec % 3600L) / 60L
        val s0 = totalSec % 60L

        val hIn = UiKit.darkEditText(context, app, "時", h0.toString(), numeric = true)
        val mIn = UiKit.darkEditText(context, app, "分", m0.toString(), numeric = true)
        val sIn = UiKit.darkEditText(context, app, "秒", s0.toString(), numeric = true)

        val hmsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun labeledField(et: EditText, unit: String): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
            addView(TextView(context).apply {
                text = unit
                textSize = 10f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(500)
                setPadding(UiKit.dp(context, 4f), 0, 0, UiKit.dp(context, 3f))
            })
            addView(et)
        }
        hmsRow.addView(labeledField(hIn, "HOURS"))
        hmsRow.addView(labeledField(mIn, "MIN"))
        hmsRow.addView(labeledField(sIn, "SEC"))
        hmsRow.addView(UiKit.pillButton(context, app, "適用", true, accent) {
            val h = hIn.text.toString().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val m = mIn.text.toString().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val s = sIn.text.toString().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val sec = (h * 3600L + m * 60L + s).coerceAtLeast(1L)
            app.settingsStore.update { it.copy(timerDurationSeconds = sec) }
            app.engine.reset(force = true)
            app.engine.syncModeConfigFromSettings()
            onApplied()
            dismiss()
        })
        content.addView(hmsRow)

        val presets = listOf(60L to "1m", 180L to "3m", 300L to "5m", 600L to "10m", 1500L to "25m", 3600L to "60m")
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(context, 10f), 0, UiKit.dp(context, 8f))
        }
        for ((sec, label) in presets) {
            presetRow.addView(UiKit.pillButton(context, app, label, sec == totalSec, accent) {
                app.settingsStore.update { it.copy(timerDurationSeconds = sec) }
                app.engine.reset(force = true)
                app.engine.syncModeConfigFromSettings()
                onApplied()
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = UiKit.dp(context, 4f)
                }
            })
        }
        content.addView(presetRow)

        content.addView(
            UiKit.toggleRow(
                context, app,
                "時間超過 (Overtime) 計測",
                "00:00 到達後もマイナス経過時間をカウント継続",
                settings.timerAllowOvertime, accent
            ) { on ->
                app.settingsStore.update { it.copy(timerAllowOvertime = on) }
                onApplied()
            }
        )
    }

    private fun buildIntervalControls(content: LinearLayout, settings: AppSettings, accent: Int) {
        content.addView(UiKit.sectionHeader(context, app, "インターバル構成 (WORK / REST / SETS)", accent))
        val cfg = settings.intervalConfig

        val wIn = UiKit.darkEditText(context, app, "ワーク(秒)", cfg.workSeconds.toString(), numeric = true)
        val rIn = UiKit.darkEditText(context, app, "レスト(秒)", cfg.restSeconds.toString(), numeric = true)
        val setsIn = UiKit.darkEditText(context, app, "セット(0=無限)", cfg.totalSets.toString(), numeric = true)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        fun col(et: EditText, label: String): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
            addView(TextView(context).apply {
                text = label
                textSize = 10f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(500)
                setPadding(UiKit.dp(context, 4f), 0, 0, UiKit.dp(context, 3f))
            })
            addView(et)
        }
        row.addView(col(wIn, "WORK(秒)"))
        row.addView(col(rIn, "REST(秒)"))
        row.addView(col(setsIn, "SETS(0=∞)"))
        row.addView(UiKit.pillButton(context, app, "適用", true, accent) {
            val w = wIn.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 45
            val r = rIn.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 15
            val sets = setsIn.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 8
            app.settingsStore.update {
                it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w, restSeconds = r, totalSets = sets))
            }
            app.engine.reset(force = true)
            onApplied()
            dismiss()
        })
        content.addView(row)

        val presets = listOf(
            Triple(20, 10, 8) to "タバタ 20/10×8",
            Triple(45, 15, 8) to "HIIT 45/15×8",
            Triple(60, 15, 0) to "無限 60/15×∞",
            Triple(1500, 300, 4) to "集中 25m/5m×4"
        )
        val pScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, UiKit.dp(context, 10f), 0, UiKit.dp(context, 4f))
        }
        val pRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((triple, label) in presets) {
            pRow.addView(UiKit.pillButton(context, app, label, false, accent) {
                app.settingsStore.update {
                    it.copy(
                        intervalConfig = it.intervalConfig.copy(
                            workSeconds = triple.first,
                            restSeconds = triple.second,
                            totalSets = triple.third
                        )
                    )
                }
                app.engine.reset(force = true)
                onApplied()
                dismiss()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
            })
        }
        pScroll.addView(pRow)
        content.addView(pScroll)
    }
}
