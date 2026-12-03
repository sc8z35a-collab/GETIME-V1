package com.getime.v1.ui.sheet

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.LapAnalyzer
import com.getime.v1.model.CopyFormat
import com.getime.v1.model.LapRecord
import com.getime.v1.model.PrecisionMode
import com.getime.v1.model.RunState
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import com.getime.v1.ui.view.SparklineView
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Full-featured Lap & Split Analysis Sheet.
 * Fixes UI-055..UI-063 & OS-66:
 * - Opaque Theme.Getime.Sheet + dynamic WindowInsets padding
 * - Tracked showNoteEditor AlertDialog with session-timestamp guard (zero leak / zero cross-session overwrite)
 * - Immediate distance flush on Copy / Save / Dismiss + finite Double parsing (no .toInt() truncation)
 * - Pace uses strictly totalElapsedNanos (never IDLE Timer countdown displayNanos) + 500ms live running refresh
 * - Async off-UI SQLite save with double-tap guard
 * - Hides entire sparkBox container when < 2 laps; updates 6 stats cells in-place; hasStableIds = true
 * - Flexible weighted lap row columns prevent wrapping/clipping at MICROSECONDS / hours / #1000+
 */
class LapAnalysisDialog(
    context: Context,
    private val app: GetimeApp
) : Dialog(context, R.style.Theme_Getime_Sheet) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var copyFormat: CopyFormat = CopyFormat.PLAIN
    private var currentDistanceMeters: Double = 0.0
    private var pendingDistanceSave: Runnable? = null
    private var isSavingHistory: Boolean = false
    private var activeNoteDialog: AlertDialog? = null

    private lateinit var sparkBox: LinearLayout
    private lateinit var sparkline: SparklineView
    private lateinit var statsGrid: LinearLayout
    private lateinit var bestStatTv: TextView
    private lateinit var worstStatTv: TextView
    private lateinit var avgStatTv: TextView
    private lateinit var medStatTv: TextView
    private lateinit var sdStatTv: TextView
    private lateinit var countStatTv: TextView
    private lateinit var distInput: EditText
    private lateinit var paceResultTv: TextView
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var adapter: LapListAdapter

    private val livePaceTicker = object : Runnable {
        override fun run() {
            if (!isShowing) return
            updatePaceText(currentDistanceMeters)
            if (app.engine.currentState() == RunState.RUNNING) {
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    init {
        currentDistanceMeters = sanitizeDistance(app.settingsStore.current.lastDistanceMeters)
        buildUi()
        refreshData()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        (context as? MainActivity)?.notifyUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.isNavigationBarContrastEnforced = false
        scheduleLivePaceTicker()
    }

    override fun onStop() {
        mainHandler.removeCallbacksAndMessages(null)
        flushDistanceImmediately()
        dismissNoteDialog()
        super.onStop()
    }

    override fun dismiss() {
        flushDistanceImmediately()
        dismissNoteDialog()
        super.dismiss()
    }

    private fun dismissNoteDialog() {
        try {
            activeNoteDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeNoteDialog = null
    }

    private fun scheduleLivePaceTicker() {
        mainHandler.removeCallbacks(livePaceTicker)
        if (app.engine.currentState() == RunState.RUNNING) {
            mainHandler.postDelayed(livePaceTicker, 500L)
        }
    }

    private fun sanitizeDistance(raw: Double): Double =
        if (raw.isFinite() && raw >= 0.0) raw.coerceAtMost(1_000_000_000.0) else 0.0

    private fun flushDistanceImmediately() {
        pendingDistanceSave?.let {
            if (::distInput.isInitialized) distInput.removeCallbacks(it)
            pendingDistanceSave = null
        }
        if (app.settingsStore.current.lastDistanceMeters != currentDistanceMeters) {
            app.settingsStore.update { it.copy(lastDistanceMeters = currentDistanceMeters) }
        }
    }

    private fun buildUi() {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
        }
        UiKit.applySheetWindowInsets(root, baseLeftDp = 16f, baseTopDp = 12f, baseRightDp = 16f, baseBottomDp = 16f)

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 12f))
        }
        header.addView(TextView(context).apply {
            text = "LAP & SPLIT ANALYSIS"
            textSize = 12f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "履歴に保存", false, accent) {
            saveCurrentSessionAsync()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = UiKit.dp(context, 8f) }
        })
        header.addView(UiKit.pillButton(context, app, "閉じる", false, accent) { dismiss() })
        root.addView(header)

        // Sparkline box (hidden completely when < 2 laps, UI-061)
        sparkBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            setPadding(UiKit.dp(context, 10f), UiKit.dp(context, 8f), UiKit.dp(context, 10f), UiKit.dp(context, 8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
        sparkline = SparklineView(context)
        sparkBox.addView(sparkline)
        root.addView(sparkBox)

        // Fixed 6-cell stats grid updated in-place (zero view churn, UI-063)
        statsGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            setPadding(UiKit.dp(context, 12f), UiKit.dp(context, 10f), UiKit.dp(context, 12f), UiKit.dp(context, 10f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
        val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        bestStatTv = createStatCell(row1, "最速 BEST", accent)
        worstStatTv = createStatCell(row1, "最遅 SLOW", UiKit.TEXT_SECONDARY)
        avgStatTv = createStatCell(row1, "平均 AVG", UiKit.TEXT_PRIMARY)

        val row2 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, UiKit.dp(context, 8f), 0, 0)
        }
        medStatTv = createStatCell(row2, "中央値 MED", UiKit.TEXT_PRIMARY)
        sdStatTv = createStatCell(row2, "標準偏差 SD", UiKit.TEXT_SECONDARY)
        countStatTv = createStatCell(row2, "ラップ数", UiKit.TEXT_PRIMARY)
        statsGrid.addView(row1)
        statsGrid.addView(row2)
        root.addView(statsGrid)

        // Pace & Speed calculator bar
        val paceBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            setPadding(UiKit.dp(context, 10f), UiKit.dp(context, 8f), UiKit.dp(context, 10f), UiKit.dp(context, 8f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
        // UI-062: Format distance preserving decimals without .toInt() truncation
        val distInitial = formatEditableDistance(currentDistanceMeters)
        distInput = UiKit.darkEditText(context, app, "距離(m) 例:1000", distInitial, numeric = true, maxLength = 12).apply {
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 126f), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        paceResultTv = TextView(context).apply {
            textSize = 11.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.mono(500)
            gravity = Gravity.END
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(context, 10f)
            }
        }
        distInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val parsed = s?.toString()?.trim()?.toDoubleOrNull()
                val meters = if (parsed != null) sanitizeDistance(parsed) else 0.0
                currentDistanceMeters = meters
                updatePaceText(meters)
                pendingDistanceSave?.let { distInput.removeCallbacks(it) }
                val saveTask = Runnable {
                    pendingDistanceSave = null
                    if (app.settingsStore.current.lastDistanceMeters != currentDistanceMeters) {
                        app.settingsStore.update { it.copy(lastDistanceMeters = currentDistanceMeters) }
                    }
                }
                pendingDistanceSave = saveTask
                distInput.postDelayed(saveTask, 300L)
            }
        })
        paceBar.addView(distInput)
        paceBar.addView(paceResultTv)
        root.addView(paceBar)

        // Virtualized lap list
        emptyTv = TextView(context).apply {
            text = "ラップ記録はまだありません\n計測中に LAP を押すとここに詳細分析が表示されます"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.uiRegular(400)
            setPadding(0, UiKit.dp(context, 36f), 0, UiKit.dp(context, 36f))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        adapter = LapListAdapter()
        listView = ListView(context).apply {
            divider = null
            dividerHeight = UiKit.dp(context, 5f)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            this.adapter = this@LapAnalysisDialog.adapter
            setOnItemClickListener { _, _, position, _ ->
                if (position in 0 until this@LapAnalysisDialog.adapter.count) {
                    val lap = this@LapAnalysisDialog.adapter.getItem(position)
                    showNoteEditor(lap)
                }
            }
        }
        root.addView(emptyTv)
        root.addView(listView)

        // Bottom clipboard export bar
        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(context, 10f), 0, 0)
        }

        val formatChips = mutableListOf<Pair<CopyFormat, TextView>>()
        fun renderFormatChips() {
            for ((fmt, tv) in formatChips) {
                val sel = fmt == copyFormat
                tv.isSelected = sel
                tv.setTextColor(if (sel) (if (UiKit.isLight(accent)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()) else UiKit.TEXT_SECONDARY)
                tv.background = UiKit.rippleRoundedBox(
                    context,
                    fillColor = if (sel) accent else UiKit.BG_CHIP,
                    strokeColor = if (sel) accent else UiKit.BORDER_HAIRLINE,
                    radiusDp = 16f
                )
            }
        }
        for ((fmt, label) in listOf(CopyFormat.PLAIN to "TXT", CopyFormat.CSV to "CSV", CopyFormat.MARKDOWN to "MD")) {
            val tv = TextView(context).apply {
                text = label
                textSize = 11f
                gravity = Gravity.CENTER
                minHeight = UiKit.dp(context, 40f)
                minWidth = UiKit.dp(context, 44f)
                typeface = app.fontManager.mono(600)
                setPadding(UiKit.dp(context, 10f), UiKit.dp(context, 8f), UiKit.dp(context, 10f), UiKit.dp(context, 8f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
                setOnClickListener {
                    if (copyFormat == fmt) return@setOnClickListener
                    copyFormat = fmt
                    renderFormatChips()
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                }
            }
            formatChips.add(fmt to tv)
            bottomBar.addView(tv)
        }
        renderFormatChips()

        bottomBar.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        bottomBar.addView(UiKit.pillButton(context, app, "コピー", true, accent) {
            flushDistanceImmediately()
            val snap = app.engine.snapshot()
            val s = app.settingsStore.current
            val text = LapAnalyzer.formatForClipboard(
                title = snap.mode.shortCode,
                totalNanos = snap.totalElapsedNanos,
                downtimeNanos = snap.downtimeNanos,
                laps = snap.laps,
                distanceMeters = currentDistanceMeters,
                precision = s.precisionMode,
                format = copyFormat
            )
            UiKit.copyToClipboard(context, "GETIME V1 Laps", text)
        })

        root.addView(bottomBar)
        setContentView(root)
    }

    /**
     * UI-059: Double-tap-guarded async SQLite session save.
     */
    private fun saveCurrentSessionAsync() {
        if (isSavingHistory) return
        flushDistanceImmediately()
        isSavingHistory = true
        saveExecutor.execute {
            val savedId = app.engine.archiveCurrentSession()
            mainHandler.post {
                isSavingHistory = false
                if (!isShowing) return@post
                if (savedId != null) {
                    Toast.makeText(context, "現在の記録を履歴に保存しました", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(context, "保存する計測データがありません", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun refreshData() {
        val snap = app.engine.snapshot()
        val settings = app.settingsStore.current
        val laps = snap.laps
        val stats = LapAnalyzer.analyze(laps)
        val accent = settings.activeAccentColor

        // UI-061: Hide entire sparkBox container when < 2 laps
        sparkBox.visibility = if (laps.size >= 2) View.VISIBLE else View.GONE
        if (laps.size >= 2) {
            sparkline.setData(laps, stats.averageLapNanos, stats.bestLapIndex, stats.worstLapIndex, accent)
        }

        if (laps.isNotEmpty()) {
            bestStatTv.text = TimeFormatter.formatCompact(stats.bestLapNanos, settings.precisionMode)
            bestStatTv.setTextColor(accent)
            worstStatTv.text = TimeFormatter.formatCompact(stats.worstLapNanos, settings.precisionMode)
            avgStatTv.text = TimeFormatter.formatCompact(stats.averageLapNanos, settings.precisionMode)
            medStatTv.text = TimeFormatter.formatCompact(stats.medianLapNanos, settings.precisionMode)
            sdStatTv.text = "±${TimeFormatter.formatCompact(stats.stdDevNanos, settings.precisionMode)}"
            countStatTv.text = "${stats.count}"
            statsGrid.visibility = View.VISIBLE
        } else {
            statsGrid.visibility = View.GONE
        }

        // UI-056: Use live currentDistanceMeters (never revert to stale debounced settings value)
        updatePaceText(currentDistanceMeters)
        scheduleLivePaceTicker()

        emptyTv.visibility = if (laps.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (laps.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(laps.asReversed(), stats.bestLapIndex, stats.worstLapIndex)
    }

    private fun updatePaceText(distanceMeters: Double) {
        val snap = app.engine.snapshot()
        // UI-057: Compute pace strictly from actual elapsed time (never IDLE timer countdown displayNanos)
        val basisNanos = snap.totalElapsedNanos
        if (!distanceMeters.isFinite() || distanceMeters <= 0.0 || basisNanos <= 0L) {
            paceResultTv.text = "距離入力でペース＆時速を自動計算"
            paceResultTv.setTextColor(UiKit.TEXT_MUTED)
        } else {
            val pace = TimeFormatter.formatPacePerKm(basisNanos, distanceMeters)
            val spd = TimeFormatter.formatSpeedKmh(basisNanos, distanceMeters)
            paceResultTv.text = "$pace · $spd"
            paceResultTv.setTextColor(app.settingsStore.current.activeAccentColor)
        }
    }

    private fun createStatCell(parent: LinearLayout, label: String, valueColor: Int): TextView {
        val cell = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = label
                textSize = 9.5f
                letterSpacing = 0.08f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(500)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        val valTv = TextView(context).apply {
            textSize = 12f
            setTextColor(valueColor)
            typeface = app.fontManager.mono(600)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, UiKit.dp(context, 2f), UiKit.dp(context, 4f), 0)
        }
        cell.addView(valTv)
        parent.addView(cell)
        return valTv
    }

    /**
     * UI-055: Tracked single-instance AlertDialog with session identity verification.
     */
    private fun showNoteEditor(lap: LapRecord) {
        dismissNoteDialog()
        val expectedRecordedMs = lap.recordedEpochMillis
        val expectedSplitNs = lap.splitNanos
        val input = UiKit.darkEditText(context, app, "ラップ #${lap.index} の一言メモ", lap.note, maxLength = 80)
        val container = FrameLayout(context).apply {
            val p = UiKit.dp(context, 16f)
            setPadding(p, UiKit.dp(context, 8f), p, 0)
            addView(input)
        }
        activeNoteDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("ラップ #${lap.index} メモ")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                // Verify lap still belongs to the same session before overwriting
                val current = app.engine.currentLaps().firstOrNull { it.index == lap.index }
                if (current != null &&
                    current.recordedEpochMillis == expectedRecordedMs &&
                    current.splitNanos == expectedSplitNs
                ) {
                    app.engine.updateLapNote(lap.index, input.text.toString())
                    refreshData()
                }
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun formatEditableDistance(meters: Double): String {
        if (!meters.isFinite() || meters <= 0.0) return ""
        return if (meters % 1.0 == 0.0) {
            meters.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", meters)
        }
    }

    private inner class LapListAdapter : BaseAdapter() {
        private var items: List<LapRecord> = emptyList()
        private var bestIdx = -1
        private var worstIdx = -1

        fun submit(list: List<LapRecord>, best: Int, worst: Int) {
            items = list
            bestIdx = best
            worstIdx = worst
            notifyDataSetChanged()
        }

        // UI-063: Preserve ListView scroll position across live lap insertions
        override fun hasStableIds(): Boolean = true
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): LapRecord = items[position]
        override fun getItemId(position: Int): Long = items[position].index.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: RowHolder
            val row: LinearLayout
            if (convertView == null) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(UiKit.dp(context, 12f), UiKit.dp(context, 9f), UiKit.dp(context, 12f), UiKit.dp(context, 9f))
                    background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 10f)
                }
                val top = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                // UI-060: Flexible weighted columns + maxLines=1 prevent wrapping/clipping at MICROSECONDS or #1000+
                val idxTv = TextView(context).apply {
                    textSize = 11f
                    typeface = app.fontManager.mono(650)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    minWidth = UiKit.dp(context, 38f)
                    setPadding(0, 0, UiKit.dp(context, 6f), 0)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                val lapTv = TextView(context).apply {
                    textSize = 13.5f
                    typeface = app.fontManager.mono(600)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f)
                }
                val deltaTv = TextView(context).apply {
                    textSize = 10.5f
                    typeface = app.fontManager.mono(500)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    gravity = Gravity.END
                    setPadding(UiKit.dp(context, 4f), 0, UiKit.dp(context, 4f), 0)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f)
                }
                val splitTv = TextView(context).apply {
                    textSize = 11f
                    typeface = app.fontManager.mono(450)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(UiKit.TEXT_SECONDARY)
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f)
                }
                top.addView(idxTv)
                top.addView(lapTv)
                top.addView(deltaTv)
                top.addView(splitTv)

                val noteTv = TextView(context).apply {
                    textSize = 11f
                    typeface = app.fontManager.uiRegular(400)
                    setTextColor(UiKit.TEXT_SECONDARY)
                    setPadding(UiKit.dp(context, 38f), UiKit.dp(context, 3f), 0, 0)
                }
                row.addView(top)
                row.addView(noteTv)
                holder = RowHolder(idxTv, lapTv, deltaTv, splitTv, noteTv)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as RowHolder
            }

            val lap = items[position]
            val settings = app.settingsStore.current
            val accent = settings.activeAccentColor
            val isMicro = settings.precisionMode == PrecisionMode.MICROSECONDS

            holder.idxTv.text = "#${lap.index.toString().padStart(2, '0')}"
            holder.idxTv.setTextColor(
                when (lap.index) {
                    bestIdx -> accent
                    worstIdx -> UiKit.TEXT_MUTED
                    else -> UiKit.TEXT_SECONDARY
                }
            )
            holder.lapTv.textSize = if (isMicro) 11.5f else 13.5f
            holder.lapTv.text = TimeFormatter.formatCompact(lap.lapNanos, settings.precisionMode)
            holder.lapTv.setTextColor(if (lap.index == bestIdx) accent else UiKit.TEXT_PRIMARY)

            val delta = lap.deltaFromPrevNanos
            holder.deltaTv.textSize = if (isMicro) 9.5f else 10.5f
            if (delta != null) {
                holder.deltaTv.text = TimeFormatter.formatDelta(delta, settings.precisionMode)
                holder.deltaTv.setTextColor(if (delta < 0L) accent else UiKit.TEXT_MUTED)
            } else {
                holder.deltaTv.text = "—"
                holder.deltaTv.setTextColor(UiKit.TEXT_MUTED)
            }
            holder.splitTv.textSize = if (isMicro) 10f else 11f
            holder.splitTv.text = TimeFormatter.formatCompact(lap.splitNanos, settings.precisionMode)

            val badge = when (lap.index) {
                bestIdx -> "BEST"
                worstIdx -> "SLOW"
                else -> ""
            }
            val noteCombined = listOfNotNull(
                badge.takeIf { it.isNotEmpty() },
                lap.note.takeIf { it.isNotEmpty() }
            ).joinToString(" · ")

            if (noteCombined.isNotEmpty()) {
                holder.noteTv.visibility = View.VISIBLE
                holder.noteTv.text = noteCombined
                holder.noteTv.setTextColor(if (lap.index == bestIdx) accent else UiKit.TEXT_SECONDARY)
            } else {
                holder.noteTv.visibility = View.GONE
            }

            return row
        }
    }

    private data class RowHolder(
        val idxTv: TextView,
        val lapTv: TextView,
        val deltaTv: TextView,
        val splitTv: TextView,
        val noteTv: TextView
    )

    companion object {
        private val saveExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "getime-lap-save").apply { isDaemon = true }
        }
    }
}
