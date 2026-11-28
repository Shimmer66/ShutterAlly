package dev.aicamera.app

import android.Manifest
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.view.View
import android.widget.ImageButton
import androidx.camera.core.CameraSelector
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.*
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.containsString
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class DeviceCaptureAidsTest {
    private val i get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=i.targetContext
    private fun await(condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+40000
        while(SystemClock.elapsedRealtime()<end) { if(condition()) return;SystemClock.sleep(100) }
        fail("Capture aids did not settle")
    }
    private fun ready(s: ActivityScenario<CameraActivity>)=await {
        var ready=false;s.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready
    }
    @Test fun gpuHistogramSurvivesCaptureAndRecreationWithoutBlockingTheViewfinder() {
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val prefs=app.getSharedPreferences("camera",0);val previous=prefs.getBoolean("previewHistogram",false)
        try {
            prefs.edit().putBoolean("previewHistogram",true).commit()
            ActivityScenario.launch(CameraActivity::class.java).use { s ->
                ready(s)
                fun sample()=await { var valid=false;s.onActivity {
                    val histogram=it.findViewById<ExposureHistogramView>(R.id.exposure_histogram)
                    valid=histogram.visibility==View.VISIBLE && histogram.histogram?.let { value -> value.pixels==4096 && value.bins.sum()==4096 }==true
                };valid }
                sample()
                val before=PhotoRepository.get(app).latest()?.id
                s.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
                await { !PhotoRepository.get(app).busy && PhotoRepository.get(app).latest()?.id!=before };ready(s);sample()
                s.recreate();ready(s);sample()
                onView(withId(R.id.mode_more)).perform(click())
                onView(withText(R.string.capture_aids)).perform(click())
                onView(withId(R.id.histogram_enabled)).perform(click())
                onView(withId(android.R.id.button1)).perform(click())
                s.onActivity { assertEquals(View.GONE,it.findViewById<View>(R.id.exposure_histogram).visibility) }
            }
        } finally { prefs.edit().putBoolean("previewHistogram",previous).commit() }
    }
    @Test fun lensCatalogOnlyOffersCameraXAccessibleCameraIds() {
        val provider=ProcessCameraProvider.getInstance(app).get(20,TimeUnit.SECONDS)
        i.runOnMainSync {
            val actual=provider.availableCameraInfos.map { Camera2CameraInfo.from(it).cameraId }.toSet()
            for(facing in listOf(CameraSelector.LENS_FACING_BACK,CameraSelector.LENS_FACING_FRONT)) {
                val lenses=CameraLensCatalog.list(provider,facing)
                assertTrue(lenses.all { it.id in actual })
                lenses.forEach { assertTrue(provider.hasCamera(CameraLensCatalog.selector(facing,it.id))) }
            }
            assertFalse(provider.hasCamera(CameraLensCatalog.selector(CameraSelector.LENS_FACING_BACK,"not-a-camera")))
        }
    }
    @Test fun opticalStabilizationIsCapabilityGatedAndDisplaysCaptureReadback() {
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val prefs=app.getSharedPreferences("camera",0);val previous=prefs.getBoolean("opticalStabilization",true)
        try {
            ActivityScenario.launch(CameraActivity::class.java).use { s ->
                ready(s)
                val provider=ProcessCameraProvider.getInstance(app).get(20,TimeUnit.SECONDS)
                var supported=false
                i.runOnMainSync {
                    val info=CameraSelector.DEFAULT_BACK_CAMERA.filter(provider.availableCameraInfos).first()
                    supported=Camera2CameraInfo.from(info).getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                        ?.contains(android.hardware.camera2.CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)==true
                }
                openProfessionalSettings()
                onView(withId(R.id.pro_group_aids)).perform(click())
                if(supported) {
                    onView(withId(R.id.pro_ois_tab)).perform(scrollTo(),click())
                    onView(withId(R.id.ois_enabled)).perform(click())
                    val expected=app.getString(if(previous) R.string.disabled else R.string.enabled)
                    await { runCatching { onView(withId(R.id.ois_readback)).check(matches(withText(containsString(expected)))) }.isSuccess }
                } else onView(withId(R.id.pro_ois_tab)).check(doesNotExist())
                onView(withId(android.R.id.button1)).perform(click())
            }
        } finally { prefs.edit().putBoolean("opticalStabilization",previous).commit() }
    }
}
