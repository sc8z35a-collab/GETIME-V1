package com.getime.v1.ui.sheet

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.getime.v1.GetimeApp
import com.getime.v1.ui.view.TactilePusherView
import kotlin.math.roundToInt

/**
 * Pure-platform Braun / Swiss industrial design UI builders (zero AndroidX/Material bloat).
 * Fixes UI-021..UI-030:
 * - Controlled/rejectable toggleRow with handle & post-callback haptics
 * - sliderRow with onCommit (onStopTrackingTouch), clamped initial value, true SeekBar min/max & stateDescription
 * - optionChipsRow skips redundant re-tap, scrolls selected chip into view, fires callback before haptic
 * - RippleDrawable tactile feedback, >= 44dp touch targets, accessibility stateDescription/isSelected
 * - darkEditText preserves inputType (maxLines=1 instead of isSingleLine), imeOptions, LengthFilter
 * - pillButton tintUnselected supports red danger buttons clearly
 * - copyToClipboard handles TransactionTooLargeException & avoids duplicate Android 13+ system Toast
 * - WCAG 2.1 alpha-safe isLight() & shared WindowInsets helper for all sheets
 */
object UiKit {

    const val BG_SHEET = 0xFF070707.toInt()
    const val BG_SURFACE = 0xFF111111.toInt()
    const val BG_CHIP = 0xFF181818.toInt()
    const val BORDER_HAIRLINE = 0x26FFFFFF
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0x99FFFFFF.toInt()
    const val TEXT_MUTED = 0x59FFFFFF
    const val DANGER_RED = 0xFFFF2D20.toInt()

    private const val MAX_CLIPBOARD_CHARS = 350_000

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

    fun rippleRoundedBox(
        context: Context,
        fillColor: Int,
        strokeColor: Int = BORDER_HAIRLINE,
        radiusDp: Float = 14f,
        strokeDp: Float = 1f,
        rippleColor: Int = 0x33FFFFFF
    ): Drawable {
        val content = roundedBox(context, fillColor, strokeColor, radiusDp, strokeDp)
        val mask = roundedBox(context, Color.WHITE, 0, radiusDp, 0f)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    /**
     * Applies dynamic systemBars + displayCutout (+ optional IME) WindowInsets padding to sheet roots
     * (fixes UI-031, UI-044, UI-058, UI-069).
     */
    fun applySheetWindowInsets(
        view: View,
        baseLeftDp: Float = 16f,
        baseTopDp: Float = 12f,
        baseRightDp: Float = 16f,
        baseBottomDp: Float = 16f,
        includeIme: Boolean = true
    ) {
        val typeMask = WindowInsets.Type.systemBars() or
            WindowInsets.Type.displayCutout() or
            (if (includeIme) WindowInsets.Type.ime() else 0)
        view.setOnApplyWindowInsetsListener { v, insets ->
            val sys = insets.getInsets(typeMask)
            v.setPadding(
                dp(v.context, baseLeftDp) + sys.left,
                dp(v.context, baseTopDp) + sys.top,
                dp(v.context, baseRightDp) + sys.right,
                dp(v.context, baseBottomDp) + sys.bottom
            )
            insets
        }
        view.requestApplyInsets()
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
        tintUnselected: Boolean = false,
        playHaptic: Boolean = true,
        onClick: () -> Unit
    ): TextView {
        val isLightAccent = isLight(accent)
        val unselectedStroke = if (tintUnselected) (0x77 shl 24) or (accent and 0x00FFFFFF) else BORDER_HAIRLINE
        val unselectedText = if (tintUnselected) accent else TEXT_PRIMARY
        return TextView(context).apply {
            text = label
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            typeface = app.fontManager.uiRegular(if (selected) 600 else 500)
            gravity = Gravity.CENTER
            minHeight = dp(context, 40f)
            setPadding(dp(context, 13f), dp(context, 8f), dp(context, 13f), dp(context, 8f))
            setTextColor(if (selected) (if (isLightAccent) Color.BLACK else Color.WHITE) else unselectedText)
            background = rippleRoundedBox(
                context,
                fillColor = if (selected) accent else BG_CHIP,
                strokeColor = if (selected) accent else unselectedStroke,
                radiusDp = 20f
            )
            isSelected = selected
            setOnClickListener {
                onClick()
                if (playHaptic) {
                    app.hapticEngine.playUiTick(app.settingsStore.current)
                }
            }
        }
    }

    class ToggleHandle(
        val view: LinearLayout,
        private val setCheckedFn: (Boolean) -> Unit
    ) {
        fun setChecked(checked: Boolean) = setCheckedFn(checked)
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
        return toggleRowControlled(context, app, title, subtitle, checked, accent) { next ->
            onToggle(next)
            true
        }.view
    }

    /**
     * Controlled toggleRow (UI-021, UI-023): callback executes BEFORE visual commit & haptic;
     * returning false rejects the visual flip (e.g. when waiting on runtime permission).
     */
    fun toggleRowControlled(
        context: Context,
        app: GetimeApp,
        title: String,
        subtitle: String? = null,
        checked: Boolean,
        accent: Int,
        onAttemptToggle: (Boolean) -> Boolean
    ): ToggleHandle {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 48f)
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
            background = rippleRoundedBox(context, BG_SURFACE, BORDER_HAIRLINE, 12f)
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
            setPadding(dp(context, 10f), dp(context, 6f), dp(context, 10f), dp(context, 6f))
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
            row.isSelected = state
            row.stateDescription = if (state) "オン" else "オフ"
        }
        renderBadge()

        row.addView(textCol)
        row.addView(badge)
        row.setOnClickListener {
            val next = !state
            val accepted = onAttemptToggle(next)
            if (accepted) {
                state = next
                renderBadge()
            }
            app.hapticEngine.playUiTick(app.settingsStore.current)
        }
        return ToggleHandle(row) { newChecked ->
            state = newChecked
            renderBadge()
        }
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
        onCommit: ((Int) -> Unit)? = null,
        onChange: (Int) -> Unit
    ): LinearLayout {
        val safeMax = maxOf(minVal + 1, maxVal)
        val clampedInitial = currentVal.coerceIn(minVal, safeMax)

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
            text = valueTextProvider(clampedInitial)
            textSize = 12f
            setTextColor(accent)
            typeface = app.fontManager.mono(600)
        }
        header.addView(titleTv)
        header.addView(valTv)

        val seek = SeekBar(context).apply {
            // UI-026: Native SeekBar min/max reports exact accessibility range to TalkBack
            min = minVal
            max = safeMax
            progress = clampedInitial
            contentDescription = title
            stateDescription = valueTextProvider(clampedInitial)
            minimumHeight = dp(context, 44f)
            setPadding(dp(context, 4f), dp(context, 8f), dp(context, 4f), dp(context, 4f))
            thumbTintList = ColorStateList.valueOf(accent)
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = p.coerceIn(minVal, safeMax)
                    val formatted = valueTextProvider(v)
                    valTv.text = formatted
                    stateDescription = formatted
                    if (fromUser) onChange(v)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = (sb?.progress ?: clampedInitial).coerceIn(minVal, safeMax)
                    onCommit?.invoke(v)
                }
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
        subtitle: String? = null,
        playHaptic: Boolean = true,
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
            setPadding(0, 0, 0, dp(context, if (subtitle.isNullOrEmpty()) 8f else 2f))
        })
        if (!subtitle.isNullOrEmpty()) {
            box.addView(TextView(context).apply {
                text = subtitle
                textSize = 10.5f
                setTextColor(TEXT_SECONDARY)
                typeface = app.fontManager.uiRegular(400)
                setPadding(0, 0, 0, dp(context, 8f))
            })
        }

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
                tv.isSelected = sel
                tv.background = rippleRoundedBox(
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
                gravity = Gravity.CENTER
                minHeight = dp(context, 40f)
                setPadding(dp(context, 12f), dp(context, 8f), dp(context, 12f), dp(context, 8f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(context, 6f) }
                setOnClickListener {
                    // UI-024: Skip no-op re-tap on already selected chip
                    if (item == currentSelected) return@setOnClickListener
                    currentSelected = item
                    refreshChips()
                    onSelected(item)
                    if (playHaptic) {
                        app.hapticEngine.playUiTick(app.settingsStore.current)
                    }
                }
            }
            chipViews.add(item to tv)
            row.addView(tv)
        }
        refreshChips()

        scroll.addView(row)
        // UI-024: Smoothly scroll active chip into view on initial open
        scroll.post {
            val selView = chipViews.firstOrNull { it.first == currentSelected }?.second
            if (selView != null && scroll.width > 0) {
                val targetX = (selView.left - (scroll.width - selView.width) / 2).coerceAtLeast(0)
                scroll.scrollTo(targetX, 0)
            }
        }
        box.addView(scroll)
        return box
    }

    fun darkEditText(
        context: Context,
        app: GetimeApp,
        hint: String,
        initial: String = "",
        numeric: Boolean = false,
        maxLength: Int = 120
    ): EditText {
        return EditText(context).apply {
            setHint(hint)
            setText(initial)
            setHintTextColor(TEXT_MUTED)
            setTextColor(TEXT_PRIMARY)
            textSize = 13.5f
            typeface = if (numeric) app.fontManager.mono(500) else app.fontManager.uiRegular(450)
            // UI-028: Use maxLines=1 instead of isSingleLine=true so numeric inputType is never clobbered
            maxLines = 1
            imeOptions = EditorInfo.IME_ACTION_DONE
            inputType = if (numeric) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            }
            filters = arrayOf(InputFilter.LengthFilter(maxLength))
            background = roundedBox(context, 0xFF141414.toInt(), BORDER_HAIRLINE, 10f)
            minimumHeight = dp(context, 44f)
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
        }
    }

    /**
     * UI-025: Safe clipboard copy preventing TransactionTooLargeException on huge exports
     * and avoiding duplicate Toast on Android 13+ (which displays its own clipboard overlay).
     */
    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return
        val wasTruncated = text.length > MAX_CLIPBOARD_CHARS
        val payload = if (wasTruncated) {
            text.substring(0, MAX_CLIPBOARD_CHARS) + "\n...(省略されました)"
        } else {
            text
        }
        try {
            cm.setPrimaryClip(ClipData.newPlainText(label, payload))
            if (wasTruncated) {
                Toast.makeText(context, "データ量が大きいため先頭部分をコピーしました", Toast.LENGTH_SHORT).show()
            } else if (Build.VERSION.SDK_INT < 33) {
                Toast.makeText(context, "クリップボードにコピーしました", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Exception) {
            Toast.makeText(context, "クリップボードへのコピーに失敗しました", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * UI-030: Alpha-safe WCAG 2.1 luminance check.
     */
    fun isLight(color: Int): Boolean {
        return TactilePusherView.bestContrastTextOn(color or 0xFF000000.toInt()) == Color.BLACK
    }
}
