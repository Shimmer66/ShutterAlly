package dev.aicamera.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FocusShutterTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext

    private fun withCamera(test: (ActivityScenario<CameraActivity>) -> Unit) {
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val prefs = app.getSharedPreferences("camera", Context.MODE_PRIVATE)
        // Use the ordinary, untimed Photo session even when run after a settings test.
        val daily = prefs.getString("daily", null)
        val hdr = prefs.all["photoHdr"] as? Boolean
        try {
            prefs.edit().remove("daily").remove("photoHdr").commit()
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                await("streaming and available shutter") {
                    var ready = false
                    scenario.onActivity { camera ->
                        ready = camera.findViewById<View>(R.id.shutter).isEnabled &&
                            camera.findViewById<PreviewView>(R.id.preview).previewStreamState.value == PreviewView.StreamState.STREAMING
                    }
                    ready
                }
                test(scenario)
            }
        } finally {
            prefs.edit().apply {
                putString("daily", daily)
                if (hdr == null) remove("photoHdr") else putBoolean("photoHdr", hdr)
            }.commit()
        }
    }

    private fun await(description: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(40)
        }
        fail("Timed out waiting for $description")
    }

    private fun tap(camera: CameraActivity, id: Int) {
        val view = camera.findViewById<View>(id)
        val corner = IntArray(2)
        view.getLocationInWindow(corner)
        val x = corner[0] + view.width / 2f
        val y = corner[1] + view.height / 2f
        val down = SystemClock.uptimeMillis()
        for (action in intArrayOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { camera.dispatchTouchEvent(event) } finally { event.recycle() }
        }
    }

    private fun focus(camera: CameraActivity) {
        tap(camera, R.id.preview)
        assertTrue("Preview tap did not set a focus point", camera.findViewById<GuideOverlay>(R.id.overlay).hasMeteringTarget)
    }

    private fun volumePress(camera: CameraActivity) {
        camera.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP))
        camera.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_UP))
    }

    private fun published(): Set<Long> {
        val media = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        return checkNotNull(app.contentResolver.query(media, arrayOf(MediaStore.Images.Media._ID),
            "relative_path=? AND owner_package_name=? AND mime_type=? AND is_pending=0",
            arrayOf("${Environment.DIRECTORY_PICTURES}/AICamera/", app.packageName, "image/jpeg"), null)).use { rows ->
            buildSet { while (rows.moveToNext()) add(rows.getLong(0)) }
        }
    }

    private fun assertOneCapture(before: Set<Long>) {
        val repository = PhotoRepository.get(app)
        await("published JPEG") { !repository.busy && (published() - before).isNotEmpty() }
        // Also observe beyond the focus deferral window to catch a duplicate timer callback.
        SystemClock.sleep(1000)
        instrumentation.waitForIdleSync()
        await("idle capture repository") { !repository.busy }
        val added = published() - before
        assertEquals("A single early capture intent must publish exactly one image", 1, added.size)
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, added.single())
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        checkNotNull(app.contentResolver.openInputStream(uri)).use { BitmapFactory.decodeStream(it, null, options) }
        assertEquals("image/jpeg", options.outMimeType)
        assertTrue(options.outWidth > 0 && options.outHeight > 0)
    }

    @Test fun touchingTheShutterImmediatelyAfterTappingThePreviewPublishesOneJpeg() = withCamera { scenario ->
        val before = published()
        scenario.onActivity { camera ->
            focus(camera)
            tap(camera, R.id.shutter)
        }
        assertOneCapture(before)
    }

    @Test fun repeatedVolumePressesDuringTheSameFocusPublishOneJpeg() = withCamera { scenario ->
        val before = published()
        scenario.onActivity { camera ->
            focus(camera)
            volumePress(camera)
            volumePress(camera)
        }
        assertOneCapture(before)
    }

    @Test fun switchingModeInTheSameTurnCancelsThePendingPress() = withCamera { scenario ->
        val before = published()
        scenario.onActivity { camera ->
            focus(camera)
            volumePress(camera)
            // Use the regular mode selection, before queued CameraX focus callbacks run.
            val pro = camera.findViewById<View>(R.id.controls)
            pro.performClick()
            assertTrue("Mode change must be accepted while a tap-focus intent is pending", pro.isSelected)
        }
        SystemClock.sleep(1500)
        await("idle after switching mode") { !PhotoRepository.get(app).busy }
        assertEquals("A pending shutter from Photo must not publish in Pro", before, published())
    }
}
