package dev.aicamera.app

import android.Manifest
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import android.os.SystemClock
import android.view.*
import android.widget.*
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CameraInteractionTest {
    @Before fun grant() {
        val i=InstrumentationRegistry.getInstrumentation();i.uiAutomation.grantRuntimePermission(i.targetContext.packageName,Manifest.permission.CAMERA)
    }
    private fun await(condition: () -> Boolean) {
        val deadline=SystemClock.elapsedRealtime()+30000
        while (SystemClock.elapsedRealtime()<deadline) { if (condition()) return;SystemClock.sleep(100) }
        fail("Camera gesture did not settle")
    }
    private fun ready(s: ActivityScenario<CameraActivity>)=await {
        var ready=false;s.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled && it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready
    }
    private fun drag(view: View,x0: Float,y0: Float,x1: Float,y1: Float) {
        val now=SystemClock.uptimeMillis()
        fun send(action: Int,x: Float,y: Float,t: Long) { MotionEvent.obtain(now,t,action,x,y,0).let { view.dispatchTouchEvent(it);it.recycle() } }
        send(MotionEvent.ACTION_DOWN,x0,y0,now)
        for (step in 1..8) send(MotionEvent.ACTION_MOVE,x0+(x1-x0)*step/8,y0+(y1-y0)*step/8,now+step*30)
        send(MotionEvent.ACTION_UP,x1,y1,now+260)
    }
    @Test fun verticalDragChangesActualExposureAndKeepsMeteringFeedback() {
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s);var before=""
            s.onActivity {
                before=it.findViewById<TextView>(R.id.camera_readout).text.toString()
                val view=it.findViewById<PreviewView>(R.id.preview)
                drag(view,view.width*.4f,view.height*.65f,view.width*.4f,view.height*.25f)
                assertTrue(it.findViewById<GuideOverlay>(R.id.overlay).hasMeteringTarget)
            }
            await { var changed=false;s.onActivity { changed=it.findViewById<TextView>(R.id.camera_readout).text.toString()!=before };changed }
            ready(s)
        }
    }
    @Test fun zoomRulerDragUsesCameraReadbackAndQuickControlsStayAvailable() {
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s)
            var before=0f
            var fixedZoom = false
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val provider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(app).get(10, java.util.concurrent.TimeUnit.SECONDS)
            s.onActivity {
                val wheel=it.findViewById<ZoomWheelView>(R.id.zoom_wheel)
                val range = wheel.createAccessibilityNodeInfo().rangeInfo
                before = range.current
                val zoom = checkNotNull(provider.getCameraInfo(androidx.camera.core.CameraSelector.DEFAULT_BACK_CAMERA).zoomState.value)
                fixedZoom = zoom.maxZoomRatio == zoom.minZoomRatio
                assertEquals(zoom.maxZoomRatio, range.max, .01f)
                if (fixedZoom) assertFalse(wheel.isShown)
                else drag(wheel,wheel.width*.5f,wheel.height/2f,wheel.width*.76f,wheel.height/2f)
            }
            if (!fixedZoom) await { var changed=false;s.onActivity { changed=it.findViewById<ZoomWheelView>(R.id.zoom_wheel).createAccessibilityNodeInfo().rangeInfo.current>before };changed }
            s.onActivity {
                val toolbar = it.findViewById<FrameLayout>(R.id.toolbar)
                assertEquals(3, toolbar.childCount)
                assertTrue(toolbar.findViewById<View>(R.id.flash).isShown)
                val settings = toolbar.findViewById<View>(R.id.api_settings)
                assertEquals(toolbar.width / 2f, settings.x + settings.width / 2f, 1f)
                assertTrue(toolbar.findViewById<View>(R.id.ai_toggle).isShown)
                assertNull(toolbar.findViewById<View>(R.id.quick_aspect))
            }
            onView(withId(R.id.api_settings)).perform(click())
            onView(withId(R.id.quick_aspect)).check(matches(isDisplayed()))
        }
    }
}
