package dev.aicamera.app

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DailyCameraTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=instrumentation.targetContext
    @Before fun prepare() {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        app.getSharedPreferences("camera",0).edit().putString("daily",OpenAiPhotography.json.encodeToString(DailyPhotoSettings.serializer(),DailyPhotoSettings())).commit()
    }
    private fun await(condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+40000
        while (SystemClock.elapsedRealtime()<end) { if (condition()) return; SystemClock.sleep(100) }
        fail("Native daily-camera operation timed out")
    }
    private fun ready(scenario: ActivityScenario<CameraActivity>)=await {
        var value=false
        scenario.onActivity { value=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING }
        value
    }
    private fun latestId()=app.getSharedPreferences("camera",0).getString("lastPhotoId",null)
    private fun selectedReport(sinceMs: Long): JSONObject {
        val file=java.io.File(app.filesDir,"diagnostics/camera-capabilities.json")
        var report: JSONObject?=null
        await {
            report=runCatching { JSONObject(file.readText()) }.getOrNull()
            report?.optLong("capturedAtMs",0)?.let { it>=sinceMs }==true && report?.optJSONObject("selected")?.has("cameraId")==true
        }
        return report!!.getJSONObject("selected")
    }
    private fun capture(scenario: ActivityScenario<CameraActivity>): PhotoRepository.Entry {
        ready(scenario); val previous=latestId()
        scenario.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
        await { latestId()!=null && latestId()!=previous }; ready(scenario)
        return checkNotNull(PhotoRepository.get(app).latest())
    }
    @Test fun selectedAspectsAreTheActualSavedJpegShapes() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            for ((id,ratio) in listOf(R.id.aspect_4_3 to .75,R.id.aspect_1_1 to 1.0,R.id.aspect_16_9 to 9.0/16)) {
                onView(withId(R.id.api_settings)).perform(click())
                onView(withId(R.id.quick_aspect)).perform(click()); onView(withText(when(id) { R.id.aspect_4_3 -> "4:3";R.id.aspect_1_1 -> "1:1";else -> "16:9" })).perform(click()); ready(scenario)
                val photo=capture(scenario)
                val image=PhotoImagePipeline.decode(photo.original)
                try { assertEquals(ratio,image.width.toDouble()/image.height,.02) } finally { image.recycle() }
            }
        }
    }
    @Test fun volumePressCapturesOnceDespiteHeldKeyRepeats() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario); val previous=latestId()
            val before=PhotoRepository.get(app).entries().size
            scenario.onActivity {
                it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_VOLUME_DOWN))
                for (repeat in 1..5) it.dispatchKeyEvent(KeyEvent(0,0,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_VOLUME_DOWN,repeat))
            }
            await { latestId()!=null && latestId()!=previous }; ready(scenario)
            scenario.onActivity {
                it.dispatchKeyEvent(KeyEvent(0,0,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_VOLUME_DOWN,6))
                it.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_VOLUME_DOWN))
            }
            val captured=latestId(); SystemClock.sleep(500); assertEquals(captured,latestId())
            assertEquals(before+1,PhotoRepository.get(app).entries().size)
        }
    }
    @Test fun timerCanBeCanceledAndDoesNotFireAfterRecreation() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario); val previous=latestId()
            onView(withId(R.id.api_settings)).perform(click())
            onView(withId(R.id.quick_timer)).perform(click()); onView(withText(R.string.timer_three)).perform(click())
            scenario.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
            await { var shown=false; scenario.onActivity { shown=it.findViewById<View>(R.id.countdown).visibility==View.VISIBLE }; shown }
            scenario.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
            SystemClock.sleep(3300); assertEquals(previous,latestId())
            scenario.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
            scenario.recreate(); ready(scenario)
            SystemClock.sleep(3300); assertEquals(previous,latestId())
            capture(scenario)
        }
    }
    @Test fun landscapeUsesNativeLayoutAndSavesLandscapePhoto() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            scenario.onActivity { it.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            await { var landscape=false; scenario.onActivity { landscape=it.resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE }; landscape }
            ready(scenario)
            val photo=capture(scenario)
            val image=PhotoImagePipeline.decode(photo.original)
            try { assertEquals(4.0/3,image.width.toDouble()/image.height,.02) } finally { image.recycle() }
            scenario.onActivity {
                val toolbar = it.findViewById<View>(R.id.toolbar)
                assertTrue(toolbar.width > toolbar.height)
                val preview = it.findViewById<View>(R.id.viewfinder)
                val previewStart = IntArray(2).also(preview::getLocationOnScreen)
                val shutterStart = IntArray(2).also(it.findViewById<View>(R.id.shutter)::getLocationOnScreen)
                assertTrue(shutterStart[0] >= previewStart[0] + preview.width)
            }
            instrumentation.uiAutomation.takeScreenshot()?.let { screenshot ->
                java.io.File(app.filesDir,"qa-landscape.png").outputStream().use { screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }; screenshot.recycle()
            }
            scenario.onActivity { it.requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            ready(scenario)
        }
    }
    @Test fun capabilityReportUsesActualPublicCameraInventoryAndExcludesCredentials() {
        val manager=app.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val report=JSONObject(CameraDiagnostics.write(app,JSONObject().put("test","inventory")).readText())
        val cameras=report.getJSONArray("cameras")
        assertEquals(manager.cameraIdList.toSet(),(0 until cameras.length()).map { cameras.getJSONObject(it).getString("id") }.toSet())
        assertTrue(report.getLong("ramBytes")>0); assertTrue(report.getJSONObject("memory").getInt("totalPssKb")>0)
        assertFalse(report.toString().contains("Authorization")); assertFalse(report.toString().contains("apiKey"))
    }
    @Test fun selectedResolutionUsesSupportedNativeBufferAndReportsItsActualCrop() {
        val start=System.currentTimeMillis()
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            val previous=selectedReport(start)
            val bufferWidth=previous.getInt("jpegBufferWidth"); val bufferHeight=previous.getInt("jpegBufferHeight")
            val (w,h)=PhotoViewfinderGeometry.fit(bufferWidth,bufferHeight,PhotoAspect.FOUR_THREE,true)
            val change=System.currentTimeMillis()
            onView(withId(R.id.mode_more)).perform(click()); onView(withText(R.string.resolution)).perform(click())
            // Several native buffers can produce the same crop; select the first physically supported one.
            onView(withText(app.getString(R.string.resolution_value,w,h))).perform(click())
            ready(scenario)
            val actual=selectedReport(change)
            assertFalse(actual.isNull("requestedBufferWidth"))
            assertEquals(actual.getInt("requestedBufferWidth"),actual.getInt("jpegBufferWidth"))
            assertEquals(actual.getInt("requestedBufferHeight"),actual.getInt("jpegBufferHeight"))
            val photo=capture(scenario); val image=PhotoImagePipeline.decode(photo.original)
            try {
                assertEquals(actual.getInt("cropWidth")*actual.getInt("cropHeight"),image.width*image.height)
            } finally { image.recycle() }
        }
    }
    @Test fun availableLocksUseCaptureReadbackAndUnsupportedSwitchesStayDisabled() {
        val start=System.currentTimeMillis()
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            val selected=selectedReport(start)
            val characteristics=app.getSystemService(android.hardware.camera2.CameraManager::class.java).getCameraCharacteristics(selected.getString("cameraId"))
            val ae=characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE)==true
            val awb=characteristics.get(android.hardware.camera2.CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE)==true
            openProfessionalSettings()
            onView(withId(R.id.pro_group_aids)).perform(click())
            onView(withId(R.id.control_locks)).perform(scrollTo(),click())
            onView(withId(R.id.ae_lock)).check { view,_ -> assertEquals(ae,view.isEnabled) }
            onView(withId(R.id.awb_lock)).check { view,_ -> assertEquals(awb,view.isEnabled) }
            if (ae) onView(withId(R.id.ae_lock)).perform(scrollTo(),click())
            onView(withId(android.R.id.button1)).perform(click())
            ready(scenario)
            if (ae) await {
                var locked=false; scenario.onActivity { locked=it.findViewById<android.widget.TextView>(R.id.lock_status).text.contains(app.getString(R.string.ae_lock)) }; locked
            }
            if (awb) {
                openProfessionalSettings()
                onView(withId(R.id.pro_group_aids)).perform(click())
            onView(withId(R.id.control_locks)).perform(scrollTo(),click())
                onView(withId(R.id.awb_lock)).perform(scrollTo(),click())
                onView(withId(android.R.id.button1)).perform(click())
                await {
                    var locked=false; scenario.onActivity { locked=it.findViewById<android.widget.TextView>(R.id.lock_status).text.contains(app.getString(R.string.awb_lock)) }; locked
                }
            }
            capture(scenario)
        }
    }
    @Test fun unsupportedRequestedSizeRecoversToAnActualSupportedStream() {
        val invalid=DailyPhotoSettings(width=2,height=2)
        app.getSharedPreferences("camera",0).edit().putString("daily",OpenAiPhotography.json.encodeToString(DailyPhotoSettings.serializer(),invalid)).commit()
        val start=System.currentTimeMillis()
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            val actual=selectedReport(start)
            assertTrue(actual.isNull("requestedBufferWidth"))
            assertTrue(actual.getInt("jpegBufferWidth")>2 && actual.getInt("jpegBufferHeight")>2)
            capture(scenario)
        }
    }
    @Test fun repeatedFormatChangesReleasePreviousRenderThreads() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            repeat(12) { iteration ->
                onView(withId(R.id.api_settings)).perform(click())
                onView(withId(R.id.quick_aspect)).perform(click())
                onView(withText(listOf("1:1","16:9","4:3")[iteration%3])).perform(click())
                ready(scenario)
            }
            await { Thread.getAllStackTraces().keys.count { it.name=="camera-color" && it.isAlive }<=2 }
            capture(scenario)
        }
        await { Thread.getAllStackTraces().keys.none { it.name=="camera-color" && it.isAlive } }
    }
    @Test fun colorUndoIsAvailableImmediatelyAndCannotRestoreAnotherLensState() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            ready(scenario)
            fun chooseWarm() {
                openProfessionalSettings()
                onView(withId(R.id.pro_group_imaging)).perform(click())
                onView(withId(R.id.pro_color_tab)).perform(scrollTo(),click())
                onView(withText(R.string.color_warm)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                openProfessionalSettings()
            }
            chooseWarm()
            onView(withId(R.id.camera_undo)).check { view,_ -> assertTrue(view.isEnabled) }
            onView(withId(R.id.camera_undo)).perform(scrollTo(),click())
            onView(withId(android.R.id.button1)).perform(click())
            val photo=capture(scenario)
            assertTrue(photo.edit.color.neutral)
            chooseWarm();onView(withId(android.R.id.button1)).perform(click())
            onView(withId(R.id.flip)).perform(click());ready(scenario)
            openProfessionalSettings()
            onView(withId(R.id.camera_undo)).check { view,_ -> assertFalse(view.isEnabled) }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
}
