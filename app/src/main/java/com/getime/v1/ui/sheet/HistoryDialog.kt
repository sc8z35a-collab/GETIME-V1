package com.getime.v1.ui.sheet

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.getime.v1.model.SessionRecord
import com.getime.v1.model.TimeFormatter
import com.getime.v1.ui.MainActivity
import com.getime.v1.ui.view.SparklineView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Ultra-minimal v2.2.0 HistoryDialog:
 * - Short English mode codes (SW / TMR / INT) for default titles (and legacy auto-title normalization)
 * - Date & time shown ONLY in the faint bottom subtext line
 * - 2-session comparison completely removed
 * - Asynchronous background SQLite execution with 180ms search debounce, stale-result cancellation,
 *   200-lap preview OOM cap, and confirmed vivid-red Delete
 */
class HistoryDialog(
    context: Context,
    private val app: GetimeApp
) : Dialog(context, R.style.Theme_Getime_Sheet) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queryGeneration = AtomicLong(0L)

    private var searchQuery: String = ""
    private var selectedTag: String = ""
    private var cachedTags: List<String> = emptyList()
    private val tagChipViews = linkedMapOf<String, TextView>()

    private var activeChildDialog: Dialog? = null
    private var pendingSearchRunnable: Runnable? = null
    private var lastItemClickMs: Long = 0L

    private lateinit var tagScrollRow: LinearLayout
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var adapter: SessionAdapter

    init {
        buildUi()
        reloadAsync(reloadTags = true)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        (context as? MainActivity)?.notifyUserInteraction()
        return super.dispatchTouchEvent(ev)
    }

    override fun onStart() {
        super.onStart()
        window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        window?.isNavigationBarContrastEnforced = false
    }

    override fun onStop() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissChildDialog()
        super.onStop()
    }

    override fun dismiss() {
        mainHandler.removeCallbacksAndMessages(null)
        dismissChildDialog()
        super.dismiss()
    }

    private fun dismissChildDialog() {
        try {
            activeChildDialog?.dismiss()
        } catch (_: Exception) {
        }
        activeChildDialog = null
    }

    private fun showTrackedChild(dialog: Dialog) {
        if (!isShowing) return
        dismissChildDialog()
        activeChildDialog = dialog
        dialog.setOnDismissListener {
            if (activeChildDialog === dialog) activeChildDialog = null
        }
        try {
            dialog.show()
        } catch (_: Exception) {
            if (activeChildDialog === dialog) activeChildDialog = null
        }
    }

    private fun buildUi() {
        val accent = app.settingsStore.current.activeAccentColor

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
        }
        UiKit.applySheetWindowInsets(root, baseLeftDp = 16f, baseTopDp = 12f, baseRightDp = 16f, baseBottomDp = 16f)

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
        header.addView(UiKit.pillButton(context, app, "閉じる", false, accent) { dismiss() })
        root.addView(header)

        val searchBox = UiKit.darkEditText(context, app, "タイトル・タグ検索", maxLength = 60).apply {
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
                pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                val task = Runnable { reloadAsync(reloadTags = false) }
                pendingSearchRunnable = task
                mainHandler.postDelayed(task, 180L)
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
                val now = SystemClock.uptimeMillis()
                if (now - lastItemClickMs < 200L) return@setOnItemClickListener
                lastItemClickMs = now
                if (pos !in 0 until this@HistoryDialog.adapter.count) return@setOnItemClickListener
                val summary = this@HistoryDialog.adapter.getItem(pos)
                loadAndShowDetailAsync(summary.id)
            }
        }
        root.addView(emptyTv)
        root.addView(listView)

        setContentView(root)
    }

    private fun loadAndShowDetailAsync(sessionId: Long) {
        dbExecutor.execute {
            val full = app.historyDb.loadSessionWithLaps(sessionId)
            mainHandler.post {
                if (!isShowing) return@post
                if (full != null) {
                    showSessionDetail(full)
                } else {
                    Toast.makeText(context, "記録が見つかりませんでした", Toast.LENGTH_SHORT).show()
                    reloadAsync(reloadTags = true)
                }
            }
        }
    }

    private fun showSessionDetail(session: SessionRecord) {
        val settings = app.settingsStore.current
        val accent = settings.activeAccentColor
        val stats = LapAnalyzer.analyze(session.laps)
        val shownTitle = displayTitle(session)

        val outer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiKit.BG_SHEET)
            val p = UiKit.dp(context, 16f)
            setPadding(p, p, p, p)
        }

        val maxBodyH = (context.resources.displayMetrics.heightPixels * 0.56f).roundToInt()
        val bodyScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addOnLayoutChangeListener { v, _, top, _, bottom, _, _, _, _ ->
                if (bottom - top > maxBodyH) {
                    v.layoutParams = v.layoutParams.apply { height = maxBodyH }
                }
            }
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        body.addView(TextView(context).apply {
            text = shownTitle
            textSize = 15.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.mono(650)
        })
        body.addView(TextView(context).apply {
            val parts = mutableListOf<String>()
            if (shownTitle != session.mode.shortCode) parts.add(session.mode.shortCode)
            if (session.tag.isNotBlank()) parts.add("#${session.tag}")
            parts.add(formatDate(session.createdEpochMillis))
            text = parts.joinToString(" · ")
            textSize = 11f
            setTextColor(UiKit.TEXT_MUTED)
            typeface = app.fontManager.mono(450)
            setPadding(0, UiKit.dp(context, 3f), 0, UiKit.dp(context, 8f))
        })
        body.addView(TextView(context).apply {
            text = TimeFormatter.formatCompact(session.totalNanos, settings.precisionMode)
            textSize = 26f
            setTextColor(accent)
            typeface = app.fontManager.getTypeface(settings.fontChoice, 450, 28)
            fontFeatureSettings = "tnum"
        })

        if (session.laps.size >= 2) {
            body.addView(SparklineView(context).apply {
                setData(session.laps, stats.averageLapNanos, stats.bestLapIndex, stats.worstLapIndex, accent)
            })
        }

        val previewLaps = if (session.laps.size > MAX_PREVIEW_LAPS) {
            session.laps.take(MAX_PREVIEW_LAPS)
        } else session.laps
        val previewReport = buildString {
            append(
                LapAnalyzer.formatForClipboard(
                    title = shownTitle,
                    totalNanos = session.totalNanos,
                    downtimeNanos = session.downtimeNanos,
                    laps = previewLaps,
                    distanceMeters = session.distanceMeters,
                    precision = settings.precisionMode,
                    format = CopyFormat.PLAIN
                )
            )
            if (session.laps.size > MAX_PREVIEW_LAPS) {
                append("\n\n...他 ${session.laps.size - MAX_PREVIEW_LAPS} ラップ（「コピー」で全件出力）")
            }
        }
        body.addView(TextView(context).apply {
            text = previewReport
            textSize = 11.5f
            setTextColor(UiKit.TEXT_PRIMARY)
            typeface = app.fontManager.mono(450)
            fontFeatureSettings = "tnum"
            setPadding(0, UiKit.dp(context, 8f), 0, UiKit.dp(context, 4f))
        })
        bodyScroll.addView(body)
        outer.addView(bodyScroll)

        val actions = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, UiKit.dp(context, 12f), 0, 0)
        }
        val detailDialog = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setView(outer)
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
            val fullReport = LapAnalyzer.formatForClipboard(
                title = shownTitle,
                totalNanos = session.totalNanos,
                downtimeNanos = session.downtimeNanos,
                laps = session.laps,
                distanceMeters = session.distanceMeters,
                precision = settings.precisionMode,
                format = CopyFormat.PLAIN
            )
            UiKit.copyToClipboard(context, shownTitle, fullReport)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "削除", false, UiKit.DANGER_RED, tintUnselected = true) {
            detailDialog.dismiss()
            showDeleteConfirmDialog(session)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = UiKit.dp(context, 6f)
            }
        })
        actions.addView(UiKit.pillButton(context, app, "閉じる", false, UiKit.TEXT_SECONDARY) {
            detailDialog.dismiss()
        })
        outer.addView(actions)
        showTrackedChild(detailDialog)
    }

    private fun showDeleteConfirmDialog(session: SessionRecord) {
        val shownTitle = displayTitle(session)
        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("記録を削除しますか？")
            .setMessage("「$shownTitle」を削除します。この操作は元に戻せません。")
            .setPositiveButton("削除する") { _, _ ->
                dbExecutor.execute {
                    app.historyDb.deleteSession(session.id)
                    mainHandler.post {
                        if (isShowing) reloadAsync(reloadTags = true)
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .create()
        showTrackedChild(dlg)
    }

    private fun showEditMetaDialog(session: SessionRecord) {
        val shownTitle = displayTitle(session)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val p = UiKit.dp(context, 16f)
            setPadding(p, UiKit.dp(context, 10f), p, 0)
        }
        val titleEt = UiKit.darkEditText(context, app, "セッション名", shownTitle, maxLength = 80)
        val tagEt = UiKit.darkEditText(context, app, "タグ（#は不要）", session.tag, maxLength = 32).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(context, 10f) }
        }
        box.addView(titleEt)
        box.addView(tagEt)

        val dlg = AlertDialog.Builder(context, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("タイトル・タグ編集")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val newTitle = titleEt.text.toString().trim().ifEmpty { session.mode.shortCode }
                val newTag = tagEt.text.toString().trim().trimStart('#').trim()
                dbExecutor.execute {
                    app.historyDb.updateSessionMeta(session.id, newTitle, newTag)
                    mainHandler.post {
                        if (isShowing) reloadAsync(reloadTags = true)
                    }
                }
            }
            .setNegativeButton("キャンセル", null)
            .create()
        showTrackedChild(dlg)
    }

    private fun reloadAsync(reloadTags: Boolean) {
        val gen = queryGeneration.incrementAndGet()
        val q = searchQuery
        val tag = selectedTag
        dbExecutor.execute {
            val tags = if (reloadTags) listOf("") + app.historyDb.queryAllTags() else null
            val effectiveTag = if (tags != null && tag.isNotEmpty() && !tags.contains(tag)) "" else tag
            val sessions = app.historyDb.querySessionSummaries(q, effectiveTag)
            mainHandler.post {
                if (!isShowing || queryGeneration.get() != gen) return@post
                if (effectiveTag != selectedTag) selectedTag = effectiveTag
                if (tags != null) {
                    updateTagChipsPreservingScroll(tags)
                } else {
                    refreshTagChipHighlights()
                }
                emptyTv.text = if (q.isNotBlank() || effectiveTag.isNotBlank()) {
                    "検索条件に一致する記録がありません"
                } else {
                    "保存された履歴はまだありません"
                }
                emptyTv.visibility = if (sessions.isEmpty()) View.VISIBLE else View.GONE
                listView.visibility = if (sessions.isEmpty()) View.GONE else View.VISIBLE
                adapter.submit(sessions)
            }
        }
    }

    private fun updateTagChipsPreservingScroll(tags: List<String>) {
        if (tags == cachedTags && tagChipViews.size == tags.size) {
            refreshTagChipHighlights()
            return
        }
        cachedTags = tags
        tagChipViews.clear()
        tagScrollRow.removeAllViews()
        val accent = app.settingsStore.current.activeAccentColor
        for (tag in tags) {
            val label = if (tag.isEmpty()) "すべて" else "#$tag"
            val chip = UiKit.pillButton(context, app, label, selectedTag == tag, accent) {
                if (selectedTag == tag) return@pillButton
                selectedTag = tag
                refreshTagChipHighlights()
                reloadAsync(reloadTags = false)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = UiKit.dp(context, 6f) }
            }
            tagChipViews[tag] = chip
            tagScrollRow.addView(chip)
        }
    }

    private fun refreshTagChipHighlights() {
        val accent = app.settingsStore.current.activeAccentColor
        val lightAccent = UiKit.isLight(accent)
        for ((tag, tv) in tagChipViews) {
            val sel = (tag == selectedTag)
            tv.isSelected = sel
            tv.typeface = app.fontManager.uiRegular(if (sel) 600 else 500)
            tv.setTextColor(if (sel) (if (lightAccent) Color.BLACK else Color.WHITE) else UiKit.TEXT_PRIMARY)
            tv.background = UiKit.rippleRoundedBox(
                context,
                fillColor = if (sel) accent else UiKit.BG_CHIP,
                strokeColor = if (sel) accent else UiKit.BORDER_HAIRLINE,
                radiusDp = 20f
            )
        }
    }

    private fun formatDate(epochMs: Long): String {
        val clamped = epochMs.coerceIn(-62_135_596_800_000L, 253_402_300_799_000L)
        return try {
            DATE_FMT.format(Instant.ofEpochMilli(clamped).atZone(ZoneId.systemDefault()))
        } catch (_: Exception) {
            "----/--/-- --:--"
        }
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

        override fun hasStableIds(): Boolean = true
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): SessionRecord = items[position]
        override fun getItemId(position: Int): Long = items[position].id

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: SessionHolder
            if (convertView == null) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = UiKit.roundedBox(context, UiKit.BG_SURFACE, UiKit.BORDER_HAIRLINE, 12f)
                    setPadding(UiKit.dp(context, 13f), UiKit.dp(context, 11f), UiKit.dp(context, 13f), UiKit.dp(context, 11f))
                }
                val top = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(context).apply {
                    textSize = 13.5f
                    setTextColor(UiKit.TEXT_PRIMARY)
                    typeface = app.fontManager.mono(650)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, 0, UiKit.dp(context, 8f), 0)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val timeTv = TextView(context).apply {
                    textSize = 15f
                    typeface = app.fontManager.mono(600)
                    fontFeatureSettings = "tnum"
                    maxLines = 1
                }
                val subTv = TextView(context).apply {
                    textSize = 10.5f
                    setTextColor(UiKit.TEXT_MUTED)
                    typeface = app.fontManager.mono(450)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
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
            val shownTitle = displayTitle(s)

            holder.titleTv.text = shownTitle
            holder.timeTv.text = TimeFormatter.formatCompact(s.totalNanos, settings.precisionMode)
            holder.timeTv.setTextColor(accent)

            // v2.2.0: Date & time ONLY in the faint muted bottom line; avoid duplicating SW/TMR/INT if already the title
            val parts = mutableListOf<String>()
            if (shownTitle != s.mode.shortCode) parts.add(s.mode.shortCode)
            if (s.tag.isNotBlank()) parts.add("#${s.tag}")
            if (s.effectiveLapCount > 0) parts.add("${s.effectiveLapCount}ラップ")
            parts.add(formatDate(s.createdEpochMillis))
            holder.subTv.text = parts.joinToString(" · ")

            return holder.card
        }
    }

    companion object {
        private const val MAX_PREVIEW_LAPS = 200
        private val DATE_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)
        private val LEGACY_AUTO_TITLE_REGEX =
            Regex("^(ストップウォッチ|タイマー|インターバル)(\\s+\\d{2}/\\d{2}\\s+\\d{2}:\\d{2})?$")

        internal fun displayTitle(session: SessionRecord): String {
            val t = session.title.trim()
            return if (t.isEmpty() || LEGACY_AUTO_TITLE_REGEX.matches(t)) {
                session.mode.shortCode
            } else {
                t
            }
        }

        private val dbExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "getime-history-ui").apply { isDaemon = true }
        }
    }
}
