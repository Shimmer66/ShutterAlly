package dev.aicamera.app

import android.Manifest
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.SystemClock
import android.provider.MediaStore
import android.view.View
import android.widget.Button
import android.widget.SeekBar
import androidx.camera.core.ImageCapture
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.swipeLeft
import androidx.test.espresso.action.ViewActions.swipeRight
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.allOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ShootingModeTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val modes = listOf(R.id.controls, R.id.mode_photo, R.id.mode_portrait, R.id.mode_night)

    @Before fun grantCamera() {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 40_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        fail("Timed out waiting for $description")
    }

    private fun assertMode(scenario: ActivityScenario<CameraActivity>, expected: Int) {
        await("preview and selected mode " + app.resources.getResourceEntryName(expected)) {
            var ready = false
            scenario.onActivity { camera ->
                val button = camera.findViewById<View>(expected)
                val strip = camera.findViewById<View>(R.id.mode_bar)
                ready = camera.findViewById<View>(R.id.shutter).isEnabled &&
                    camera.findViewById<PreviewView>(R.id.preview).previewStreamState.value == PreviewView.StreamState.STREAMING &&
                    button.isSelected && button.isShown && abs(button.x + button.width / 2f - strip.width / 2f) <= 1f
            }
            ready
        }
        scenario.onActivity { camera ->
            assertEquals(listOf(expected), modes.filter { camera.findViewById<View>(it).isSelected })
            assertEquals(expected == R.id.controls, camera.findViewById<View>(R.id.quick_live_controls).isShown)
            if (expected != R.id.controls) assertTrue(!camera.findViewById<View>(R.id.lens_selector).isShown)
            assertTrue(camera.findViewById<View>(R.id.mode_more).isShown)
        }
    }

    private fun assertCapturePolicy(scenario: ActivityScenario<CameraActivity>, mode: Int, changedAt: Long) {
        val portrait = mode == R.id.mode_portrait
        val expectedMode = if (portrait) "PORTRAIT" else "NIGHT"
        val expectedCapture = if (portrait) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
        val report = File(app.filesDir, "diagnostics/camera-capabilities.json")
        await("CameraX capture policy for $expectedMode") {
            val selected = runCatching { JSONObject(report.readText()) }.getOrNull()
                ?.takeIf { it.optLong("capturedAtMs") >= changedAt }?.optJSONObject("selected")
            selected?.let { it.optString("shootingMode") == expectedMode && it.optInt("captureMode", -1) == expectedCapture } == true
        }
        await("lens zoom readback for $expectedMode") {
            var matched = false
            scenario.onActivity {
                val range = it.findViewById<View>(R.id.zoom_wheel).createAccessibilityNodeInfo().rangeInfo
                val initialRatios = if (portrait) listOf(1f, 2f) else listOf(1f)
                matched = initialRatios.any { ratio -> abs(range.current - ratio.coerceIn(range.min, range.max)) < 0.02f }
            }
            matched
        }
    }

    @Test fun swipesSelectOneModeAndMoreOpensSettingsOnlyWhenTapped() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            assertMode(scenario, R.id.mode_photo)
            fun swipeAndCheck(toLeft: Boolean, mode: Int) {
                onView(withId(R.id.mode_bar)).perform(if (toLeft) swipeLeft() else swipeRight())
                assertMode(scenario, mode)
            }
            swipeAndCheck(false, R.id.controls)
            swipeAndCheck(true, R.id.mode_photo)
            swipeAndCheck(true, R.id.mode_portrait)
            swipeAndCheck(true, R.id.mode_night)
            swipeAndCheck(true, R.id.mode_night)
            onView(withId(R.id.mode_more)).perform(click())
            onView(withText(R.string.settings)).check(matches(isDisplayed()))
            onView(withId(android.R.id.button1)).perform(click())
            assertMode(scenario, R.id.mode_night)
        }
    }

    @Test fun standardPortraitOffersOnlyExtensionsAdvertisedByItsLens() {
        val preferences = app.getSharedPreferences("camera", android.content.Context.MODE_PRIVATE)
        val original = listOf("photoHdr", "portraitBokeh").associateWith { preferences.all[it] as? Boolean }
        preferences.edit().remove("photoHdr").remove("portraitBokeh").commit()
        try {
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                assertMode(scenario, R.id.mode_photo)
                val since = System.currentTimeMillis()
                onView(withId(R.id.mode_portrait)).perform(click())
                assertMode(scenario, R.id.mode_portrait)
                val report = File(app.filesDir, "diagnostics/camera-capabilities.json")
                var advertised = emptySet<String>()
                await("standard portrait and lens extension discovery") {
                    val selected = runCatching { JSONObject(report.readText()) }.getOrNull()
                        ?.takeIf { it.optLong("capturedAtMs") >= since }?.optJSONObject("selected")
                    val ready = selected?.optString("shootingMode") == "PORTRAIT" &&
                        selected.optBoolean("vendorDiscoveryReady") && selected.has("activeVendorExtension") &&
                        selected.isNull("activeVendorExtension")
                    if (ready) {
                        val effects = selected!!.getJSONArray("vendorExtensions")
                        advertised = (0 until effects.length()).map { effects.getString(it) }.toSet()
                    }
                    ready
                }
                onView(withId(R.id.mode_more)).perform(click())
                for ((name, id) in listOf("HDR" to R.id.photo_hdr, "BOKEH" to R.id.portrait_bokeh)) {
                    onView(withId(id)).check(if (name in advertised) matches(isNotChecked()) else doesNotExist())
                }
            }
        } finally {
            preferences.edit().apply {
                for ((key, previous) in original) {
                    if (previous == null) remove(key) else putBoolean(key, previous)
                }
            }.commit()
        }
    }

    @Test fun movingFromPhotoToPortraitKeepsUserSelectedZoom() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            assertMode(scenario, R.id.mode_photo)
            var ratio = 1f
            var canZoom = false
            scenario.onActivity { camera ->
                val wheel = camera.findViewById<ZoomWheelView>(R.id.zoom_wheel)
                val range = wheel.createAccessibilityNodeInfo().rangeInfo
                canZoom = range.max >= range.current * 1.1f
                ratio = range.current * 1.1f
                if (canZoom) wheel.performAccessibilityAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
            }
            assumeTrue("Lens has no additional zoom", canZoom)
            fun readbackMatches(): Boolean {
                var matches = false
                scenario.onActivity { camera ->
                    val current = camera.findViewById<ZoomWheelView>(R.id.zoom_wheel).createAccessibilityNodeInfo().rangeInfo
                    matches = abs(current.current - ratio.coerceIn(current.min, current.max)) < .015f
                }
                return matches
            }
            await("manual zoom in Photo", ::readbackMatches)
            onView(withId(R.id.mode_portrait)).perform(click())
            assertMode(scenario, R.id.mode_portrait)
            await("manual zoom in Portrait", ::readbackMatches)
        }
    }

    @Test fun proExposureRulerChangesLensReadbackAndClosesWhenLeavingPro() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            assertMode(scenario, R.id.mode_photo)
            onView(withId(R.id.controls)).perform(click())
            assertMode(scenario, R.id.controls)
            val report = File(app.filesDir, "diagnostics/camera-capabilities.json")
            var cameraId: String? = null
            await("selected professional camera") {
                val selected = runCatching { JSONObject(report.readText()).getJSONObject("selected") }.getOrNull()
                cameraId = selected?.optString("cameraId")?.takeIf { it.isNotBlank() && it != "null" }
                cameraId != null
            }
            val lens = app.getSystemService(CameraManager::class.java).getCameraCharacteristics(checkNotNull(cameraId))
            val range = lens[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]
            assumeTrue("Lens has no exposure compensation", range != null && range.lower < range.upper)

            var previous = ""
            scenario.onActivity { previous = it.findViewById<Button>(R.id.quick_ev).text.toString() }
            onView(withId(R.id.quick_ev)).perform(click())
            val ruler = allOf(isAssignableFrom(SeekBar::class.java), isDescendantOfA(withId(R.id.inline_parameter_host)))
            onView(ruler).perform(swipeLeft())
            await("changed EV on the professional control strip") {
                var changed = false
                scenario.onActivity { changed = it.findViewById<Button>(R.id.quick_ev).text.toString() != previous }
                changed
            }
            onView(withId(R.id.mode_photo)).perform(click())
            assertMode(scenario, R.id.mode_photo)
            scenario.onActivity { assertTrue(!it.findViewById<View>(R.id.inline_parameter_host).isShown) }
        }
    }

    @Test fun tappedPortraitAndNightSaveSeparatePublishedJpegsAndSurviveRotation() {
        ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
            assertMode(scenario, R.id.mode_photo)
            val repository = PhotoRepository.get(app)
            for ((mode, orientation) in listOf(
                R.id.mode_portrait to Configuration.ORIENTATION_LANDSCAPE,
                R.id.mode_night to Configuration.ORIENTATION_PORTRAIT
            )) {
                val changedAt = System.currentTimeMillis()
                onView(withId(mode)).perform(click())
                assertMode(scenario, mode)
                assertCapturePolicy(scenario, mode, changedAt)
                scenario.onActivity { camera ->
                    camera.requestedOrientation = if (orientation == Configuration.ORIENTATION_LANDSCAPE)
                        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                await("camera rotation") {
                    var rotated = false
                    scenario.onActivity { rotated = it.resources.configuration.orientation == orientation }
                    rotated
                }
                assertMode(scenario, mode)
                val previous = repository.lastUri()
                onView(withId(R.id.shutter)).perform(click())
                await("published JPEG") { repository.lastUri()?.let { it != previous } == true && !repository.busy }
                val uri = checkNotNull(repository.lastUri())
                val columns = arrayOf(MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.MIME_TYPE)
                checkNotNull(app.contentResolver.query(uri, columns, null, null, null)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                    assertEquals("image/jpeg", it.getString(1))
                }
                checkNotNull(app.contentResolver.openInputStream(uri)).use { stream ->
                    val options = BitmapFactory.Options().apply { inSampleSize = 4 }
                    val image = checkNotNull(BitmapFactory.decodeStream(stream, null, options))
                    try {
                        assertEquals("image/jpeg", options.outMimeType)
                        assertTrue(image.width > 0 && image.height > 0)
                    } finally {
                        image.recycle()
                    }
                }
                assertMode(scenario, mode)
            }
        }
    }
}
