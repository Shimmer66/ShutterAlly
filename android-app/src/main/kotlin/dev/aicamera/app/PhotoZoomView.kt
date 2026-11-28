package dev.aicamera.app

import android.content.Context
import android.graphics.*
import android.view.*
import android.widget.ImageView
import kotlin.math.*

/** Detail inspection: pinch/pan at scale, swipe between photos only at fit scale. */
class PhotoZoomView(context: Context): ImageView(context) {
    var navigate: (Int) -> Unit={}
    var compare: (Boolean) -> Unit={}
    private val transform=Matrix()
    private var zoom=1f
    private var comparing=false
    private var lastX=0f;private var lastY=0f
    private val scale=ScaleGestureDetector(context,object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next=(zoom*detector.scaleFactor).coerceIn(1f,5f)
            transform.postScale(next/zoom,next/zoom,detector.focusX,detector.focusY);zoom=next;constrain();return true
        }
    })
    private val gestures=GestureDetector(context,object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent)=true
        override fun onSingleTapUp(e: android.view.MotionEvent): Boolean { performClick();return true }
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
            if (zoom>1.05f) fit() else { transform.postScale(2.5f,2.5f,e.x,e.y);zoom=2.5f;constrain() };return true
        }
        override fun onLongPress(e: android.view.MotionEvent) { comparing=true;compare(true) }
        override fun onFling(first: android.view.MotionEvent?,last: android.view.MotionEvent,vx: Float,vy: Float): Boolean {
            if (first!=null && zoom<=1.05f && abs(last.x-first.x)>64*resources.displayMetrics.density && abs(vx)>abs(vy)*1.3) {
                navigate(if (last.x<first.x) 1 else -1);return true
            }
            return false
        }
    })
    init { scaleType=ScaleType.MATRIX;isClickable=true }
    fun display(bitmap: Bitmap) {
        val same=drawable?.intrinsicWidth==bitmap.width && drawable?.intrinsicHeight==bitmap.height
        super.setImageBitmap(bitmap)
        if (!same) fit() else imageMatrix=transform
    }
    private fun fit() {
        val d=drawable ?: return
        if (width==0 || height==0) return
        val factor=minOf(width.toFloat()/d.intrinsicWidth,height.toFloat()/d.intrinsicHeight)
        transform.setScale(factor,factor);transform.postTranslate((width-d.intrinsicWidth*factor)/2,(height-d.intrinsicHeight*factor)/2)
        zoom=1f;imageMatrix=transform
    }
    private fun constrain() {
        val d=drawable ?: return
        val rect=RectF(0f,0f,d.intrinsicWidth.toFloat(),d.intrinsicHeight.toFloat());transform.mapRect(rect)
        val dx=if (rect.width()<width) width/2f-rect.centerX() else if (rect.left>0) -rect.left else if (rect.right<width) width-rect.right else 0f
        val dy=if (rect.height()<height) height/2f-rect.centerY() else if (rect.top>0) -rect.top else if (rect.bottom<height) height-rect.bottom else 0f
        transform.postTranslate(dx,dy);imageMatrix=transform
    }
    override fun onSizeChanged(w: Int,h: Int,oldw: Int,oldh: Int) { super.onSizeChanged(w,h,oldw,oldh);fit() }
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        scale.onTouchEvent(event);gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX=event.x;lastY=event.y }
            MotionEvent.ACTION_MOVE -> {
                if (!scale.isInProgress && event.pointerCount==1 && zoom>1.05f && !comparing) {
                    transform.postTranslate(event.x-lastX,event.y-lastY);constrain()
                }
                lastX=event.x;lastY=event.y
            }
            MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> { if (comparing) { comparing=false;compare(false) } }
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick();return true }
}
