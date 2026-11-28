package dev.aicamera.app

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View
import dev.aicamera.core.PreviewHistogram

class ExposureHistogramView(context: Context,attrs: AttributeSet?=null): View(context,attrs) {
    var histogram: PreviewHistogram?=null;set(value) { field=value;invalidate() }
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val density=resources.displayMetrics.density
    override fun onDraw(canvas: Canvas) {
        val data=histogram ?: return
        paint.color=0xaa08090a.toInt();canvas.drawRoundRect(0f,0f,width.toFloat(),height.toFloat(),6*density,6*density,paint)
        val left=6*density;val top=6*density;val bottom=height-18*density
        val peak=(data.bins.maxOrNull() ?: 1).coerceAtLeast(1)
        val stride=(width-12*density)/data.bins.size
        paint.color=0xffd8dad8.toInt()
        for(i in data.bins.indices) {
            val high=(bottom-top)*data.bins[i]/peak
            canvas.drawRect(left+i*stride,bottom-high,left+(i+1)*stride,bottom,paint)
        }
        paint.textSize=11*density;paint.textAlign=Paint.Align.LEFT
        canvas.drawText(context.getString(R.string.preview_clipped_channels,data.clippedChannels*100/data.pixels),left,height-5*density,paint)
    }
}
