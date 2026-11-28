package dev.aicamera.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.max

enum class ShootingMode { PHOTO, PRO, PORTRAIT, NIGHT }

/** A centered mode selector. The activity confirms a requested camera change with [setMode]. */
class ShootingModeStrip(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
    var onModeSelected: (ShootingMode) -> Unit = {}
    var onMore: () -> Unit = {}

    private val modes = listOf(ShootingMode.PRO, ShootingMode.PHOTO, ShootingMode.PORTRAIT, ShootingMode.NIGHT)
    private lateinit var labels: List<Button>
    private lateinit var more: Button
    private var selected = ShootingMode.PHOTO
    private val selectedIndex: Int get() = modes.indexOf(selected)
    private var position = selectedIndex.toFloat()
    private var modesEnabled = true

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.shooting_mode_accent) }
    private var slot = 0f
    private var downX = 0f
    private var downY = 0f
    private var downPosition = position
    private var dragging = false
    private var settle: ValueAnimator? = null

    override fun onFinishInflate() {
        super.onFinishInflate()
        labels = listOf(R.id.controls, R.id.mode_photo, R.id.mode_portrait, R.id.mode_night).map { findViewById(it) }
        labels.forEachIndexed { index, button ->
            button.isSelected = modes[index] == selected
            button.setOnClickListener { onModeSelected(modes[index]) }
        }
        more = findViewById(R.id.mode_more)
        more.setOnClickListener { onMore() }
    }

    fun setMode(mode: ShootingMode) {
        if (selected == mode) return
        selected = mode
        labels.forEachIndexed { index, label -> label.isSelected = modes[index] == mode }
        centerSelection()
    }

    fun setCaptureModesEnabled(enabled: Boolean) {
        if (modesEnabled == enabled) return
        modesEnabled = enabled
        labels.forEach { it.isEnabled = enabled }
        if (!enabled && dragging) finishDrag(commit = false)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        slot = max(more.width, labels.maxOf { it.width }) + 6f * density
        positionLabels()
    }

    private fun positionLabels() {
        if (slot <= 0f) return
        val center = width * 0.5f
        val moreLeft = center + (modes.size - position) * slot - more.width * 0.5f
        more.x = moreLeft.coerceAtMost((width - more.width).toFloat())
        labels.forEachIndexed { index, label ->
            val labelCenter = center + (index - position) * slot
            label.x = labelCenter - label.width * 0.5f
            // The More action stays within reach at the right edge of narrow viewports.
            label.alpha = ((more.x - labelCenter) / (label.width * 0.5f)).coerceIn(0f, 1f)
            label.visibility = if (label.alpha > 0f && label.x + label.width > 0f) View.VISIBLE else View.INVISIBLE
        }
        invalidate()
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val label = labels[selectedIndex]
        canvas.drawCircle(label.x + label.width * 0.5f, height - 7f * density, 2f * density, dot)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                downPosition = position
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (startDrag(event)) return true
        }
        return super.onInterceptTouchEvent(event)
    }

    private fun startDrag(event: MotionEvent): Boolean {
        val dx = event.x - downX
        if (!modesEnabled || event.pointerCount != 1 || slot <= 0f || abs(dx) <= touchSlop || abs(dx) <= abs(event.y - downY)) {
            return false
        }
        settle?.cancel()
        dragging = true
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (dragging || startDrag(event)) {
                val offset = ((downX - event.x) / slot).coerceIn(-1f, 1f)
                position = (downPosition + offset).coerceIn(0f, modes.lastIndex.toFloat())
                positionLabels()
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val dx = event.x - downX
                    val step = if (dx < 0f) 1 else -1
                    val next = modes[(selectedIndex + step).coerceIn(modes.indices)]
                    val commit = abs(dx) >= max(touchSlop.toFloat(), slot * 0.30f) && next != selected
                    finishDrag(commit, next)
                } else {
                    performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> if (dragging) finishDrag(commit = false)
        }
        return true
    }

    private fun finishDrag(commit: Boolean, mode: ShootingMode = selected) {
        dragging = false
        parent?.requestDisallowInterceptTouchEvent(false)
        if (commit) onModeSelected(mode)
        if (settle?.isRunning != true) centerSelection()
    }

    override fun performClick(): Boolean = super.performClick()

    private fun centerSelection() {
        settle?.cancel()
        val target = selectedIndex.toFloat()
        if (!isLaidOut || abs(position - target) < 0.001f) {
            position = target
            positionLabels()
            return
        }
        settle = ValueAnimator.ofFloat(position, target).apply {
            duration = 180L
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                position = it.animatedValue as Float
                positionLabels()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        settle?.cancel()
        position = selectedIndex.toFloat()
        super.onDetachedFromWindow()
    }
}
