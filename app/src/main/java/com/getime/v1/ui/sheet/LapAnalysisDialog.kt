package com.getime.v1.ui.sheet

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.R
import com.getime.v1.engine.LapAnalyzer
import com.getime.v1.model.CopyFormat
import com.getime.v1.model.LapRecord
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.view.SparklineView

/**
 * Full-featured Lap & Split Analysis Sheet (Q17-B, Q21-A):
 * - Sparkline trend chart
 * - Best / Worst / Average / Median / StdDev statistics
 * - Optional distance -> auto min/km pace & km/h speed calculation
 * - Virtualized ListView (handles tens of thousands of laps at 120Hz) with tap-to-edit lap notes
 * - One-tap clipboard copy in Plain / CSV / Markdown format + manual save to History
 */
class LapAnalysisDialog(
    context: Context,
    private val app: GetimeApp
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    private var copyFormat: CopyFormat = CopyFormat.PLAIN
    private lateinit var sparkline: SparklineView
    private lateinit var statsGrid: LinearLayout
    private lateinit var paceResultTv: TextView
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var adapter: LapListAdapter

    init {
        buildUi()
        refreshData()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.setGravity(Gravity.BOTTOM)
    }

    private fun buildUi() {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            setPadding(UiKit.dp(context, 16f), UiKit.dp(context, 40f), UiKit.dp(context, 16f), UiKit.dp(context, 20f))
        }

        // Top handle + Header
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
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(UiKit.pillButton(context, app, "履歴に保存", false, accent) {
            val savedId = app.engine.archiveCurrentSession()
            if (savedId != null) {
                Toast.makeText(context, "現在の記録を履歴に保存しました", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "保存する計測データがありません", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = UiKit.dp(context, 8f) }
        })
        header.addView(UiKit.pillButton(context, app, "閉じる", false, accent) { dismiss() })
        root.addView(header)

        // Sparkline box
        val sparkBox = LinearLayout(context).apply {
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

        // Stats grid (Best / Worst / Avg / Median / SD)
        statsGrid = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
            setPadding(UiKit.dp(context, 12f), UiKit.dp(context, 10f), UiKit.dp(context, 12f), UiKit.dp(context, 10f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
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
        val distInitial = if (settings.lastDistanceMeters > 0.0) settings.lastDistanceMeters.toInt().toString() else ""
        val distInput = UiKit.darkEditText(context, app, "距離(m) 例:1000", distInitial, numeric = true).apply {
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 122f), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        paceResultTv = TextView(context).apply {
            textSize = 11.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.mono(500)
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = UiKit.dp(context, 10f)
            }
        }
        var pendingSave: Runnable? = null
        distInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val meters = s?.toString()?.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                updatePaceText(meters)
                pendingSave?.let { distInput.removeCallbacks(it) }
                val saveTask = Runnable {
                    if (app.settingsStore.current.lastDistanceMeters != meters) {
                        app.settingsStore.update { it.copy(lastDistanceMeters = meters) }
                    }
                }
                pendingSave = saveTask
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
                val lap = this@LapAnalysisDialog.adapter.getItem(position)
                showNoteEditor(lap)
            }
        }
        root.addView(emptyTv)
        root.addView(listView)

        // Bottom clipboard export bar (Q21-A: Plain / CSV / Markdown copy)
        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(context, 10f), 0, 0)
        }

        val formatChips = mutableListOf<Pair<CopyFormat, TextView>>()
        fun renderFormatChips() {
            for ((fmt, tv) in formatChips) {
                val sel = fmt == copyFormat
                tv.setTextColor(if (sel) (if (UiKit.isLight(accent)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()) else UiKit.TEXT_SECONDARY)
                tv.background = UiKit.roundedBox(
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
                typeface = app.fontManager.mono(600)
                setPadding(UiKit.dp(context, 10f), UiKit.dp(context, 7f), UiKit.dp(context, 10f), UiKit.dp(context, 7f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
                setOnClickListener {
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

        bottomBar.addView(UiKit.pillButton(context, app, "クリップボードにコピー", true, accent) {
            val snap = app.engine.snapshot()
            val s = app.settingsStore.current
            val text = LapAnalyzer.formatForClipboard(
                title = snap.mode.jpLabel,
                totalNanos = snap.totalElapsedNanos,
                downtimeNanos = snap.downtimeNanos,
                laps = snap.laps,
                distanceMeters = s.lastDistanceMeters,
                precision = s.precisionMode,
                format = copyFormat
            )
            UiKit.copyToClipboard(context, "GETIME V1 Laps", text)
        })

        root.addView(bottomBar)
        setContentView(root)
    }

    fun refreshData() {
        val snap = app.engine.snapshot()
        val settings = app.settingsStore.current
        val laps = snap.laps
        val stats = LapAnalyzer.analyze(laps)
        val accent = settings.activeAccentColor

        sparkline.visibility = if (laps.size >= 2) View.VISIBLE else View.GONE
        if (laps.size >= 2) {
            sparkline.setData(laps, stats.averageLapNanos, stats.bestLapIndex, stats.worstLapIndex, accent)
        }

        statsGrid.removeAllViews()
        if (laps.isNotEmpty()) {
            val row1 = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            row1.addView(statCell("最速 BEST", TimeFormatter.formatCompact(stats.bestLapNanos, settings.precisionMode), accent))
            row1.addView(statCell("最遅 SLOW", TimeFormatter.formatCompact(stats.worstLapNanos, settings.precisionMode), UiKit.TEXT_SECONDARY))
            row1.addView(statCell("平均 AVG", TimeFormatter.formatCompact(stats.averageLapNanos, settings.precisionMode), UiKit.TEXT_PRIMARY))

            val row2 = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, UiKit.dp(context, 8f), 0, 0)
            }
            row2.addView(statCell("中央値 MED", TimeFormatter.formatCompact(stats.medianLapNanos, settings.precisionMode), UiKit.TEXT_PRIMARY))
            row2.addView(statCell("標準偏差 SD", "±${TimeFormatter.formatCompact(stats.stdDevNanos, settings.precisionMode)}", UiKit.TEXT_SECONDARY))
            row2.addView(statCell("ラップ数", "${stats.count}", UiKit.TEXT_PRIMARY))

            statsGrid.addView(row1)
            statsGrid.addView(row2)
            statsGrid.visibility = View.VISIBLE
        } else {
            statsGrid.visibility = View.GONE
        }

        updatePaceText(settings.lastDistanceMeters)

        emptyTv.visibility = if (laps.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (laps.isEmpty()) View.GONE else View.VISIBLE
        // Show newest lap at top for rapid inspection
        adapter.submit(laps.asReversed(), stats.bestLapIndex, stats.worstLapIndex)
    }

    private fun updatePaceText(distanceMeters: Double) {
        val snap = app.engine.snapshot()
        val basisNanos = if (snap.totalElapsedNanos > 0L) snap.totalElapsedNanos else snap.displayNanos
        if (distanceMeters <= 0.0 || basisNanos <= 0L) {
            paceResultTv.text = "距離入力でペース＆時速を自動計算"
            paceResultTv.setTextColor(UiKit.TEXT_MUTED)
        } else {
            val pace = TimeFormatter.formatPacePerKm(basisNanos, distanceMeters)
            val spd = TimeFormatter.formatSpeedKmh(basisNanos, distanceMeters)
            paceResultTv.text = "$pace   ·   $spd"
            paceResultTv.setTextColor(app.settingsStore.current.activeAccentColor)
        }
    }

    private fun statCell(label: String, value: String, valueColor: Int): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(context).apply {
                text = label
                textSize = 9.5f
                letterSpacing = 0.08f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(500)
            })
            addView(TextView(context).apply {
                text = value
                textSize = 12.5f
                setTextColor(valueColor)
                typeface = app.fontManager.mono(600)
                fontFeatureSettings = "tnum"
                setPadding(0, UiKit.dp(context, 2f), 0, 0)
            })
        }
    }

    private fun showNoteEditor(lap: LapRecord) {
        val input = UiKit.darkEditText(context, app, "ラップ #${lap.index} の一言メモ", lap.note)
        val container = FrameLayout(context).apply {
            val p = UiKit.dp(context, 16f)
            setPadding(p, UiKit.dp(context, 8f), p, 0)
            addView(input)
        }
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("ラップ #${lap.index} メモ")
            .setView(container)
            .setPositiveButton("保存") { _, _ ->
                app.engine.updateLapNote(lap.index, input.text.toString())
                refreshData()
            }
            .setNegativeButton("キャンセル", null)
            .show()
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
                val idxTv = TextView(context).apply {
                    textSize = 11.5f
                    typeface = app.fontManager.mono(650)
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 46f), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                val lapTv = TextView(context).apply {
                    textSize = 14f
                    typeface = app.fontManager.mono(600)
                    fontFeatureSettings = "tnum"
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val deltaTv = TextView(context).apply {
                    textSize = 11f
                    typeface = app.fontManager.mono(500)
                    fontFeatureSettings = "tnum"
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 78f), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                val splitTv = TextView(context).apply {
                    textSize = 11.5f
                    typeface = app.fontManager.mono(450)
                    fontFeatureSettings = "tnum"
                    setTextColor(UiKit.TEXT_SECONDARY)
                    gravity = Gravity.END
                    layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 90f), ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                top.addView(idxTv)
                top.addView(lapTv)
                top.addView(deltaTv)
                top.addView(splitTv)

                val noteTv = TextView(context).apply {
                    textSize = 11f
                    typeface = app.fontManager.uiRegular(400)
                    setTextColor(UiKit.TEXT_SECONDARY)
                    setPadding(UiKit.dp(context, 46f), UiKit.dp(context, 3f), 0, 0)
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

            holder.idxTv.text = "#${lap.index.toString().padStart(2, '0')}"
            holder.idxTv.setTextColor(
                when (lap.index) {
                    bestIdx -> accent
                    worstIdx -> UiKit.TEXT_MUTED
                    else -> UiKit.TEXT_SECONDARY
                }
            )
            holder.lapTv.text = TimeFormatter.formatCompact(lap.lapNanos, settings.precisionMode)
            holder.lapTv.setTextColor(if (lap.index == bestIdx) accent else UiKit.TEXT_PRIMARY)

            val delta = lap.deltaFromPrevNanos
            if (delta != null) {
                holder.deltaTv.text = TimeFormatter.formatDelta(delta, settings.precisionMode)
                holder.deltaTv.setTextColor(if (delta < 0L) accent else UiKit.TEXT_MUTED)
            } else {
                holder.deltaTv.text = "—"
                holder.deltaTv.setTextColor(UiKit.TEXT_MUTED)
            }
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
}
