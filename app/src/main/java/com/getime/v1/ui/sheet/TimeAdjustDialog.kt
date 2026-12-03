package com.getime.v1.ui.sheet

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.ChronoEvent
import com.getime.v1.engine.ChronoListener
import com.getime.v1.engine.ChronoSnapshot
import com.getime.v1.model.*
import com.getime.v1.ui.MainActivity
import kotlin.math.roundToInt

/**
 * Simplified tactile stepper TimeAdjustDialog.
 * Fixes UI-044..UI-054:
 * - Dynamic WindowInsets + landscape-safe max height
 * - Live ChronoListener + 200ms running ticker so readout never displays frozen "現在の停止タイム" while RUNNING
 * - Non-destructive Timer & Interval editing (adjusts active countdown via adjustTimeNanos or confirms preset reset;
 *   Interval sliders update bigDisplayCard live and commit on release without wiping active workouts per pixel)
 * - In-place bigDisplayCard updates instead of full content.removeAllViews() rebuild on every stepper tap
 * - Balanced 2x3 stepper grid prevents label wrapping/clipping on narrow widths & large font scales
 * - Clean 1s clamp recovery (1s + 10s -> 10s, not 11s), paused lap-split floor feedback & sub-second readout
 * - Reconciles engine immediately on timerAllowOvertime toggle; single-line auto-fitted bigDisplayCard
 */
class TimeAdjustDialog(
    context: Context,
    private val app: GetimeApp,
    private val onApplied: () -> Unit
) : Dialog(context, R.style.Theme_Getime_Dialog), ChronoListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scrollView: ScrollView
    private val content: LinearLayout

    private var bigCardLabelTv: TextView? = null
    private var bigCardValueTv: TextView? = null
    private var offsetResetBtn: TextView? = null
    private var lastRenderedMode: AppMode? = null
    private var lastRenderedState: RunState? = null
    private var activeConfirmDialog: AlertDialog? = null

    private val liveTicker = object : Runnable {
        override fun run() {
            if (!isShowing) return
            val snap = app.engine.snapshot()
            updateBigDisplayInPlace(snap)
            if (snap.state == RunState.RUNNING || snap.state == RunState.PRESTART) {
                mainHandler.postDelayed(this, 200L)
            }
        }
    }

    init {
        scrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = UiKit.roundedBox(context, UiKit.BG_SHEET, UiKit.BORDER_HAIRLINE, 20f)
        }
        content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        UiKit.applySheetWindowInsets(content, baseLeftDp = 18f, baseTopDp = 18f, baseRightDp = 18f, baseBottomDp = 20f)
        scrollView.addView(content)
        setContentView(scrollView)
        renderStructure()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        (context as? MainActivity)?.notifyUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        val maxH = (context.resources.displayMetrics.heightPixels * 0.85f).roundToInt()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
        window?.setGravity(Gravity.BOTTOM)
        window?.isNavigationBarContrastEnforced = false
        scrollView.addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
            if (bottom - top > maxH) {
                v.layoutParams = v.layoutParams.apply { height = maxH }
            }
        }
        app.engine.addListener(this)
        scheduleLiveTickerIfRunning()
    }

    override fun onStop() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissChildDialog()
        try {
            app.engine.removeListener(this)
        } catch (_: Exception) {
        }
        app.settingsStore.flush(sync = false)
        super.onStop()
    }

    override fun dismiss() {
        dismissChildDialog()
        super.dismiss()
    }

    private fun dismissChildDialog() {
        try {
            activeConfirmDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeConfirmDialog = null
    }

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        mainHandler.post {
            if (!isShowing) return@post
            if (snapshot.mode != lastRenderedMode || snapshot.state != lastRenderedState) {
                renderStructure()
            } else {
                updateBigDisplayInPlace(snapshot)
            }
            scheduleLiveTickerIfRunning()
        }
    }

    override fun onEvent(event: ChronoEvent, label: String) {}

    private fun scheduleLiveTickerIfRunning() {
        mainHandler.removeCallbacks(liveTicker)
        val st = app.engine.currentState()
        if (st == RunState.RUNNING || st == RunState.PRESTART) {
            mainHandler.postDelayed(liveTicker, 200L)
        }
    }

    private fun renderStructure() {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor
        val snap = app.engine.snapshot()
        lastRenderedMode = snap.mode
        lastRenderedState = snap.state

        bigCardLabelTv = null
        bigCardValueTv = null
        offsetResetBtn = null
        content.removeAllViews()

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 12f))
        }
        header.addView(TextView(context).apply {
            text = "${snap.mode.shortLabel} · 調整"
            textSize = 12f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "完了", true, accent) { dismiss() })
        content.addView(header)

        when (snap.mode) {
            AppMode.STOPWATCH -> renderStopwatchPanel(settings, snap, accent)
            AppMode.TIMER -> renderTimerPanel(settings, snap, accent)
            AppMode.INTERVAL -> renderIntervalPanel(settings, snap, accent)
        }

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

    private fun updateBigDisplayInPlace(snap: ChronoSnapshot) {
        val labelTv = bigCardLabelTv ?: return
        val valueTv = bigCardValueTv ?: return
        val settings = app.settingsStore.current

        when (snap.mode) {
            AppMode.STOPWATCH -> {
                when (snap.state) {
                    RunState.IDLE -> {
                        labelTv.text = "開始オフセット"
                        valueTv.text = TimeFormatter.formatCompact(
                            settings.startOffsetSeconds * TimeFormatter.NANOS_PER_SECOND,
                            PrecisionMode.SECONDS
                        )
                        offsetResetBtn?.visibility = if (settings.startOffsetSeconds > 0L) View.VISIBLE else View.GONE
                    }
                    RunState.PAUSED -> {
                        labelTv.text = "現在の停止タイム"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.HUNDREDTHS)
                    }
                    RunState.PRESTART -> {
                        labelTv.text = "準備カウントダウン中"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS, roundUpForCountdown = true)
                    }
                    else -> {
                        labelTv.text = "計測中（STOP後に手動補正可）"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.TENTHS)
                    }
                }
            }
            AppMode.TIMER -> {
                when (snap.state) {
                    RunState.IDLE -> {
                        labelTv.text = "タイマー設定"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS)
                    }
                    RunState.PAUSED -> {
                        labelTv.text = if (snap.isOvertime) "現在の超過タイム (一時停止)" else "残りタイム (一時停止)"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.HUNDREDTHS)
                    }
                    RunState.FINISHED -> {
                        labelTv.text = "タイマー完了"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS)
                    }
                    else -> {
                        labelTv.text = if (snap.isOvertime) "超過計測中（STOP後に補正可）" else "カウントダウン中（STOP後に補正可）"
                        valueTv.text = TimeFormatter.formatCompact(snap.displayNanos, PrecisionMode.SECONDS, roundUpForCountdown = !snap.isOvertime)
                    }
                }
            }
            AppMode.INTERVAL -> {
                val cfg = settings.intervalConfig
                val setLabel = if (cfg.totalSets == 0) "∞" else "${cfg.totalSets}"
                labelTv.text = if (snap.state == RunState.IDLE) "インターバル設定" else "インターバル（次回リセットで完全適用）"
                valueTv.text = "${cfg.workSeconds}s / ${cfg.restSeconds}s  × $setLabel"
            }
        }
    }

    private fun renderStopwatchPanel(settings: AppSettings, snap: ChronoSnapshot, accent: Int) {
        content.addView(bigDisplayCard("", "", accent))

        if (snap.state == RunState.IDLE) {
            content.addView(
                stepperGrid2x3(
                    accent,
                    listOf(-300L to "-5m", -60L to "-1m", -10L to "-10s", 10L to "+10s", 60L to "+1m", 300L to "+5m")
                ) { delta ->
                    val next = (app.settingsStore.current.startOffsetSeconds + delta).coerceAtLeast(0L)
                    app.settingsStore.update { it.copy(startOffsetSeconds = next) }
                    app.engine.setStartOffsetSeconds(next)
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
            val resetBtn = UiKit.pillButton(context, app, "オフセットを 00:00 に戻す", false, UiKit.TEXT_SECONDARY) {
                app.settingsStore.update { it.copy(startOffsetSeconds = 0L) }
                app.engine.setStartOffsetSeconds(0L)
                onApplied()
                updateBigDisplayInPlace(app.engine.snapshot())
            }.apply {
                visibility = if (settings.startOffsetSeconds > 0L) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = UiKit.dp(context, 10f)
                }
            }
            offsetResetBtn = resetBtn
            content.addView(resetBtn)
        } else if (snap.state == RunState.PAUSED) {
            content.addView(
                stepperGrid2x3(
                    accent,
                    listOf(-60L to "-1m", -10L to "-10s", -1L to "-1s", 1L to "+1s", 10L to "+10s", 60L to "+1m")
                ) { delta ->
                    val ok = app.engine.adjustTimeNanos(delta * TimeFormatter.NANOS_PER_SECOND)
                    if (!ok && delta < 0L && app.engine.currentLaps().isNotEmpty()) {
                        Toast.makeText(context, "最新ラップ地点より前には戻せません", Toast.LENGTH_SHORT).show()
                    }
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
        }

        updateBigDisplayInPlace(snap)

        content.addView(
            UiKit.toggleRow(
                context, app, "マイルストーン通知",
                "指定間隔ごとにリング発光＋X軸2連振動",
                settings.milestone.enabled, accent
            ) { on ->
                app.settingsStore.update { it.copy(milestone = it.milestone.copy(enabled = on)) }
                onApplied()
                renderStructure()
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

    private fun renderTimerPanel(settings: AppSettings, snap: ChronoSnapshot, accent: Int) {
        content.addView(bigDisplayCard("", "", accent))
        updateBigDisplayInPlace(snap)

        val canStep = (snap.state == RunState.IDLE || snap.state == RunState.PAUSED || snap.state == RunState.FINISHED)
        if (canStep) {
            content.addView(
                stepperGrid2x3(
                    accent,
                    listOf(-300L to "-5m", -60L to "-1m", -10L to "-10s", 10L to "+10s", 60L to "+1m", 300L to "+5m")
                ) { delta ->
                    val curState = app.engine.currentState()
                    if (curState == RunState.IDLE) {
                        val cur = app.settingsStore.current.timerDurationSeconds
                        // UI-051: Clean snap from 1s floor (+10s -> 10s, +1m -> 60s, not :x1)
                        val next = if (cur == 1L && delta >= 10L) delta else (cur + delta).coerceAtLeast(1L)
                        app.settingsStore.update { it.copy(timerDurationSeconds = next) }
                        app.engine.syncModeConfigFromSettings()
                    } else {
                        // UI-046: Adjust remaining time non-destructively when paused/finished
                        app.engine.adjustTimeNanos(delta * TimeFormatter.NANOS_PER_SECOND)
                    }
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
        }

        content.addView(
            UiKit.optionChipsRow(
                context, app, "クイックプリセット",
                listOf(60L to "1分", 180L to "3分", 300L to "5分", 600L to "10分", 1500L to "25分", 3600L to "60分"),
                settings.timerDurationSeconds, accent
            ) { sec ->
                applyTimerPresetSafely(sec)
            }
        )
        content.addView(
            UiKit.toggleRow(
                context, app, "時間超過 (Overtime) 継続",
                "00:00 到達後もマイナス経過をカウント",
                settings.timerAllowOvertime, accent
            ) { on ->
                val updated = app.settingsStore.update { it.copy(timerAllowOvertime = on) }
                // UI-053: Immediately reconcile running/paused overtime state
                app.engine.onSettingsChanged(updated)
                onApplied()
                updateBigDisplayInPlace(app.engine.snapshot())
            }
        )
    }

    private fun applyTimerPresetSafely(sec: Long) {
        val st = app.engine.currentState()
        if (st == RunState.IDLE) {
            app.settingsStore.update { it.copy(timerDurationSeconds = sec) }
            app.engine.syncModeConfigFromSettings()
            onApplied()
            updateBigDisplayInPlace(app.engine.snapshot())
            return
        }
        // UI-046: Confirm before resetting an active/paused timer countdown
        dismissChildDialog()
        activeConfirmDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("プリセットを適用しますか？")
            .setMessage("進行中のタイマーをリセットして新しい時間に変更します。")
            .setPositiveButton("適用する") { _, _ ->
                app.settingsStore.update { it.copy(timerDurationSeconds = sec) }
                app.engine.reset(force = true)
                onApplied()
                renderStructure()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun renderIntervalPanel(settings: AppSettings, snap: ChronoSnapshot, accent: Int) {
        val cfg = settings.intervalConfig
        content.addView(bigDisplayCard("", "", accent))
        updateBigDisplayInPlace(snap)

        // UI-047: Live-update bigDisplayCard during drag; commit cleanly on release without wiping active runs per pixel
        content.addView(
            UiKit.sliderRow(
                context, app, "WORK (ワーク)", { "${it}秒" }, 5, 300, cfg.workSeconds.coerceIn(5, 300), accent,
                onCommit = { w ->
                    app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w)) }
                    if (app.engine.currentState() == RunState.IDLE) app.engine.syncModeConfigFromSettings()
                    onApplied()
                }
            ) { w ->
                val cur = app.settingsStore.current.intervalConfig
                val setLabel = if (cur.totalSets == 0) "∞" else "${cur.totalSets}"
                bigCardValueTv?.text = "${w}s / ${cur.restSeconds}s  × $setLabel"
            }
        )
        content.addView(
            UiKit.sliderRow(
                context, app, "REST (レスト)", { "${it}秒" }, 0, 180, cfg.restSeconds.coerceIn(0, 180), accent,
                onCommit = { r ->
                    app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(restSeconds = r)) }
                    if (app.engine.currentState() == RunState.IDLE) app.engine.syncModeConfigFromSettings()
                    onApplied()
                }
            ) { r ->
                val cur = app.settingsStore.current.intervalConfig
                val setLabel = if (cur.totalSets == 0) "∞" else "${cur.totalSets}"
                bigCardValueTv?.text = "${cur.workSeconds}s / ${r}s  × $setLabel"
            }
        )
        content.addView(
            UiKit.optionChipsRow(
                context, app, "セット数",
                listOf(0 to "無限 ∞", 4 to "4", 6 to "6", 8 to "8", 10 to "10", 12 to "12"),
                cfg.totalSets, accent
            ) { sets ->
                app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(totalSets = sets)) }
                if (app.engine.currentState() == RunState.IDLE) app.engine.syncModeConfigFromSettings()
                onApplied()
                updateBigDisplayInPlace(app.engine.snapshot())
            }
        )
        content.addView(
            UiKit.toggleRow(
                context, app, "フェーズ自動継続",
                "OFF時はWORK/REST切替ごとに一時停止",
                cfg.autoContinue, accent
            ) { auto ->
                app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(autoContinue = auto)) }
                onApplied()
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
                applyIntervalPresetSafely(w, r, sets)
            }
        )
    }

    private fun applyIntervalPresetSafely(w: Int, r: Int, sets: Int) {
        val st = app.engine.currentState()
        if (st == RunState.IDLE) {
            app.settingsStore.update {
                it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w, restSeconds = r, totalSets = sets))
            }
            app.engine.syncModeConfigFromSettings()
            onApplied()
            renderStructure()
            return
        }
        dismissChildDialog()
        activeConfirmDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("プリセットを適用しますか？")
            .setMessage("進行中のインターバルをリセットしてプリセットに変更します。")
            .setPositiveButton("適用する") { _, _ ->
                app.settingsStore.update {
                    it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w, restSeconds = r, totalSets = sets))
                }
                app.engine.reset(force = true)
                onApplied()
                renderStructure()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun bigDisplayCard(label: String, value: String, accent: Int): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBox(context, 0xFF000000.toInt(), UiKit.BORDER_HAIRLINE, 16f)
            setPadding(UiKit.dp(context, 16f), UiKit.dp(context, 14f), UiKit.dp(context, 16f), UiKit.dp(context, 14f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 10f)
            }
        }
        val lbl = TextView(context).apply {
            text = label
            textSize = 10.5f
            letterSpacing = 0.10f
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.mono(500)
        }
        val valTv = TextView(context).apply {
            text = value
            textSize = 28f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(accent)
            typeface = app.fontManager.getTypeface(app.settingsStore.current.fontChoice, 380, 32)
            fontFeatureSettings = "tnum"
            setPadding(0, UiKit.dp(context, 4f), 0, 0)
        }
        bigCardLabelTv = lbl
        bigCardValueTv = valTv
        card.addView(lbl)
        card.addView(valTv)
        return card
    }

    /**
     * UI-050: Balanced 2x3 stepper grid ensures buttons never wrap/clip on narrow widths or 200% font scale.
     */
    private fun stepperGrid2x3(accent: Int, steps: List<Pair<Long, String>>, onStep: (Long) -> Unit): LinearLayout {
        val grid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 10f)
            }
        }
        val rows = steps.chunked(3)
        for ((rIdx, rowSteps) in rows.withIndex()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (rIdx < rows.lastIndex) bottomMargin = UiKit.dp(context, 6f)
                }
            }
            for ((idx, pair) in rowSteps.withIndex()) {
                val (delta, lbl) = pair
                row.addView(UiKit.pillButton(context, app, lbl, false, accent) { onStep(delta) }.apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx < rowSteps.lastIndex) marginEnd = UiKit.dp(context, 6f)
                    }
                })
            }
            grid.addView(row)
        }
        return grid
    }
}
