package dev.aicamera.app

import android.Manifest
import android.graphics.Bitmap
import android.os.SystemClock
import android.widget.ImageButton
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class ProfessionalImagingTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun await(condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+40000
        while(SystemClock.elapsedRealtime()<end) { if(condition()) return;SystemClock.sleep(100) }
        fail("Professional imaging controls did not settle")
    }
    private fun ready(s: ActivityScenario<CameraActivity>)=await {
        var ready=false;s.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready
    }
    private fun choose(group: Int,page: Int,choice: Int,actual: Int=choice) {
        onView(withId(group)).perform(scrollTo(),click())
        onView(withId(page)).perform(scrollTo(),click())
        onView(allOf(withText(choice),isDisplayed(),isAssignableFrom(android.widget.RadioButton::class.java))).perform(scrollTo(),click())
        await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString(app.getString(actual))))) }.isSuccess }
    }
    @Test fun modesAreReadBackTogetherAndSurviveRecreationAndTapFocus() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s);openProfessionalSettings()
            choose(R.id.pro_group_exposure,R.id.pro_antibanding_tab,R.string.pro_off)
            choose(R.id.pro_group_imaging,R.id.pro_noise_tab,R.string.processing_high)
            choose(R.id.pro_group_imaging,R.id.pro_edge_tab,R.string.pro_off)
            choose(R.id.pro_group_focus,R.id.pro_af_mode_tab,R.string.af_continuous)
            onView(withId(android.R.id.button1)).perform(click())
            onView(withId(R.id.preview)).perform(click())
            openProfessionalSettings()
            onView(withId(R.id.pro_group_focus)).perform(click());onView(withId(R.id.pro_af_mode_tab)).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString(app.getString(R.string.af_continuous))))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
            s.recreate();ready(s);openProfessionalSettings()
            for((group,page,expected) in listOf(
                Triple(R.id.pro_group_exposure,R.id.pro_antibanding_tab,R.string.pro_off),
                Triple(R.id.pro_group_imaging,R.id.pro_noise_tab,R.string.processing_high),
                Triple(R.id.pro_group_imaging,R.id.pro_edge_tab,R.string.pro_off),
                Triple(R.id.pro_group_focus,R.id.pro_af_mode_tab,R.string.af_continuous))) {
                onView(withId(group)).perform(scrollTo(),click());onView(withId(page)).perform(scrollTo(),click())
                await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString(app.getString(expected))))) }.isSuccess }
            }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
    @Test fun flickerFrequencyUsesLensCapabilitiesAndCannotPretendToApplyUnderManualExposure() {
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        ActivityScenario.launch(CameraActivity::class.java).use { s ->
            ready(s);onView(withId(R.id.flip)).perform(click());ready(s)
            openProfessionalSettings()
            choose(R.id.pro_group_exposure,R.id.pro_antibanding_tab,R.string.antibanding_50)
            onView(withId(R.id.pro_iso_tab)).perform(click())
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString("M · ISO")))) }.isSuccess }
            onView(withId(R.id.pro_antibanding_tab)).perform(click())
            onView(allOf(withText(R.string.antibanding_50),isDisplayed(),isAssignableFrom(android.widget.RadioButton::class.java))).check(matches(org.hamcrest.Matchers.not(isEnabled())))
            onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(R.string.pro_requires_auto_exposure)))
            onView(withId(R.id.pro_iso_tab)).perform(click())
            onView(allOf(withId(R.id.pro_auto_toggle),isDisplayed())).perform(click())
            onView(withId(R.id.pro_antibanding_tab)).perform(click())
            await { runCatching { onView(allOf(withId(R.id.pro_readback),isDisplayed())).check(matches(withText(containsString(app.getString(R.string.antibanding_50))))) }.isSuccess }
            onView(withId(android.R.id.button1)).perform(click())
        }
    }
    @Test fun selectedJpegQualityRebindsTheCameraAndIsFrozenIntoTheCapturedAsset() {
        val prefs=app.getSharedPreferences("camera",0);val before=prefs.getString("daily",null)
        InstrumentationRegistry.getInstrumentation().uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        try {
            prefs.edit().remove("daily").commit()
            ActivityScenario.launch(CameraActivity::class.java).use { s ->
                ready(s);openProfessionalSettings()
                onView(withId(R.id.pro_group_imaging)).perform(click());onView(withId(R.id.pro_quality_tab)).perform(click())
                onView(withText(app.getString(R.string.jpeg_quality_value,85))).perform(click())
                ready(s)
                assertEquals(85,OpenAiPhotography.json.decodeFromString<DailyPhotoSettings>(prefs.getString("daily",null)!!).jpegQuality)
                val previous=PhotoRepository.get(app).latest()?.id
                s.onActivity { it.findViewById<ImageButton>(R.id.shutter).performClick() }
                await { !PhotoRepository.get(app).busy && PhotoRepository.get(app).latest()?.id!=previous }
                val photo=PhotoRepository.get(app).latest()!!
                assertEquals(85,photo.edit.jpegQuality)
                val image=PhotoImagePipeline.decode(photo.original)
                try { assertTrue(image.width>0 && image.height>0) } finally { image.recycle() }
            }
        } finally { prefs.edit().apply { if(before==null) remove("daily") else putString("daily",before) }.commit() }
    }
    @Test fun editedExportsUseTheStoredQualityAndKeepTheOriginalUnchanged() {
        val dir=File(app.cacheDir,"quality-${System.nanoTime()}").apply { mkdirs() }
        val source=File(dir,"source.jpg");val low=File(dir,"low.jpg");val high=File(dir,"high.jpg")
        try {
            val random=java.util.Random(19)
            val bitmap=Bitmap.createBitmap(256,256,Bitmap.Config.ARGB_8888)
            bitmap.setPixels(IntArray(256*256) { 0xff000000.toInt() or random.nextInt(0x1000000) },0,256,0,0,256,256)
            try { source.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG,100,it)) } } finally { bitmap.recycle() }
            val digest=MessageDigest.getInstance("SHA-256").digest(source.readBytes())
            val edit=PhotoEdit(color=PhotoColor(contrast=1.05),jpegQuality=85)
            PhotoImagePipeline.write(source,low,edit);PhotoImagePipeline.write(source,high,edit.copy(jpegQuality=100))
            assertTrue(low.length()<high.length())
            assertArrayEquals(digest,MessageDigest.getInstance("SHA-256").digest(source.readBytes()))
        } finally { dir.deleteRecursively() }
    }
}
