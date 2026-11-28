package dev.aicamera.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import org.json.JSONObject

@RunWith(AndroidJUnit4::class)
class CameraMetricsTest {
    private val app get()=InstrumentationRegistry.getInstrumentation().targetContext
    private val metrics get()=CameraMetrics.get(app)
    private fun exported(): String {
        val output=ByteArrayOutputStream();metrics.export(output)
        return ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            buildString { while (true) { val item=zip.nextEntry ?: break; if (item.name.endsWith(".jsonl")) append(zip.readBytes().toString(Charsets.UTF_8));zip.closeEntry() } }
        }
    }
    @Test fun cameraCaptureStagesShareOneIdAndExportChronologicalTimestamps() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName,android.Manifest.permission.CAMERA)
        app.getSharedPreferences("camera",0).edit().putString("daily",dev.aicamera.core.OpenAiPhotography.json.encodeToString(
            dev.aicamera.core.DailyPhotoSettings.serializer(),dev.aicamera.core.DailyPhotoSettings())).commit()
        val before=metrics.enabled;metrics.enable(true)
        fun await(condition: () -> Boolean) {
            val end=SystemClock.elapsedRealtime()+40000
            while (SystemClock.elapsedRealtime()<end) { if (condition()) return;SystemClock.sleep(100) }
            fail("Camera metrics capture timed out")
        }
        try {
            androidx.test.core.app.ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                await { var ready=false;scenario.onActivity { ready=it.findViewById<android.widget.ImageButton>(R.id.shutter).isEnabled };ready }
                val previous=PhotoRepository.get(app).latest()?.id
                scenario.onActivity { it.findViewById<android.widget.ImageButton>(R.id.shutter).performClick() }
                await { !PhotoRepository.get(app).busy && PhotoRepository.get(app).latest()?.id!=previous }
                val id=checkNotNull(PhotoRepository.get(app).latest()).id
                val events=exported().lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.filter { it.optString("captureId")==id }.toList()
                val exif = androidx.exifinterface.media.ExifInterface(checkNotNull(PhotoRepository.get(app).entry(id)).original)
                val exposure = exif.getAttributeDouble(androidx.exifinterface.media.ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                val iso = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
                val recorded = events.single { it.getString("type") == "capture_exif" }
                assertEquals(exposure > 0, recorded.has("stillExposureNs"))
                assertEquals(iso > 0, recorded.has("stillIso"))
                if (iso > 0) assertEquals(iso, recorded.getInt("stillIso"))
                if (exposure > 0) assertEquals(exposure * 1e9, recorded.getDouble("stillExposureNs"), 1.0)
                val phases=listOf("shutter","capture_prepare","original_ready","rendered","published")
                val timestamps=phases.map { phase -> events.first { it.getString("type")==phase }.getLong("elapsedNs") }
                assertEquals(timestamps.sorted(),timestamps)
                assertTrue(timestamps.last()>timestamps.first())
            }
            metrics.enable(false)
            java.io.File(app.filesDir,"metrics-validation.zip").outputStream().use { metrics.export(it) }
        } finally { metrics.enable(before) }
    }
    @Test fun eventWhitelistExcludesSecretsAndRawTextAndDisabledRecordingDropsEvents() {
        val before=metrics.enabled;val id=UUID.randomUUID().toString()
        try {
            metrics.enable(false);metrics.event("disabled_probe",mapOf("sessionId" to id))
            SystemClock.sleep(200);assertFalse(exported().contains(id))
            metrics.enable(true)
            metrics.event("privacy_probe",mapOf("sessionId" to id,"apiKey" to "secret-must-not-export", "instruction" to "raw-photo-text-must-not-export", "durationNs" to 123L))
            val end=SystemClock.elapsedRealtime()+5000
            var data=""
            while (SystemClock.elapsedRealtime()<end) { data=exported();if (data.contains(id)) break;SystemClock.sleep(50) }
            assertTrue(data.contains(id));assertFalse(data.contains("secret-must-not-export"));assertFalse(data.contains("raw-photo-text-must-not-export"))
        } finally { metrics.enable(before) }
    }
    @Test fun samplerRunsOffMainAndStopsAfterClosingSubscription() {
        val before=metrics.enabled;val called=CountDownLatch(1);val count=java.util.concurrent.atomic.AtomicInteger()
        metrics.enable(true)
        val subscription=metrics.sample {
            check(android.os.Looper.myLooper()!=android.os.Looper.getMainLooper())
            val value=count.incrementAndGet().toLong();called.countDown();999L to value
        }
        try {
            assertTrue(called.await(5,TimeUnit.SECONDS));subscription.close()
            val observed=count.get();SystemClock.sleep(1200);assertEquals(observed,count.get())
            val end=SystemClock.elapsedRealtime()+3000
            var data=""
            while (SystemClock.elapsedRealtime()<end) { data=exported();if (data.contains("memory_sample")) break;SystemClock.sleep(50) }
            val sample=data.lineSequence().filter { it.isNotBlank() }.map { JSONObject(it) }.last { it.optString("type")=="memory_sample" }
            assertTrue(sample.getJSONObject("memory").getInt("totalPssKb")>0)
            assertTrue(sample.getLong("samplingCostNs")>0)
        } finally { subscription.close();metrics.enable(before) }
    }
    @Test fun eventFloodKeepsDiskUseBounded() {
        val before=metrics.enabled;metrics.enable(true)
        try {
            repeat(8000) { metrics.event("bounded_probe",mapOf("sequence" to it.toLong(),"responseId" to "x".repeat(128))) }
            val end=SystemClock.elapsedRealtime()+5000
            while (SystemClock.elapsedRealtime()<end) { SystemClock.sleep(50) }
            val logs=java.io.File(app.filesDir,"diagnostics").listFiles().orEmpty().filter { it.name.startsWith("performance-") }
            assertTrue(logs.size<=4);assertTrue(logs.sumOf { it.length() }<=4*(512*1024+8192))
        } finally { metrics.enable(before) }
    }
}
