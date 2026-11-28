package dev.aicamera.app

import android.Manifest
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.widget.ImageButton
import android.widget.Button
import android.view.View
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class CameraSmokeTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext

    @Before fun grantCamera() {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
    }
    private fun await(timeoutMs: Long = 40000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        fail("Timed out waiting for the native camera adapter")
    }
    private fun awaitCamera(scenario: ActivityScenario<CameraActivity>) = await {
        val enabled = AtomicBoolean()
        scenario.onActivity { enabled.set(it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value == PreviewView.StreamState.STREAMING) }
        enabled.get()
    }
    private fun photoCount(): Int = app.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        arrayOf(MediaStore.Images.Media._ID), "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ?",
        arrayOf("AICamera_%"), null)!!.use { it.count }

    @Test fun manualCapturePublishesOneValidJpegDespiteRepeatedClick() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            awaitCamera(scenario)
            // Unconfigured AI must not fabricate a coaching instruction.
            val store = ApiSettingsStore(app)
            scenario.onActivity {
                assertNull(it.findViewById<View>(R.id.assistant_input))
                assertNull(it.findViewById<View>(R.id.apply_advice))
            }
            val before = photoCount()
            val oldUri = app.getSharedPreferences("camera", 0).getString("lastPhoto", null)
            scenario.onActivity {
                val button = it.findViewById<ImageButton>(R.id.shutter)
                button.performClick()
                button.performClick()
            }
            await { app.getSharedPreferences("camera", 0).getString("lastPhoto", null).let { it != null && it != oldUri } }
            awaitCamera(scenario)
            assertEquals(before + 1, photoCount())
            val uri = Uri.parse(app.getSharedPreferences("camera", 0).getString("lastPhoto", null))
            app.contentResolver.query(uri, arrayOf(MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.SIZE), null, null, null)!!.use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertTrue(it.getLong(1) > 0)
            }
            app.contentResolver.openInputStream(uri)!!.use {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(it, null, options)
                assertTrue(options.outWidth > 0); assertTrue(options.outHeight > 0)
                assertEquals("image/jpeg", options.outMimeType)
            }
        }
    }

    @Test fun recreationPreservesUserExpressionAndRebindsCamera() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            awaitCamera(scenario)
            openAssistantPreferences()
            onView(withId(R.id.expression)).perform(click())
            onView(withText(R.string.close)).perform(click())
            onView(withId(R.id.api_settings)).perform(click())
            onView(withId(R.id.settings_grid)).perform(click())
            scenario.recreate()
            awaitCamera(scenario)
            openAssistantPreferences()
            onView(withId(R.id.expression)).check(matches(withText(R.string.smile)))
            onView(withText(R.string.close)).perform(click())
            scenario.onActivity { assertFalse(it.findViewById<GuideOverlay>(R.id.overlay).grid) }
        }
    }

    @Test fun switchingLensesReopensTheNativeCamera() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            awaitCamera(scenario)
            scenario.onActivity { assertTrue(it.findViewById<Button>(R.id.flip).isEnabled) }
            onView(withId(R.id.flip)).perform(click())
            awaitCamera(scenario)
            onView(withId(R.id.preview)).perform(click())
            onView(withId(R.id.flip)).perform(click())
            awaitCamera(scenario)
        }
    }

    @Test fun livePreviewDoesNotCoverTheToolbar() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            awaitCamera(scenario)
            var x=0;var y=0
            scenario.onActivity {
                val toolbar=it.findViewById<View>(R.id.toolbar)
                val location=IntArray(2);toolbar.getLocationOnScreen(location)
                x=location[0]+(4*it.resources.displayMetrics.density).toInt()
                y=location[1]+toolbar.height/2
            }
            val screenshot=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val color=screenshot.getPixel(x,y)
                assertTrue("Preview covered the toolbar",Color.red(color)<60 && Color.green(color)<60 && Color.blue(color)<60)
            } finally { screenshot.recycle() }
        }
    }
}
