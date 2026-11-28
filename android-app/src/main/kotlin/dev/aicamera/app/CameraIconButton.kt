package dev.aicamera.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.widget.Button

/** Keeps Button semantics and a 48dp touch target while drawing a single centered icon. */
class CameraIconButton(context: Context, attrs: AttributeSet? = null) : Button(context, attrs) {
    private val density = resources.displayMetrics.density
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xffe86d61.toInt() }
    var showDot = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private var tintedIcon: Drawable? = null
    private var renderedTint = 0
    override fun onDraw(canvas: Canvas) {
        val icon = compoundDrawablesRelative[0] ?: return super.onDraw(canvas)
        val iconWidth = icon.intrinsicWidth.coerceAtLeast(1)
        val iconHeight = icon.intrinsicHeight.coerceAtLeast(1)
        icon.state = drawableState
        val tint = if (isSelected) context.getColor(R.color.shooting_mode_accent) else 0xfffafafa.toInt()
        if (tintedIcon !== icon || renderedTint != tint) {
            tintedIcon = icon
            renderedTint = tint
            icon.setTint(tint)
        }
        val left = (width - iconWidth) / 2
        val top = (height - iconHeight) / 2
        icon.setBounds(left, top, left + iconWidth, top + iconHeight)
        icon.draw(canvas)
        if (showDot) canvas.drawCircle(left + iconWidth + 2 * density, top - density, 2 * density, dot)
    }
}
