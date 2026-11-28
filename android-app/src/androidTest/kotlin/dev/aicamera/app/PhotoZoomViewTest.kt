package dev.aicamera.app

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoZoomViewTest {
    @Test fun zoomedPhotoPansWithoutNavigatingAndFitPhotoCanSwipe() {
        val i=InstrumentationRegistry.getInstrumentation()
        i.runOnMainSync {
            val view=PhotoZoomView(i.targetContext)
            val source=Bitmap.createBitmap(800,400,Bitmap.Config.ARGB_8888)
            val replacement=Bitmap.createBitmap(600,300,Bitmap.Config.ARGB_8888)
            view.layout(0,0,400,200);view.display(source)
            var navigation=0;view.navigate={ navigation+=it }
            val now=SystemClock.uptimeMillis()
            fun send(action: Int,x: Float,time: Long) { MotionEvent.obtain(time,time,action,x,100f,0).let { view.dispatchTouchEvent(it);it.recycle() } }
            send(MotionEvent.ACTION_DOWN,200f,now);send(MotionEvent.ACTION_UP,200f,now+30)
            send(MotionEvent.ACTION_DOWN,200f,now+100);send(MotionEvent.ACTION_UP,200f,now+130)
            val values=FloatArray(9);view.imageMatrix.getValues(values)
            assertTrue(values[Matrix.MSCALE_X]>.5f)
            send(MotionEvent.ACTION_DOWN,350f,now+500);send(MotionEvent.ACTION_MOVE,50f,now+530);send(MotionEvent.ACTION_UP,50f,now+550)
            assertEquals(0,navigation)
            view.display(replacement)
            send(MotionEvent.ACTION_DOWN,350f,now+1000);send(MotionEvent.ACTION_MOVE,50f,now+1030);send(MotionEvent.ACTION_UP,50f,now+1050)
            assertEquals(1,navigation)
            view.setImageDrawable(null);source.recycle();replacement.recycle()
        }
    }
}
