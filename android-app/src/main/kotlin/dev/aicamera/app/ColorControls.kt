package dev.aicamera.app

import android.app.AlertDialog
import android.content.Context
import android.widget.*
import dev.aicamera.core.PhotoColor

object ColorControls {
    fun panel(context: Context, initial: PhotoColor, refreshes: MutableList<() -> Unit>?=null, current: (() -> PhotoColor)?=null, changed: (PhotoColor) -> Unit): LinearLayout {
        var color = initial
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (20 * resources.displayMetrics.density).toInt(); setPadding(inset, 8, inset, 8)
        }
        val refresh = mutableListOf<() -> Unit>()
        val adjustments = CameraParameterPanel(context)
        fun refreshControls() { current?.let { color=it() };refresh.forEach { it() } }
        fun update(next: PhotoColor) { color=next;changed(next);refreshControls() }
        val styles = LinearLayout(context)
        for ((label, value) in listOf(R.string.color_natural to PhotoColor(),
            R.string.color_warm to PhotoColor(temperature = .25, contrast = 1.04, saturation = .95, highlights = -.12, shadows = .10),
            R.string.color_soft to PhotoColor(contrast = .92, saturation = .9, highlights = -.18, shadows = .15))) {
            val button=Button(context).apply { setText(label);textSize=12f;setOnClickListener { update(value) } }
            refresh += { button.isSelected=color==value;button.setTextColor(if(button.isSelected) AiUiStyle.ACCENT else AiUiStyle.TEXT_SECONDARY) }
            styles.addView(button,LinearLayout.LayoutParams(0,38.dp(context),1f))
        }
        panel.addView(styles)
        fun slider(label: Int, min: Double, max: Double, value: () -> Double, change: (Double) -> PhotoColor) {
            val page=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL;setPadding(0,6.dp(context),0,8.dp(context)) }
            val readout=TextView(context).apply { textSize=18f;setTextColor(AiUiStyle.TEXT_PRIMARY);typeface=android.graphics.Typeface.MONOSPACE;gravity=android.view.Gravity.CENTER }
            page.addView(readout,LinearLayout.LayoutParams(-1,36.dp(context)))
            val bar = SeekBar(context).apply {
                this.max = 200;contentDescription=context.getString(label)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, progress: Int, user: Boolean) { if (user) update(change(min + (max-min)*progress/200)) }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            }
            val updateValue={
                bar.progress=((value()-min)/(max-min)*200).toInt()
                readout.textIfChanged(if (label==R.string.color_contrast || label==R.string.color_saturation)
                    String.format(java.util.Locale.ROOT,"%.2f×",value()) else String.format(java.util.Locale.ROOT,"%+.0f%%",value()*100))
            }
            refresh.refreshWhenVisible(page,updateValue);updateValue()
            page.addView(bar,LinearLayout.LayoutParams(-1,48.dp(context)))
            adjustments.page(label,page)
        }
        slider(R.string.color_temperature, -1.0, 1.0, { color.temperature }) { color.copy(temperature = it) }
        slider(R.string.color_tint, -1.0, 1.0, { color.tint }) { color.copy(tint = it) }
        slider(R.string.color_contrast, .5, 1.5, { color.contrast }) { color.copy(contrast = it) }
        slider(R.string.color_saturation, 0.0, 2.0, { color.saturation }) { color.copy(saturation = it) }
        slider(R.string.color_highlights, -1.0, 1.0, { color.highlights }) { color.copy(highlights = it) }
        slider(R.string.color_shadows, -1.0, 1.0, { color.shadows }) { color.copy(shadows = it) }
        panel.addView(adjustments)
        adjustments.onSelectionChanged=::refreshControls
        refreshes?.refreshWhenVisible(panel,::refreshControls)
        refreshControls()
        return panel
    }
    fun show(context: Context,initial: PhotoColor,changed: (PhotoColor) -> Unit): AlertDialog {
        val panel=panel(context,initial,changed=changed)
        val dialog=AlertDialog.Builder(context).setTitle(R.string.color_controls).setView(ScrollView(context).apply { addView(panel) })
            .setPositiveButton(R.string.close, null).show()
        dialog.window?.apply { setGravity(android.view.Gravity.BOTTOM);setLayout(-1,-2);setDimAmount(.1f) }
        return dialog
    }
    private fun Int.dp(context: Context) = (this * context.resources.displayMetrics.density).toInt()
}
