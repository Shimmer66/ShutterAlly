package dev.aicamera.app

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

/** Viewfinder feedback only. No template poses or inferred subject readiness. */
class GuideOverlay(context: Context, attrs: AttributeSet?=null): View(context,attrs) {
    var grid=true; set(value) { if(field!=value) { field=value;invalidate() } }
    var exposureAvailable=true
    var focusState=0; set(value) { if(field!=value) { field=value;invalidate() } }
    var exposureEv=0.0; set(value) { if(field!=value) { field=value;invalidate() } }
    var levelDegrees: Float?=null;set(value) { if(field!=value) { field=value;invalidate() } }
    private var point: PointF?=null
    val hasMeteringTarget: Boolean get()=point!=null
    private var held=false
    private val density=resources.displayMetrics.density
    private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
    private val dismiss=Runnable { if (!held) { point=null;invalidate() } }
    fun focus(x: Float,y: Float) { point=PointF(x,y);focusState=0;show() }
    fun hold(value: Boolean) {
        if (held == value) return
        held = value
        if (point != null) show()
    }
    fun clear() { removeCallbacks(dismiss);point=null;held=false;invalidate() }
    private fun show() {
        removeCallbacks(dismiss)
        if (!held) postDelayed(dismiss,3000)
        invalidate()
    }
    override fun onDetachedFromWindow() { removeCallbacks(dismiss);super.onDetachedFromWindow() }
    override fun onDraw(canvas: Canvas) {
        if (grid) {
            paint.color=0x40ffffff;paint.strokeWidth=density
            for (i in 1..2) { canvas.drawLine(width*i/3f,0f,width*i/3f,height.toFloat(),paint);canvas.drawLine(0f,height*i/3f,width.toFloat(),height*i/3f,paint) }
        }
        levelDegrees?.let { angle ->
            val x=width/2f;val y=height/2f;val length=minOf(width*.3f,80*density)
            paint.style=Paint.Style.STROKE;paint.strokeWidth=1.5f*density
            paint.color=if(kotlin.math.abs(angle)<=1f) 0xffb7eacf.toInt() else 0xffedc478.toInt()
            canvas.drawCircle(x,y,4*density,paint)
            canvas.save();canvas.rotate(angle,x,y);canvas.drawLine(x-length,y,x-10*density,y,paint);canvas.drawLine(x+10*density,y,x+length,y,paint);canvas.restore()
            paint.style=Paint.Style.FILL
        }
        val p=point ?: return
        val radius = minOf(26 * density, width / 3f, height / 3f)
        val x = p.x.coerceIn(radius, width - radius)
        val y = p.y.coerceIn(radius, height - radius)
        val arm = radius * .36f
        paint.color = when (focusState) { 1 -> 0xffc5e8cd.toInt(); -1 -> 0xffeba8a3.toInt(); else -> 0xffffd348.toInt() }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.35f * density
        for (corner in 0 until 4) {
            val sx = if (corner % 2 == 0) -1 else 1
            val sy = if (corner < 2) -1 else 1
            val edgeX = x + sx * radius
            val edgeY = y + sy * radius
            canvas.drawLine(edgeX, edgeY, edgeX - sx * arm, edgeY, paint)
            canvas.drawLine(edgeX, edgeY, edgeX, edgeY - sy * arm, paint)
        }
        paint.style = Paint.Style.FILL
        if (!exposureAvailable) return
        val side = if (x + radius + 22 * density <= width) 1 else -1
        val sunX = x + side * (radius + 13 * density)
        val travel = 17 * density
        val offset = (exposureEv / 2).coerceIn(-1.0, 1.0).toFloat() * travel
        val sunY = y - offset
        if (held) {
            val top = y - travel - 9 * density
            val bottom = y + travel + 9 * density
            if (sunY - 8 * density > top) canvas.drawLine(sunX, top, sunX, sunY - 8 * density, paint)
            if (sunY + 8 * density < bottom) canvas.drawLine(sunX, sunY + 8 * density, sunX, bottom, paint)
        }
        canvas.drawCircle(sunX, sunY, 2.9f * density, paint)
        canvas.save()
        for (ray in 0 until 8) {
            canvas.drawLine(sunX, sunY - 4.6f * density, sunX, sunY - 6.2f * density, paint)
            canvas.rotate(45f, sunX, sunY)
        }
        canvas.restore()
    }
}
