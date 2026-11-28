package dev.aicamera.app

import android.content.Context
import android.text.TextUtils
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView

/** Skip unchanged text so periodic readback does not schedule another layout pass. */
internal fun TextView.textIfChanged(value: CharSequence) {
    if(!TextUtils.equals(text,value)) text=value
}
internal fun MutableList<() -> Unit>.refreshWhenVisible(view: View,refresh: () -> Unit) {
    add { if(view.isShown) refresh() }
}

/** Two-column, mutually exclusive native radio choices with compact dark styling. */
internal class ParameterChoiceGrid(context: Context,labels: List<Int>,selected: (Int) -> Unit) : LinearLayout(context) {
    private val choices=labels.mapIndexed { index,label -> RadioButton(context).apply {
        id=View.generateViewId();setText(label);AiUiStyle.run { applyCompactRadioStyle() }
        setOnClickListener { selected(index) }
    } }
    init {
        orientation=VERTICAL
        val height=(40*resources.displayMetrics.density).toInt()
        choices.chunked(2).forEach { cells ->
            val row=LinearLayout(context)
            cells.forEach { it.minHeight=height;row.addView(it,LayoutParams(0,LayoutParams.WRAP_CONTENT,1f)) }
            if(cells.size==1) row.addView(View(context),LayoutParams(0,1,1f))
            addView(row)
        }
    }
    fun check(index: Int) { choices.forEachIndexed { i,button -> if(button.isChecked!=(i==index)) button.isChecked=i==index } }
    fun enableEach(enabled: (Int) -> Boolean) { choices.forEachIndexed { i,button -> val next=enabled(i);if(button.isEnabled!=next) button.isEnabled=next } }
}
