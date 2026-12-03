package com.getime.v1.ui.sheet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import com.getime.v1.GetimeApp
import kotlin.math.roundToInt

/**
 * Pure-platform Braun / Swiss industrial design UI builders (zero AndroidX/Material bloat).
 */
object UiKit {

    const val BG_SHEET = 0xFF070707.toInt()
    const val BG_SURFACE = 0xFF111111.toInt()
    const val BG_CHIP = 0xFF181818.toInt()
    const val BORDER_HAIRLINE = 0x26FFFFFF
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0x99FFFFFF.toInt()
    const val TEXT_MUTED = 0x59FFFFFF

    fun dp(context: Context, v: Float): Int = (v * context.resources.displayMetrics.density).roundToInt()

    fun roundedBox(
        context: Context,
        fillColor: Int,
        strokeColor: Int = BORDER_HAIRLINE,
        radiusDp: Float = 14f,
        strokeDp: Float = 1f
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = radiusDp * context.resources.displayMetrics.density
        if (strokeDp > 0f && strokeColor != 0) {
            setStroke(dp(context, strokeDp).coerceAtLeast(1), strokeColor)
        }
    }

    fun sectionHeader(context: Context, app: GetimeApp, title: String, accent: Int): TextView {
        return TextView(context).apply {
            text = title.uppercase()
            textSize = 10.5f
            letterSpacing = 0.16f
            setTextColor(accent)
            typeface = app.fontManager.mono(600)
            setPadding(0, dp(context, 18f), 0, dp(context, 8f))
        }
    }

    fun hairlineDivider(context: Context): View {
        return View(context).apply {
            setBackgroundColor(0x1AFFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 1f).coerceAtLeast(1)
            ).apply {
                topMargin = dp(context, 6f)
                bottomMargin = dp(context, 6f)
            }
        }
    }

    fun pillButton(
        context: Context,
        app: GetimeApp,
        label: String,
        selected: Boolean = false,
        accent: Int = 0xFFFF5500.toInt(),
        onClick: () -> Unit
    ): TextView {
        val isLightAccent = isLight(accent)
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            typeface = app.fontManager.uiRegular(if (selected) 600 else 450)
            gravity = Gravity.CENTER
            setPadding(dp(context, 12f), dp(context, 7f), dp(context, 12f), dp(context, 7f))
            setTextColor(if (selected) (if (isLightAccent) Color.BLACK else Color.WHITE) else TEXT_PRIMARY)
            background = roundedBox(
                context,
                fillColor = if (selected) accent else BG_CHIP,
                strokeColor = if (selected) accent else BORDER_HAIRLINE,
                radiusDp = 20f
            )
            setOnClickListener {
                app.hapticEngine.playUiTick(app.settingsStore.current)
                onClick()
            }
        }
    }

    fun toggleRow(
        context: Context,
        app: GetimeApp,
        title: String,
        subtitle: String? = null,
        checked: Boolean,
        accent: Int,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
            background = roundedBox(context, BG_SURFACE, BORDER_HAIRLINE, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 7f) }
        }

        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(context, 10f)
            }
        }
        textCol.addView(TextView(context).apply {
            text = title
            textSize = 13.5f
            setTextColor(TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(500)
        })
        if (!subtitle.isNullOrEmpty()) {
            textCol.addView(TextView(context).apply {
                text = subtitle
                textSize = 11f
                setTextColor(TEXT_SECONDARY)
                typeface = app.fontManager.uiRegular(400)
                setPadding(0, dp(context, 2f), 0, 0)
            })
        }

        var state = checked
        val badge = TextView(context).apply {
            textSize = 10.5f
            letterSpacing = 0.1f
            typeface = app.fontManager.mono(650)
            gravity = Gravity.CENTER
            minWidth = dp(context, 48f)
            setPadding(dp(context, 10f), dp(context, 5f), dp(context, 10f), dp(context, 5f))
        }

        fun renderBadge() {
            badge.text = if (state) "ON" else "OFF"
            badge.setTextColor(if (state) (if (isLight(accent)) Color.BLACK else Color.WHITE) else TEXT_MUTED)
            badge.background = roundedBox(
                context,
                fillColor = if (state) accent else 0xFF1A1A1A.toInt(),
                strokeColor = if (state) accent else BORDER_HAIRLINE,
                radiusDp = 16f
            )
        }
        renderBadge()

        row.addView(textCol)
        row.addView(badge)
        row.setOnClickListener {
            state = !state
            renderBadge()
            app.hapticEngine.playUiTick(app.settingsStore.current)
            onToggle(state)
        }
        return row
    }

    fun sliderRow(
        context: Context,
        app: GetimeApp,
        title: String,
        valueTextProvider: (Int) -> String,
        minVal: Int,
        maxVal: Int,
        currentVal: Int,
        accent: Int,
        onChange: (Int) -> Unit
    ): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
            background = roundedBox(context, BG_SURFACE, BORDER_HAIRLINE, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 7f) }
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(context).apply {
            text = title
            textSize = 13f
            setTextColor(TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(500)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val valTv = TextView(context).apply {
            text = valueTextProvider(currentVal)
            textSize = 12f
            setTextColor(accent)
            typeface = app.fontManager.mono(600)
        }
        header.addView(titleTv)
        header.addView(valTv)

        val seek = SeekBar(context).apply {
            max = (maxVal - minVal).coerceAtLeast(1)
            progress = (currentVal - minVal).coerceIn(0, max)
            setPadding(dp(context, 4f), dp(context, 8f), dp(context, 4f), dp(context, 2f))
            thumbTintList = android.content.res.ColorStateList.valueOf(accent)
            progressTintList = android.content.res.ColorStateList.valueOf(accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = minVal + p
                    valTv.text = valueTextProvider(v)
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        box.addView(header)
        box.addView(seek)
        return box
    }

    fun <T> optionChipsRow(
        context: Context,
        app: GetimeApp,
        title: String,
        options: List<Pair<T, String>>,
        selected: T,
        accent: Int,
        onSelected: (T) -> Unit
    ): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
            background = roundedBox(context, BG_SURFACE, BORDER_HAIRLINE, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(context, 7f) }
        }
        box.addView(TextView(context).apply {
            text = title
            textSize = 13f
            setTextColor(TEXT_PRIMARY)
            typeface = app.fontManager.uiRegular(500)
            setPadding(0, 0, 0, dp(context, 8f))
        })

        val scroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val chipViews = mutableListOf<Pair<T, TextView>>()
        var currentSelected = selected

        fun refreshChips() {
            val isLightAccent = isLight(accent)
            for ((item, tv) in chipViews) {
                val sel = (item == currentSelected)
                tv.setTextColor(if (sel) (if (isLightAccent) Color.BLACK else Color.WHITE) else TEXT_PRIMARY)
                tv.typeface = app.fontManager.uiRegular(if (sel) 600 else 450)
                tv.background = roundedBox(
                    context,
                    fillColor = if (sel) accent else BG_CHIP,
                    strokeColor = if (sel) accent else BORDER_HAIRLINE,
                    radiusDp = 18f
                )
            }
        }

        for ((item, label) in options) {
            val tv = TextView(context).apply {
                text = label
                textSize = 11.5f
                setPadding(dp(context, 11f), dp(context, 6f), dp(context, 11f), dp(context, 6f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(context, 6f) }
                setOnClickListener {
                    currentSelected = item
                    refreshChips()
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                    onSelected(item)
                }
            }
            chipViews.add(item to tv)
            row.addView(tv)
        }
        refreshChips()

        scroll.addView(row)
        box.addView(scroll)
        return box
    }

    fun darkEditText(context: Context, app: GetimeApp, hint: String, initial: String = "", numeric: Boolean = false): EditText {
        return EditText(context).apply {
            setHint(hint)
            setText(initial)
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT_PRIMARY)
            textSize = 13.5f
            typeface = if (numeric) app.fontManager.mono(500) else app.fontManager.uiRegular(450)
            if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            background = roundedBox(context, 0xFF141414.toInt(), BORDER_HAIRLINE, 10f)
            setPadding(dp(context, 12f), dp(context, 9f), dp(context, 12f), dp(context, 9f))
            isSingleLine = true
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(context, "クリップボードにコピーしました", Toast.LENGTH_SHORT).show()
    }

    fun isLight(color: Int): Boolean {
        val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
        return lum > 158.0
    }
}
