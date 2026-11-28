package dev.aicamera.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/** Zoom labels describe camera ratios. The logarithmic dial always uses the active lens's range. */
class ZoomWheelView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var changed: (Double) -> Unit = {}
    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val accent = context.getColor(R.color.shooting_mode_accent)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val shortNumber = DecimalFormat("0.#", DecimalFormatSymbols.getInstance(Locale.ROOT))
    private val dialNumber = DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT))
    private val arcBounds = RectF()
    private data class Tick(val fraction: Double, val label: String?)
    private var ticks = emptyList<Tick>()
    private var presets = listOf(1.0)
    private var labels = listOf("1")
    private var selected = 0
    private var minimum = 1.0
    private var maximum = 1.0
    private var ratio = 1.0
    private var selectedLabel = "1×"
    private var dialLabel = "1×"
    private var logSpan = 0.0
    private var position = 0.0
    private var initialized = false
    private var expanded = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }
    private var startX = 0f
    private var startRatio = 1.0
    private var moved = false
    private var longOpened = false
    private val openLong = Runnable { longOpened = true; expanded = true }
    private val collapseLater = Runnable { expanded = false }

    fun state(min: Double, max: Double, value: Double) {
        val next = value.coerceIn(min, max)
        if (initialized && minimum == min && maximum == max && ratio == next) return
        if (!initialized || min != minimum || max != maximum) {
            minimum = min
            maximum = max
            logSpan = ln(max / min)
            presets = listOf(min, 1.0, 2.0).filter { it in min..max }.distinct().sorted()
            labels = presets.map(shortNumber::format)
            ticks = makeTicks()
        }
        initialized = true
        ratio = next
        position = if (logSpan > 0) ln(next / min) / logSpan else 0.0
        selected = presets.indices.minBy { abs(ln(next / presets[it])) }
        selectedLabel = shortNumber.format(next) + "×"
        dialLabel = dialNumber.format(next) + "×"
        contentDescription = context.getString(R.string.zoom_description, next)
        invalidate()
    }

    private fun makeTicks(): List<Tick> {
        if (logSpan <= 0) return emptyList()
        val stops = (listOf(1.0, 2.0, 3.0, 5.0, 10.0, 20.0, 30.0, 50.0, 100.0)
            .filter { it > minimum && it < maximum && ln(maximum / it) / logSpan > .05 &&
                ln(it / minimum) / logSpan > .05 } + minimum + maximum).sorted()
        return buildList {
            stops.forEachIndexed { index, stop ->
                val start = ln(stop / minimum) / logSpan
                add(Tick(start, shortNumber.format(stop)))
                if (index < stops.lastIndex) {
                    val gap = ln(stops[index + 1] / stop) / logSpan
                    val divisions = (gap * 76).roundToInt().coerceAtLeast(1)
                    for (i in 1 until divisions) add(Tick(start + gap * i / divisions, null))
                }
            }
        }
    }

    fun collapse() {
        removeCallbacks(collapseLater)
        removeCallbacks(openLong)
        expanded = false
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val preferredHeight = ((if (expanded) 106 else 48) * density).roundToInt()
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), resolveSize(preferredHeight, heightSpec))
    }

    private val stride get() = 48 * density
    private fun shortcutX(index: Int) = width * .5f + (index - (presets.size - 1) * .5f) * stride

    override fun onDraw(canvas: Canvas) {
        if (expanded && logSpan > 0) drawDial(canvas) else drawShortcuts(canvas)
    }

    private fun drawShortcuts(canvas: Canvas) {
        val y = height * .5f
        val r = 15 * density
        paint.style = Paint.Style.FILL
        paint.color = 0x5c111111
        canvas.drawRoundRect(shortcutX(0) - r, y - r, shortcutX(presets.lastIndex) + r, y + r, r, r, paint)
        val x = shortcutX(selected)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.35f * density
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, r, paint)
        paint.style = Paint.Style.FILL
        paint.textSize = 12 * density
        val baseline = y - (paint.ascent() + paint.descent()) * .5f
        for (i in presets.indices) {
            canvas.drawText(if (i == selected) selectedLabel else labels[i], shortcutX(i), baseline, paint)
        }
    }

    private fun drawDial(canvas: Canvas) {
        val cx = width * .5f
        val apex = 30 * density
        // A chord and its sagitta define the circle. Both ends stay in frame on wide viewfinders.
        val halfChord = (cx - 7 * density).coerceAtLeast(density)
        val rise = (height - apex - 3 * density).coerceIn(density, halfChord)
        val radius = (halfChord * halfChord + rise * rise) / (2 * rise)
        val cy = apex + radius
        val halfSweep = Math.toDegrees(atan2(halfChord, radius - rise).toDouble()).toFloat()
        arcBounds.set(cx - radius, cy - radius, cx + radius, cy + radius)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 12 * density
        paint.color = 0x77101010
        canvas.drawArc(arcBounds, 270 - halfSweep, halfSweep * 2, false, paint)
        paint.style = Paint.Style.FILL
        paint.textSize = 10 * density
        for (tick in ticks) {
            val relative = (tick.fraction - position) * 2
            if (relative !in -1.0..1.0) continue
            val theta = Math.toRadians(270.0 + relative * halfSweep)
            val dx = cos(theta).toFloat()
            val dy = sin(theta).toFloat()
            val major = tick.label != null
            val outer = radius + 4 * density
            val inner = radius - (if (major) 8 else 2) * density
            paint.color = if (major) Color.WHITE else 0xB0FFFFFF.toInt()
            paint.strokeWidth = (if (major) 1.2f else .7f) * density
            canvas.drawLine(cx + dx * outer, cy + dy * outer, cx + dx * inner, cy + dy * inner, paint)
            if (tick.label != null) {
                val labelRadius = radius - 18 * density
                canvas.drawText(tick.label, cx + dx * labelRadius, cy + dy * labelRadius + 3 * density, paint)
            }
        }
        paint.color = accent
        paint.strokeWidth = 2 * density
        canvas.drawLine(cx, apex - 7 * density, cx, apex + 8 * density, paint)
        paint.textSize = 17 * density
        canvas.drawText(dialLabel, cx, apex - 13 * density, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || maximum <= minimum) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!expanded && (event.x < shortcutX(0) - stride / 2 || event.x > shortcutX(presets.lastIndex) + stride / 2))
                    return false
                removeCallbacks(collapseLater)
                longOpened = false
                postDelayed(openLong, ViewConfiguration.getLongPressTimeout().toLong())
                startX = event.x
                startRatio = ratio
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(event.x - startX) > touchSlop) {
                    removeCallbacks(openLong)
                    moved = true
                    expanded = true
                    val scale = exp((event.x - startX) / (width * .9) * logSpan)
                    changed((startRatio * scale).coerceIn(minimum, maximum))
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(openLong)
                if (!moved && !longOpened) {
                    val i = ((event.x - width / 2f) / stride + (presets.size - 1) / 2f).roundToInt()
                    if (!expanded && i in presets.indices && abs(ln(startRatio / presets[i])) >= .03) changed(presets[i])
                    else expanded = !expanded
                    performClick()
                }
                postDelayed(collapseLater, 2200)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(openLong)
                postDelayed(collapseLater, 1500)
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            minimum.toFloat(), maximum.toFloat(), ratio.toFloat())
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        if (isEnabled && (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD || action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) {
            val scale = if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) 1.1 else 1 / 1.1
            changed((ratio * scale).coerceIn(minimum, maximum))
            return true
        }
        return super.performAccessibilityAction(action, args)
    }

    override fun onDetachedFromWindow() {
        collapse()
        super.onDetachedFromWindow()
    }
}
