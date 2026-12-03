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
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * High-performance HistoryDialog:
 * - BUG-12 fixed: loads summaries via single SQL JOIN query, loads laps lazily on detail/compare
 * - BUG-19 fixed: strict ViewHolder convertView recycling for 120Hz scrolling across 10k+ sessions
 * - BUG-20 fixed: ID-based comparison tracking synced cleanly across deletions/reloads
 */
class HistoryDialog(
    context: Context,
    private val app: GetimeApp
) : Dialog(context, R.style.Theme_Getime_Dialog) {

    private var searchQuery: String = ""
    private var selectedTag: String = ""
    private var compareMode: Boolean = false
    private val selectedCompareIds = LinkedHashSet<Long>()

    private lateinit var tagScrollRow: LinearLayout
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var compareBtn: TextView
    private lateinit var adapter: SessionAdapter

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
            selectedCompareIds.clear()
            updateCompareButtonText()
            adapter.notifyDataSetChanged()
            if (compareMode) {
                Toast.makeText(context, "比較したい記録を2つ選択してください", Toast.LENGTH_SHORT).show()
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

        val searchBox = UiKit.darkEditText(context, app, "タイトル・タグ検索").apply {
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

        emptyTv = TextView(context).apply {
            text = "保存された履歴はまだありません"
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
                val summary = this@HistoryDialog.adapter.getItem(pos)
                if (compareMode) {
                    handleComparePick(summary.id)
                } else {
                    val full = app.historyDb.loadSessionWithLaps(summary.id) ?: summary
                    showSessionDetail(full)
                }
            }
        }
        root.addView(emptyTv)
        root.addView(listView)

        setContentView(root)
    }

    private fun updateCompareButtonText() {
        val accent = app.settingsStore.current.activeAccentColor
        compareBtn.text = if (compareMode) "比較(${selectedCompareIds.size}/2)" else "2件比較"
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

    private fun handleComparePick(id: Long) {
        if (!selectedCompareIds.remove(id)) {
            selectedCompareIds.add(id)
        }
        updateCompareButtonText()
        adapter.notifyDataSetChanged()

        if (selectedCompareIds.size == 2) {
            val ids = selectedCompareIds.toList()
            val a = app.historyDb.loadSessionWithLaps(ids[0])
            val b = app.historyDb.loadSessionWithLaps(ids[1])
            compareMode = false
            selectedCompareIds.clear()
            updateCompareButtonText()
            adapter.notifyDataSetChanged()
            if (a != null && b != null) {
                showComparisonDialog(a, b)
            }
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
        AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("セッション比較")
            .setView(ScrollView(context).apply { addView(tv) })
            .setPositiveButton("コピー") { _, _ -> UiKit.copyToClipboard(context, "GETIME Compare", text) }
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
        container.addView(TextView(context).apply {
            text = session.title
            textSize = 15.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(600)
        })
        container.addView(TextView(context).apply {
            val tagStr = if (session.tag.isNotBlank()) "  ·  #${session.tag}" else ""
            text = "${session.mode.shortLabel}$tagStr  ·  ${formatDate(session.createdEpochMillis)}"
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            typeface = app.fontManager.mono(450)
            setPadding(0, UiKit.dp(context, 3f), 0, UiKit.dp(context, 10f))
        })
        container.addView(TextView(context).apply {
            text = TimeFormatter.formatCompact(session.totalNanos, settings.precisionMode)
            textSize = 28f
            setTextColor(accent)
            typeface = app.fontManager.getTypeface(settings.fontChoice, 450, 28)
            fontFeatureSettings = "tnum"
        })

        if (session.laps.size >= 2) {
            container.addView(SparklineView(context).apply {
                setData(session.laps, stats.averageLapNanos, stats.bestLapIndex, stats.worstLapIndex, accent)
            })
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
        container.addView(ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                UiKit.dp(context, 220f)
            ).apply { topMargin = UiKit.dp(context, 8f) }
            addView(TextView(context).apply {
                text = reportText
                textSize = 11.5f
                setTextColor(UiKit.TEXT_PRIMARY)
                typeface = app.fontManager.mono(450)
                fontFeatureSettings = "tnum"
            })
        })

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
        actions.addView(UiKit.pillButton(context, app, "コピー", true, accent) {
            UiKit.copyToClipboard(context, session.title, reportText)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "削除", false, 0xFFFF2D20.toInt()) {
            app.historyDb.deleteSession(session.id)
            selectedCompareIds.remove(session.id)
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
        val tagEt = UiKit.darkEditText(context, app, "タグ", session.tag).apply {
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
        if (selectedTag.isNotEmpty() && !tags.contains(selectedTag)) {
            selectedTag = ""
        }
        for (tag in tags) {
            val label = if (tag.isEmpty()) "すべて" else "#$tag"
            tagScrollRow.addView(UiKit.pillButton(context, app, label, selectedTag == tag, accent) {
                selectedTag = tag
                reload()
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
            })
        }
        reloadSessionsOnly()
    }

    private fun reloadSessionsOnly() {
        val list = app.historyDb.querySessionSummaries(searchQuery, selectedTag)
        val existingIds = list.map { it.id }.toSet()
        selectedCompareIds.retainAll(existingIds)
        updateCompareButtonText()
        emptyTv.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        listView.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        adapter.submit(list)
    }

    private fun formatDate(epochMs: Long): String {
        return DATE_FMT.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
    }

    private data class SessionHolder(
        val card: LinearLayout,
        val titleTv: TextView,
        val timeTv: TextView,
        val subTv: TextView
    )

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
            // BUG-19 fix: strict ViewHolder recycling for 120Hz zero-jank scrolling
            val holder: SessionHolder
            if (convertView == null) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(UiKit.dp(context, 13f), UiKit.dp(context, 11f), UiKit.dp(context, 13f), UiKit.dp(context, 11f))
                }
                val top = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(context).apply {
                    textSize = 13.5f
                    setTextColor(UiKit.TEXT_PRIMARY)
                    typeface = app.fontManager.uiRegular(550)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val timeTv = TextView(context).apply {
                    textSize = 15.5f
                    typeface = app.fontManager.mono(600)
                    fontFeatureSettings = "tnum"
                }
                val subTv = TextView(context).apply {
                    textSize = 10.5f
                    setTextColor(UiKit.TEXT_MUTED)
                    typeface = app.fontManager.mono(450)
                    setPadding(0, UiKit.dp(context, 4f), 0, 0)
                }
                top.addView(titleTv)
                top.addView(timeTv)
                card.addView(top)
                card.addView(subTv)
                holder = SessionHolder(card, titleTv, timeTv, subTv)
                card.tag = holder
            } else {
                holder = convertView.tag as SessionHolder
            }

            val s = items[position]
            val settings = app.settingsStore.current
            val accent = settings.activeAccentColor
            val isPicked = selectedCompareIds.contains(s.id)

            holder.card.background = UiKit.roundedBox(
                context,
                fillColor = if (isPicked) 0xFF1C120E.toInt() else UiKit.BG_SURFACE,
                strokeColor = if (isPicked) accent else UiKit.BORDER_HAIRLINE,
                radiusDp = 12f
            )
            holder.titleTv.text = s.title
            holder.timeTv.text = TimeFormatter.formatCompact(s.totalNanos, settings.precisionMode)
            holder.timeTv.setTextColor(accent)
            val tagPart = if (s.tag.isNotBlank()) "#${s.tag} · " else ""
            val lapPart = if (s.lapCount > 0) "${s.lapCount}ラップ · " else ""
            holder.subTv.text = "${tagPart}${s.mode.shortLabel} · $lapPart${formatDate(s.createdEpochMillis)}"

            return holder.card
        }
    }

    companion object {
        private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
    }
}
