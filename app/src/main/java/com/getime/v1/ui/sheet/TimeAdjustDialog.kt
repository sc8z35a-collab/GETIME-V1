package com.getime.v1.ui.sheet

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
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
 * Ultra-minimal v2.2.0 TimeAdjustDialog (TMR & INT ONLY — SW adjustment panel completely removed).
 * - TMR: ONLY 1m / 5m / 10m steppers (-10m/-5m/-1m & +1m/+5m/+10m). No quick presets, no prestart, no overtime toggle (always ON).
 * - INT: WORK up to 1800s (30m) & REST up to 1800s (30m) with 5s-step SeekBar + inline -1m/+1m chips + セット数.
 *        No interval presets, no prestart, no autoContinue toggle (always ON).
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
    private var lastRenderedMode: AppMode? = null
    private var lastRenderedState: RunState? = null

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
        if (app.engine.currentMode() == AppMode.STOPWATCH) {
            dismiss()
            return
        }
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
        try {
            app.engine.removeListener(this)
        } catch (_: Exception) {
        }
        app.settingsStore.flush(sync = false)
        super.onStop()
    }

    override fun onStateChanged(snapshot: ChronoSnapshot) {
        mainHandler.post {
            if (!isShowing) return@post
            if (snapshot.mode == AppMode.STOPWATCH) {
                dismiss()
                return@post
            }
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

        if (snap.mode == AppMode.STOPWATCH) {
            content.removeAllViews()
            if (isShowing) dismiss()
            return
        }

        bigCardLabelTv = null
        bigCardValueTv = null
        content.removeAllViews()

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 12f))
        }
        header.addView(TextView(context).apply {
            text = "${snap.mode.shortCode} · 調整"
            textSize = 12f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "完了", true, accent) { dismiss() })
        content.addView(header)

        when (snap.mode) {
            AppMode.TIMER -> renderTimerPanel(snap, accent)
            AppMode.INTERVAL -> renderIntervalPanel(settings, snap, accent)
            AppMode.STOPWATCH -> {}
        }
    }

    private fun updateBigDisplayInPlace(snap: ChronoSnapshot) {
        val labelTv = bigCardLabelTv ?: return
        val valueTv = bigCardValueTv ?: return
        val settings = app.settingsStore.current

        when (snap.mode) {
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
                        valueTv.text = TimeFormatter.formatCompact(
                            snap.displayNanos,
                            PrecisionMode.SECONDS,
                            roundUpForCountdown = !snap.isOvertime
                        )
                    }
                }
            }
            AppMode.INTERVAL -> {
                val cfg = settings.intervalConfig
                val setLabel = if (cfg.totalSets == 0) "∞" else "${cfg.totalSets}"
                labelTv.text = if (snap.state == RunState.IDLE) "インターバル設定" else "インターバル（次回リセットで完全適用）"
                valueTv.text = formatIntervalSummary(cfg.workSeconds, cfg.restSeconds, setLabel)
            }
            AppMode.STOPWATCH -> {}
        }
    }

    /**
     * TMR panel (v2.2.0): ONLY 1m / 5m / 10m steppers.
     * Overtime is always ON by default; quick presets & prestart removed.
     */
    private fun renderTimerPanel(snap: ChronoSnapshot, accent: Int) {
        content.addView(bigDisplayCard("", "", accent))
        updateBigDisplayInPlace(snap)

        val canStep = (snap.state == RunState.IDLE || snap.state == RunState.PAUSED || snap.state == RunState.FINISHED)
        if (canStep) {
            content.addView(
                stepperGrid2x3(
                    accent,
                    listOf(
                        -600L to "-10m", -300L to "-5m", -60L to "-1m",
                        60L to "+1m", 300L to "+5m", 600L to "+10m"
                    )
                ) { delta ->
                    val curState = app.engine.currentState()
                    if (curState == RunState.IDLE) {
                        val cur = app.settingsStore.current.timerDurationSeconds
                        val next = (cur + delta).coerceIn(MIN_TIMER_IDLE_SECONDS, AppSettings.MAX_DURATION_SECONDS)
                        app.settingsStore.update { it.copy(timerDurationSeconds = next) }
                        app.engine.syncModeConfigFromSettings()
                    } else {
                        app.engine.adjustTimeNanos(delta * TimeFormatter.NANOS_PER_SECOND)
                    }
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
        }
    }

    /**
     * INT panel (v2.2.0): WORK 5s..1800s (30m), REST 0s..1800s (30m), セット数 ONLY.
     * Presets, prestart, and autoContinue toggle removed.
     */
    private fun renderIntervalPanel(settings: AppSettings, snap: ChronoSnapshot, accent: Int) {
        val cfg = settings.intervalConfig
        content.addView(bigDisplayCard("", "", accent))
        updateBigDisplayInPlace(snap)

        content.addView(
            intervalDurationSliderCard(
                title = "WORK (最大30分)",
                minSec = 5,
                maxSec = IntervalConfig.MAX_INTERVAL_PHASE_SECONDS,
                initialSec = cfg.workSeconds.coerceIn(5, IntervalConfig.MAX_INTERVAL_PHASE_SECONDS),
                accent = accent,
                onPreview = { w ->
                    val cur = app.settingsStore.current.intervalConfig
                    val setLabel = if (cur.totalSets == 0) "∞" else "${cur.totalSets}"
                    bigCardValueTv?.text = formatIntervalSummary(w, cur.restSeconds, setLabel)
                },
                onCommit = { w ->
                    app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(workSeconds = w)) }
                    if (app.engine.currentState() == RunState.IDLE) app.engine.syncModeConfigFromSettings()
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
        )

        content.addView(
            intervalDurationSliderCard(
                title = "REST (最大30分)",
                minSec = 0,
                maxSec = IntervalConfig.MAX_INTERVAL_PHASE_SECONDS,
                initialSec = cfg.restSeconds.coerceIn(0, IntervalConfig.MAX_INTERVAL_PHASE_SECONDS),
                accent = accent,
                onPreview = { r ->
                    val cur = app.settingsStore.current.intervalConfig
                    val setLabel = if (cur.totalSets == 0) "∞" else "${cur.totalSets}"
                    bigCardValueTv?.text = formatIntervalSummary(cur.workSeconds, r, setLabel)
                },
                onCommit = { r ->
                    app.settingsStore.update { it.copy(intervalConfig = it.intervalConfig.copy(restSeconds = r)) }
                    if (app.engine.currentState() == RunState.IDLE) app.engine.syncModeConfigFromSettings()
                    onApplied()
                    updateBigDisplayInPlace(app.engine.snapshot())
                }
            )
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
    }

    /**
     * Precision 5s-step duration card (5s..1800s / 0s..1800s) with inline -1m / +1m micro-steppers
     * so both fine short intervals and long 30-minute intervals are effortless to dial in.
     */
    private fun intervalDurationSliderCard(
        title: String,
        minSec: Int,
        maxSec: Int,
        initialSec: Int,
        accent: Int,
        onPreview: (Int) -> Unit,
        onCommit: (Int) -> Unit
    ): LinearLayout {
        val stepSec = 5
        val minStep = (minSec / stepSec).coerceAtLeast(0)
        val maxStep = (maxSec / stepSec).coerceAtLeast(minStep + 1)
        var currentSec = initialSec.coerceIn(minSec, maxSec)

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(UiKit.dp(context, 12f), UiKit.dp(context, 10f), UiKit.dp(context, 12f), UiKit.dp(context, 10f))
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 7f) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = title
            textSize = 12.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(500)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(context).apply {
            text = formatDurationJp(currentSec)
            textSize = 12.5f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            fontFeatureSettings = "tnum"
            setPadding(0, 0, UiKit.dp(context, 8f), 0)
        }

        lateinit var seek: SeekBar

        fun applySteppedSec(targetSec: Int) {
            val clamped = targetSec.coerceIn(minSec, maxSec)
            currentSec = clamped
            valTv.text = formatDurationJp(clamped)
            val stepIdx = ((clamped + stepSec / 2) / stepSec).coerceIn(minStep, maxStep)
            if (seek.progress != stepIdx) {
                seek.progress = stepIdx
            }
            seek.stateDescription = formatDurationJp(clamped)
            onPreview(clamped)
            onCommit(clamped)
        }

        fun miniChip(label: String, deltaSec: Int): TextView = TextView(context).apply {
            text = label
            textSize = 10.5f
            gravity = Gravity.CENTER
            minHeight = UiKit.dp(context, 34f)
            minWidth = UiKit.dp(context, 42f)
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.mono(600)
            setPadding(UiKit.dp(context, 8f), UiKit.dp(context, 4f), UiKit.dp(context, 8f), UiKit.dp(context, 4f))
            background = UiKit.rippleRoundedBox(context, UiKit.BG_CHIP, UiKit.BORDER_HAIRLINE, 14f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = UiKit.dp(context, 5f) }
            setOnClickListener {
                applySteppedSec(currentSec + deltaSec)
                app.hapticEngine.playUiTick(app.settingsStore.current)
            }
        }

        header.addView(titleTv)
        header.addView(valTv)
        header.addView(miniChip("-1m", -60))
        header.addView(miniChip("+1m", 60))

        seek = SeekBar(context).apply {
            min = minStep
            max = maxStep
            progress = ((currentSec + stepSec / 2) / stepSec).coerceIn(minStep, maxStep)
            contentDescription = title
            stateDescription = formatDurationJp(currentSec)
            minimumHeight = UiKit.dp(context, 44f)
            setPadding(UiKit.dp(context, 4f), UiKit.dp(context, 8f), UiKit.dp(context, 4f), UiKit.dp(context, 4f))
            thumbTintList = ColorStateList.valueOf(accent)
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val sec = (p * stepSec).coerceIn(minSec, maxSec)
                    currentSec = sec
                    val formatted = formatDurationJp(sec)
                    valTv.text = formatted
                    stateDescription = formatted
                    onPreview(sec)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val sec = ((sb?.progress ?: minStep) * stepSec).coerceIn(minSec, maxSec)
                    currentSec = sec
                    onCommit(sec)
                }
            })
        }

        box.addView(header)
        box.addView(seek)
        return box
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
            textSize = 26f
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

    private fun stepperGrid2x3(accent: Int, steps: List<Pair<Long, String>>, onStep: (Long) -> Unit): LinearLayout {
        val grid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = UiKit.dp(context, 6f)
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

    private fun formatDurationJp(sec: Int): String {
        val m = sec / 60
        val s = sec % 60
        return when {
            m > 0 && s == 0 -> "${m}分"
            m > 0 -> "${m}分${s}秒"
            else -> "${s}秒"
        }
    }

    private fun formatIntervalSummary(workSec: Int, restSec: Int, setLabel: String): String {
        fun mmss(sec: Int): String {
            val m = sec / 60
            val s = sec % 60
            val ms = if (m < 10) "0$m" else "$m"
            val ss = if (s < 10) "0$s" else "$s"
            return "$ms:$ss"
        }
        return "${mmss(workSec)} / ${mmss(restSec)}  × $setLabel"
    }

    companion object {
        private const val MIN_TIMER_IDLE_SECONDS = 60L // 1m floor for clean 1m/5m/10m stepping
    }
}
