package dev.aicamera.app

import android.content.Context
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout

/** Build grids only when needed and retain the user's last control in each category. */
internal class CameraParameterPanel(context: Context,private val grouped: Boolean=false,
    private val singleLabel: Int? = null) : LinearLayout(context) {
    private val categoryBar=LinearLayout(context)
    private val tabs=LinearLayout(context).apply { orientation=VERTICAL }
    private val pages=LinearLayout(context).apply { orientation=VERTICAL }
    private val buttons=mutableListOf<Button>()
    private val groups=mutableListOf<Int>()
    private val categoryButtons=linkedMapOf<Int,Button>()
    private val grids=mutableMapOf<Int,LinearLayout>()
    private val selections=mutableMapOf<Int,Int>()
    private var selected=0
    private var selectedGroup=0
    private val targetHeight=(44*resources.displayMetrics.density).toInt()
    private val accent=Color.rgb(237,196,120)
    private val muted=Color.rgb(162,166,169)
    var onSelectionChanged: (() -> Unit)?=null
    init {
        orientation=VERTICAL
        if(grouped) {
            listOf(R.string.pro_group_exposure to R.id.pro_group_exposure,
                R.string.pro_group_focus to R.id.pro_group_focus,
                R.string.pro_group_imaging to R.id.pro_group_imaging,
                R.string.pro_group_aids to R.id.pro_group_aids).forEach { (label,id) ->
                val button=Button(context).apply { this.id=id;setText(label);textSize=13f
                    setOnClickListener {
                        if(selectedGroup!=label) {
                            selections[selectedGroup]=selected;selectedGroup=label
                            selected=selections[label] ?: groups.indexOf(label)
                            showGrid();refresh();onSelectionChanged?.invoke()
                        }
                    }
                }
                categoryButtons[label]=button;categoryBar.addView(button,LayoutParams(0,targetHeight,1f))
            }
            addView(categoryBar)
        }
        addView(tabs);addView(pages)
    }
    fun page(label: Int,view: View,tabId: Int=View.NO_ID) {
        if (singleLabel != null && label != singleLabel) return
        val index=pages.childCount
        view.visibility=if(index==selected) View.VISIBLE else View.GONE
        pages.addView(view)
        val group=category(label);groups+=group
        if(selectedGroup==0) selectedGroup=group
        buttons+=Button(context).apply {
            id=tabId;setText(label);textSize=13f
            setOnClickListener { if(selected!=index) { selected=index;selections[selectedGroup]=index;refresh();onSelectionChanged?.invoke() } }
        }
        grids.remove(if(grouped) group else 0)
        if(isAttachedToWindow) { showGrid();refresh() }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow();showGrid();refresh()
    }
    private fun showGrid() {
        val key=if(grouped) selectedGroup else 0
        val grid=grids.getOrPut(key) {
            LinearLayout(context).apply {
                orientation=VERTICAL
                buttons.indices.filter { !grouped || groups[it]==selectedGroup }.chunked(3).forEach { indices ->
                    val row=LinearLayout(context)
                    indices.forEach { index ->
                        (buttons[index].parent as? ViewGroup)?.removeView(buttons[index])
                        row.addView(buttons[index],LayoutParams(0,targetHeight,1f))
                    }
                    repeat(3-indices.size) { row.addView(View(context),LayoutParams(0,1,1f)) }
                    addView(row)
                }
            }
        }
        if(grid.parent!==tabs) { tabs.removeAllViews();tabs.addView(grid) }
        categoryButtons.forEach { (label,button) -> button.visibility=if(label in groups) View.VISIBLE else View.GONE }
    }
    private fun refresh() {
        categoryButtons.forEach { (label,button) ->
            button.isSelected=label==selectedGroup;button.setTextColor(if(button.isSelected) accent else muted)
        }
        buttons.forEachIndexed { index,button ->
            button.isSelected=index==selected;button.setTextColor(if(button.isSelected) accent else muted)
            val visible=if(index==selected) View.VISIBLE else View.GONE
            if(pages.getChildAt(index).visibility!=visible) pages.getChildAt(index).visibility=visible
        }
    }
    private fun category(label: Int)=when(label) {
        R.string.pro_iso,R.string.pro_shutter,R.string.exposure,R.string.zoom,R.string.pro_antibanding -> R.string.pro_group_exposure
        R.string.pro_focus,R.string.pro_af_mode -> R.string.pro_group_focus
        R.string.control_locks,R.string.optical_stabilization,R.string.capture_aids,R.string.pro_composition -> R.string.pro_group_aids
        else -> R.string.pro_group_imaging
    }
}
