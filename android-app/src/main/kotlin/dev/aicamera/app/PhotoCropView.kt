package dev.aicamera.app

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import dev.aicamera.core.PhotoCrop
import kotlin.math.abs

class PhotoCropView(context: Context, private val bitmap: Bitmap, initial: PhotoCrop) : View(context) {
    var crop = initial
        private set
    private val bounds = RectF()
    private val selection = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var handle = -1
    private var lastX = 0f; private var lastY = 0f
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val scale = minOf(width.toFloat()/bitmap.width, height.toFloat()/bitmap.height)
        val w = bitmap.width * scale; val h = bitmap.height * scale
        bounds.set((width-w)/2, (height-h)/2, (width+w)/2, (height+h)/2)
        paint.color = Color.WHITE; paint.style = Paint.Style.FILL
        canvas.drawBitmap(bitmap, null, bounds, paint)
        selection.set(bounds.left + bounds.width()*crop.left.toFloat(), bounds.top + bounds.height()*crop.top.toFloat(),
            bounds.left + bounds.width()*crop.right.toFloat(), bounds.top + bounds.height()*crop.bottom.toFloat())
        paint.color = 0x99000000.toInt()
        canvas.drawRect(bounds.left,bounds.top,bounds.right,selection.top,paint)
        canvas.drawRect(bounds.left,selection.bottom,bounds.right,bounds.bottom,paint)
        canvas.drawRect(bounds.left,selection.top,selection.left,selection.bottom,paint)
        canvas.drawRect(selection.right,selection.top,bounds.right,selection.bottom,paint)
        paint.color = Color.WHITE; paint.strokeWidth = 2 * resources.displayMetrics.density; paint.style = Paint.Style.STROKE
        canvas.drawRect(selection, paint)
        paint.style = Paint.Style.FILL
        for ((x,y) in listOf(selection.left to selection.top, selection.right to selection.top,
            selection.left to selection.bottom, selection.right to selection.bottom)) canvas.drawCircle(x,y,5*resources.displayMetrics.density,paint)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bounds.width() == 0f || bounds.height() == 0f) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val reach = 32 * resources.displayMetrics.density
                handle = when {
                    abs(event.x-selection.left)<reach && abs(event.y-selection.top)<reach -> 0
                    abs(event.x-selection.right)<reach && abs(event.y-selection.top)<reach -> 1
                    abs(event.x-selection.left)<reach && abs(event.y-selection.bottom)<reach -> 2
                    abs(event.x-selection.right)<reach && abs(event.y-selection.bottom)<reach -> 3
                    selection.contains(event.x,event.y) -> 4
                    else -> -1
                }
                lastX = event.x; lastY = event.y; parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ((event.x-lastX)/bounds.width()).toDouble(); val dy = ((event.y-lastY)/bounds.height()).toDouble()
                val c = crop
                crop = when (handle) {
                    0 -> c.copy(left=(c.left+dx).coerceIn(0.0,maxOf(0.0,c.right-.01)), top=(c.top+dy).coerceIn(0.0,maxOf(0.0,c.bottom-.01)))
                    1 -> c.copy(right=(c.right+dx).coerceIn(minOf(1.0,c.left+.01),1.0), top=(c.top+dy).coerceIn(0.0,maxOf(0.0,c.bottom-.01)))
                    2 -> c.copy(left=(c.left+dx).coerceIn(0.0,maxOf(0.0,c.right-.01)), bottom=(c.bottom+dy).coerceIn(minOf(1.0,c.top+.01),1.0))
                    3 -> c.copy(right=(c.right+dx).coerceIn(minOf(1.0,c.left+.01),1.0), bottom=(c.bottom+dy).coerceIn(minOf(1.0,c.top+.01),1.0))
                    4 -> {
                        val x=dx.coerceIn(-c.left,1-c.right); val y=dy.coerceIn(-c.top,1-c.bottom)
                        PhotoCrop((c.left+x).coerceIn(0.0,1.0),(c.top+y).coerceIn(0.0,1.0),
                            (c.right+x).coerceIn(0.0,1.0),(c.bottom+y).coerceIn(0.0,1.0))
                    }
                    else -> c
                }
                lastX=event.x; lastY=event.y; invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { performClick(); parent?.requestDisallowInterceptTouchEvent(false) }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
}
