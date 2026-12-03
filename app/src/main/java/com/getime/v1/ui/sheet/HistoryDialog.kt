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
import com.getime.v1.model.SessionRecord
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.view.SparklineView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unlimited local history dialog (Q20-B, Q21-A):
 * - Instant title/tag search & tag filter chips
 * - Session detail viewer with sparkline, lap notes, title/tag editing, clipboard copy (TXT/CSV/MD)
 * - Side-by-side 2-session comparison mode
 */
class HistoryDialog(
    context: Context,
    private val app: GetimeApp
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    private var searchQuery: String = ""
    private var selectedTag: String = ""
    private var compareMode: Boolean = false
    private val selectedForCompare = mutableListOf<SessionRecord>()

    private lateinit var tagScrollRow: LinearLayout
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var compareBtn: TextView
    private lateinit var adapter: SessionAdapter
    private val dateFormat = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.JAPAN)

    init {
        buildUi()
        reload()
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
    }

    private fun buildUi() {
        val accent = app.settingsStore.current.activeAccentColor

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            setPadding(UiKit.dp(context, 16f), UiKit.dp(context, 40f), UiKit.dp(context, 16f), UiKit.dp(context, 18f))
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, UiKit.dp(context, 10f))
        }
        header.addView(TextView(context).apply {
            text = "HISTORY"
            textSize = 12.5f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(650)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })

        compareBtn = UiKit.pillButton(context, app, "2件比較", false, accent) {
            compareMode = !compareMode
            selectedForCompare.clear()
            updateCompareButtonText()
            adapter.notifyDataSetChanged()
            if (compareMode) {
                Toast.makeText(context, "比較したいセッションを2つタップしてください", Toast.LENGTH_SHORT).show()
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = UiKit.dp(context, 8f) }
        }
        header.addView(compareBtn)
        header.addView(UiKit.pillButton(context, app, "閉じる", false, accent) { dismiss() })
        root.addView(header)

        // Search box
        val searchBox = UiKit.darkEditText(context, app, "タイトル・タグで検索...").apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString() ?: ""
                reloadSessionsOnly()
            }
        })
        root.addView(searchBox)

        // Tag filter row
        val tagScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8f) }
        }
        tagScrollRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tagScroll.addView(tagScrollRow)
        root.addView(tagScroll)

        // List
        emptyTv = TextView(context).apply {
            text = "保存された履歴はまだありません\n計測をリセット（自動保存ON）または分析画面から保存できます"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.uiRegular(400)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        adapter = SessionAdapter()
        listView = ListView(context).apply {
            divider = null
            dividerHeight = UiKit.dp(context, 7f)
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            this.adapter = this@HistoryDialog.adapter
            setOnItemClickListener { _, _, pos, _ ->
                val item = this@HistoryDialog.adapter.getItem(pos)
                if (compareMode) {
                    handleComparePick(item)
                } else {
                    showSessionDetail(item)
                }
            }
        }
        root.addView(emptyTv)
        root.addView(listView)

        setContentView(root)
    }

    private fun updateCompareButtonText() {
        val accent = app.settingsStore.current.activeAccentColor
        compareBtn.text = if (compareMode) "比較中(${selectedForCompare.size}/2)" else "2件比較"
        compareBtn.background = UiKit.roundedBox(
            context,
            fillColor = if (compareMode) accent else UiKit.BG_CHIP,
            strokeColor = if (compareMode) accent else UiKit.BORDER_HAIRLINE,
            radiusDp = 20f
        )
        compareBtn.setTextColor(
            if (compareMode) (if (UiKit.isLight(accent)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
            else UiKit.TEXT_PRIMARY
        )
    }

    private fun handleComparePick(item: SessionRecord) {
        if (selectedForCompare.any { it.id == item.id }) {
            selectedForCompare.removeAll { it.id == item.id }
        } else {
            selectedForCompare.add(item)
        }
        updateCompareButtonText()
        adapter.notifyDataSetChanged()

        if (selectedForCompare.size == 2) {
            val a = selectedForCompare[0]
            val b = selectedForCompare[1]
            compareMode = false
            selectedForCompare.clear()
            updateCompareButtonText()
            adapter.notifyDataSetChanged()
            showComparisonDialog(a, b)
        }
    }

    private fun showComparisonDialog(a: SessionRecord, b: SessionRecord) {
        val text = LapAnalyzer.formatComparison(a, b, app.settingsStore.current.precisionMode)
        val tv = TextView(context).apply {
            this.text = text
            textSize = 12f
            typeface = app.fontManager.mono(450)
            setTextColor(UiKit.TEXT_PRIMARY)
            val p = UiKit.dp(context, 16f)
            setPadding(p, p, p, p)
        }
        val scroll = ScrollView(context).apply { addView(tv) }
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("セッション比較")
            .setView(scroll)
            .setPositiveButton("コピー") { _, _ ->
                UiKit.copyToClipboard(context, "GETIME Compare", text)
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showSessionDetail(session: SessionRecord) {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor
        val stats = LapAnalyzer.analyze(session.laps)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            val p = UiKit.dp(context, 16f)
            setPadding(p, p, p, p)
        }

        val titleTv = TextView(context).apply {
            text = session.title
            textSize = 15.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(600)
        }
        val metaTv = TextView(context).apply {
            val tagStr = if (session.tag.isNotBlank()) "  ·  #${session.tag}" else ""
            text = "${session.mode.shortLabel}$tagStr  ·  ${dateFormat.format(Date(session.createdEpochMillis))}"
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            typeface = app.fontManager.mono(450)
            setPadding(0, UiKit.dp(context, 3f), 0, UiKit.dp(context, 10f))
        }
        val totalTv = TextView(context).apply {
            text = TimeFormatter.formatCompact(session.totalNanos, settings.precisionMode)
            textSize = 28f
            setTextColor(accent)
            typeface = app.fontManager.getTypeface(settings.fontChoice, 450, 28)
            fontFeatureSettings = "tnum"
        }

        container.addView(titleTv)
        container.addView(metaTv)
        container.addView(totalTv)

        if (session.downtimeNanos > 0L) {
            container.addView(TextView(context).apply {
                text = "一時停止合計: ${TimeFormatter.formatCompact(session.downtimeNanos, settings.precisionMode)}"
                textSize = 11.5f
                setTextColor(UiKit.TEXT_SECONDARY)
                typeface = app.fontManager.mono(450)
                setPadding(0, UiKit.dp(context, 2f), 0, UiKit.dp(context, 8f))
            })
        }

        if (session.laps.size >= 2) {
            val spark = SparklineView(context).apply {
                setData(session.laps, stats.averageLapNanos, stats.bestLapIndex, stats.worstLapIndex, accent)
            }
            container.addView(spark)
        }

        val reportText = LapAnalyzer.formatForClipboard(
            title = session.title,
            totalNanos = session.totalNanos,
            downtimeNanos = session.downtimeNanos,
            laps = session.laps,
            distanceMeters = session.distanceMeters,
            precision = settings.precisionMode,
            format = CopyFormat.PLAIN
        )

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(context, 240f)
            ).apply { topMargin = UiKit.dp(context, 8f) }
            addView(TextView(context).apply {
                text = reportText
                textSize = 11.5f
                setTextColor(UiKit.TEXT_PRIMARY)
                typeface = app.fontManager.mono(450)
                fontFeatureSettings = "tnum"
            })
        }
        container.addView(scroll)

        // Action bar
        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(context, 12f), 0, 0)
        }
        val detailDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(container)
            .create()

        actions.addView(UiKit.pillButton(context, app, "編集", false, accent) {
            detailDialog.dismiss()
            showEditMetaDialog(session)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "CSVコピー", false, accent) {
            val csv = LapAnalyzer.formatForClipboard(
                session.title, session.totalNanos, session.downtimeNanos,
                session.laps, session.distanceMeters, settings.precisionMode, CopyFormat.CSV
            )
            UiKit.copyToClipboard(context, session.title, csv)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "コピー", true, accent) {
            UiKit.copyToClipboard(context, session.title, reportText)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "削除", false, 0xFFFF2D20.toInt()) {
            app.historyDb.deleteSession(session.id)
            detailDialog.dismiss()
            reload()
        })
        container.addView(actions)

        detailDialog.show()
    }

    private fun showEditMetaDialog(session: SessionRecord) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = UiKit.dp(context, 16f)
            setPadding(p, UiKit.dp(context, 10f), p, 0)
        }
        val titleEt = UiKit.darkEditText(context, app, "セッション名", session.title)
        val tagEt = UiKit.darkEditText(context, app, "タグ (例: ランニング, 勉強)", session.tag).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(context, 10f) }
        }
        box.addView(titleEt)
        box.addView(tagEt)

        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("タイトル・タグ編集")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = titleEt.text.toString().trim().ifEmpty { session.title }
                val newTag = tagEt.text.toString().trim()
                app.historyDb.updateSessionMeta(session.id, newTitle, newTag)
                reload()
            }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun reload() {
        val accent = app.settingsStore.current.activeAccentColor
        tagScrollRow.removeAllViews()
        val tags = listOf("") + app.historyDb.queryAllTags()
        for (tag in tags) {
            val label = if (tag.isEmpty()) "すべて" else "#$tag"
            val chip = UiKit.pillButton(context, app, label, selectedTag == tag, accent) {
                selectedTag = tag
                reload()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
            }
            tagScrollRow.addView(chip)
        }
        reloadSessionsOnly()
    }

    private fun reloadSessionsOnly() {
        val list = app.historyDb.querySessions(searchQuery, selectedTag)
        emptyTv.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(list)
    }

    private inner class SessionAdapter : BaseAdapter() {
        private var items: List<SessionRecord> = emptyList()

        fun submit(list: List<SessionRecord>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): SessionRecord = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val s = items[position]
            val settings = app.settingsStore.current
            val accent = settings.activeAccentColor
            val isPicked = selectedForCompare.any { it.id == s.id }

            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(UiKit.dp(context, 13f), UiKit.dp(context, 11f), UiKit.dp(context, 13f), UiKit.dp(context, 11f))
                background = UiKit.roundedBox(
                    context,
                    fillColor = if (isPicked) 0xFF1C120E.toInt() else UiKit.BG_SURFACE,
                    strokeColor = if (isPicked) accent else UiKit.BORDER_HAIRLINE,
                    radiusDp = 12f
                )
            }

            val top = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            top.addView(TextView(context).apply {
                text = s.title
                textSize = 13.5f
                setTextColor(UiKit.TEXT_PRIMARY)
                typeface = app.fontManager.uiRegular(550)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(TextView(context).apply {
                text = TimeFormatter.formatCompact(s.totalNanos, settings.precisionMode)
                textSize = 15.5f
                setTextColor(accent)
                typeface = app.fontManager.mono(600)
                fontFeatureSettings = "tnum"
            })

            val sub = TextView(context).apply {
                val tagPart = if (s.tag.isNotBlank()) "#${s.tag} · " else ""
                val lapPart = if (s.laps.isNotEmpty()) "${s.laps.size}ラップ · " else ""
                text = "${tagPart}${s.mode.shortLabel} · $lapPart${dateFormat.format(Date(s.createdEpochMillis))}"
                textSize = 10.5f
                setTextColor(UiKit.TEXT_MUTED)
                typeface = app.fontManager.mono(450)
                setPadding(0, UiKit.dp(context, 4f), 0, 0)
            }

            card.addView(top)
            card.addView(sub)
            return card
        }
    }
}
