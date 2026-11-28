package dev.aicamera.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/** Shared compact styling primitives for AI chat and settings surfaces. */
internal object AiUiStyle {
    const val BG_PAGE = 0xFF000000.toInt()
    const val BG_CARD = 0xFF141618.toInt()
    const val BG_FIELD = 0xFF1C1E21.toInt()
    const val STROKE_SUBTLE = 0x16FFFFFF
    const val HAIRLINE = 0x14FFFFFF
    const val TEXT_PRIMARY = 0xFFEFEFEB.toInt()
    const val TEXT_SECONDARY = 0xFFA2A6A9.toInt()
    const val TEXT_MUTED = 0xFF7D8287.toInt()
    const val TEXT_HINT = 0xFF666A6E.toInt()
    const val TEXT_DANGER = 0xFFD98A84.toInt()
    const val ACCENT = 0xFFFFD348.toInt()

    fun dp(context: Context, value: Int): Int =
        (context.resources.displayMetrics.density * value).roundToInt()

    fun rounded(fill: Int, radiusDp: Int, context: Context, stroke: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(maxOf(1, dp(context, 1)), stroke)
        }

    fun hairline(context: Context, verticalMarginDp: Int = 6): View = View(context).apply {
        setBackgroundColor(HAIRLINE)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            maxOf(1, dp(context, 1))
        ).apply {
            val m = dp(context, verticalMarginDp)
            topMargin = m
            bottomMargin = m
        }
    }

    fun borderlessRipple(context: Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
        return value.resourceId
    }

    fun itemRipple(context: Context): Int {
        val value = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return value.resourceId
    }

    fun sectionTitle(context: Context, titleRes: Int): TextView = TextView(context).apply {
        setText(titleRes)
        textSize = 11f
        setTextColor(TEXT_MUTED)
        setPadding(dp(context, 4), dp(context, 8), dp(context, 4), dp(context, 4))
    }

    fun card(context: Context, build: LinearLayout.() -> Unit): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(BG_CARD, 12, context, STROKE_SUBTLE)
        setPadding(dp(context, 12), dp(context, 4), dp(context, 12), dp(context, 4))
        build()
    }

    fun actionRow(
        context: Context,
        titleRes: Int,
        summary: String? = null,
        accentSummary: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minHeight = dp(context, 42)
        setBackgroundResource(itemRipple(context))
        setPadding(dp(context, 2), dp(context, 6), dp(context, 2), dp(context, 6))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        addView(TextView(context).apply {
            setText(titleRes)
            textSize = 12.5f
            setTextColor(TEXT_PRIMARY)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (!summary.isNullOrBlank()) {
            addView(TextView(context).apply {
                text = summary
                textSize = 11.5f
                setTextColor(if (accentSummary) ACCENT else TEXT_SECONDARY)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(context, 8), 0, dp(context, 4), 0)
            })
        }
        addView(TextView(context).apply {
            text = "›"
            textSize = 14f
            setTextColor(TEXT_MUTED)
            setPadding(dp(context, 2), 0, 0, dp(context, 1))
        })
    }

    fun switchRow(
        context: Context,
        id: Int,
        labelRes: Int,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): Switch = Switch(context).apply {
        this.id = id
        setText(labelRes)
        isChecked = checked
        applyCompactSwitchStyle(context)
        setOnCheckedChangeListener { _, value -> onChanged(value) }
    }

    fun EditText.applyCompactFieldStyle(context: Context) {
        background = rounded(BG_FIELD, 8, context, STROKE_SUBTLE)
        setTextColor(TEXT_PRIMARY)
        setHintTextColor(TEXT_HINT)
        textSize = 12.5f
        minHeight = dp(context, 38)
        setPadding(dp(context, 10), dp(context, 7), dp(context, 10), dp(context, 7))
    }

    fun Switch.applyCompactSwitchStyle(context: Context) {
        setTextColor(TEXT_PRIMARY)
        textSize = 12.5f
        minHeight = dp(context, 40)
        setPadding(0, dp(context, 4), 0, dp(context, 4))
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(ACCENT, 0xFF9EA3A8.toInt()))
        trackTintList = ColorStateList(states, intArrayOf(0x55FFD348, 0xFF2D3035.toInt()))
    }

    fun RadioButton.applyCompactRadioStyle() {
        textSize = 12.5f
        setTextColor(TEXT_PRIMARY)
        buttonTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ACCENT, TEXT_MUTED)
        )
    }

    fun Button.applyPillStyle(
        context: Context,
        fill: Int = BG_FIELD,
        textColor: Int = TEXT_PRIMARY,
        stroke: Int = STROKE_SUBTLE,
        textSp: Float = 12f,
        heightDp: Int = 36
    ) {
        background = rounded(fill, 8, context, stroke)
        setTextColor(textColor)
        textSize = textSp
        isAllCaps = false
        minHeight = dp(context, heightDp)
        minimumHeight = dp(context, heightDp)
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(context, 10), 0, dp(context, 10), 0)
    }
}
