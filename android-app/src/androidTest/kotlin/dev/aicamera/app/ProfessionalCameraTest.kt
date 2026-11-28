package dev.aicamera.app

import android.Manifest
import android.os.SystemClock
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.widget.ImageButton
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProfessionalCameraTest {
    private fun await(condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+40000
        while(SystemClock.elapsedRealtime()<end) { if(condition()) return;SystemClock.sleep(100) }
        fail("Professional camera did not settle")
    }
    private fun ready(s: ActivityScenario<CameraActivity>)=await {
        var value=false;s.onActivity { value=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };value
    }
    @Test fun whiteBalanceAndManualFocusUseActualCaptureResultModes() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s)
            openProfessionalSettings()
            val selected = JSONObject(java.io.File(app.filesDir,"diagnostics/camera-capabilities.json").readText()).getJSONObject("selected")
            val caps = app.getSystemService(CameraManager::class.java).getCameraCharacteristics(selected.getString("cameraId"))
            assumeTrue("Lens does not offer daylight WB and manual focus", caps[CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES]
                ?.contains(android.hardware.camera2.CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT) == true &&
                (caps[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f) > 0 &&
                caps[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_OFF) == true)
            onView(withId(R.id.pro_group_imaging)).perform(click())
            onView(withId(R.id.pro_wb_tab)).perform(scrollTo(),click())
            onView(withText(R.string.wb_daylight)).perform(scrollTo(),click())
            onView(allOf(withId(R.id.pro_readback),withEffectiveVisibility(Visibility.VISIBLE))).perform(scrollTo())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString(app.getString(R.string.wb_daylight))))) }.isSuccess }
            onView(withId(R.id.pro_group_focus)).perform(scrollTo(),click())
            onView(withId(R.id.pro_focus_tab)).perform(scrollTo(),click())
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("MF ·")))) }.isSuccess }
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("AF ·")))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
    @Test fun sensorExposureSurvivesRecreationAndCanCaptureBeforeReturningToAutomatic() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s)
            val report=JSONObject(java.io.File(app.filesDir,"diagnostics/camera-capabilities.json").readText())
            val id=report.getJSONObject("selected").getString("cameraId")
            val caps=app.getSystemService(CameraManager::class.java).getCameraCharacteristics(id)
            assumeTrue(caps.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)==true)
            openProfessionalSettings()
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("M · ISO")))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
            s.recreate();ready(s)
            openProfessionalSettings()
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("M · ISO")))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
            val before=PhotoRepository.get(app).latest()?.id
            s.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
            await { PhotoRepository.get(app).latest()?.id!=before && !PhotoRepository.get(app).busy };ready(s)
            val photo=PhotoRepository.get(app).latest()!!
            val image=PhotoImagePipeline.decode(photo.original)
            try { assertTrue(image.width>0 && image.height>0) } finally { image.recycle() }
            openProfessionalSettings()
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("A · ISO")))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
}
