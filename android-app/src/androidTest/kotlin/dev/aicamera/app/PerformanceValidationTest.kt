package dev.aicamera.app

import android.Manifest
import android.graphics.*
import android.os.SystemClock
import android.widget.ImageButton
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Explicit harness only. Synthetic large images and emulator soak are not phone/AI quality gates. */
@RunWith(AndroidJUnit4::class)
class PerformanceValidationTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=instrumentation.targetContext
    @Test fun explicitPerformanceValidation() {
        val mode=InstrumentationRegistry.getArguments().getString("performanceMode")
        assumeTrue("Run scripts/verify-android-performance.py",mode!=null)
        when (mode) { "large" -> largeImages(); "soak" -> soak(); else -> error("Unknown performance mode") }
    }
    private fun digest(file: File)=file.inputStream().use { stream ->
        val hash=MessageDigest.getInstance("SHA-256");val block=ByteArray(65536)
        while (true) { val n=stream.read(block);if (n<0) break;hash.update(block,0,n) }
        hash.digest().toList()
    }
    private fun largeImages() {
        val directory=File(app.cacheDir,"large-validation").apply { mkdirs() }
        val rows=JSONArray()
        try {
            for ((w,h) in listOf(4000 to 3000,4608 to 3456)) {
                val input=File(directory,"source.jpg");val output=File(directory,"output.jpg")
                val bitmap=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
                Canvas(bitmap).drawRect(0f,0f,w.toFloat(),h.toFloat(),Paint().apply {
                    shader=LinearGradient(0f,0f,w.toFloat(),h.toFloat(),Color.rgb(20,70,140),Color.rgb(230,190,100),Shader.TileMode.CLAMP)
                })
                input.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,95,it)) };bitmap.recycle()
                val before=digest(input)
                val peak=AtomicLong();val observations=AtomicLong()
                val sampling=Executors.newSingleThreadScheduledExecutor()
                val sample=sampling.scheduleWithFixedDelay({
                    val pss=CameraDiagnostics.memory(app).getLong("totalPssKb")
                    peak.accumulateAndGet(pss,::maxOf);observations.incrementAndGet()
                },0,100,TimeUnit.MILLISECONDS)
                val start=SystemClock.elapsedRealtimeNanos()
                var elapsed=0L
                try {
                    PhotoImagePipeline.write(input,output,PhotoEdit(color=PhotoColor(.3,.1,1.08,1.05,-.2,.1),quarterTurns=1))
                    elapsed=SystemClock.elapsedRealtimeNanos()-start
                } finally { sample.cancel(false);sampling.shutdown();assertTrue(sampling.awaitTermination(5,TimeUnit.SECONDS)) }
                assertEquals(before,digest(input))
                val info=BitmapFactory.Options().apply { inJustDecodeBounds=true };BitmapFactory.decodeFile(output.path,info)
                assertEquals(h,info.outWidth);assertEquals(w,info.outHeight)
                rows.put(JSONObject().put("inputWidth",w).put("inputHeight",h).put("pixels",w.toLong()*h)
                    .put("durationMs",elapsed/1e6).put("observedPeakPssKb",peak.get()).put("pssObservations",observations.get())
                    .put("outputBytes",output.length()).put("originalUnchanged",true))
            }
            File(app.filesDir,"large-performance.json").writeText(JSONObject().put("cases",rows)
                .put("scope","Synthetic Android image processing; 100ms sampling is not an exact peak; not Redmi timing").toString(2))
        } finally { directory.deleteRecursively() }
    }
    private fun soak() {
        val duration=InstrumentationRegistry.getArguments().getString("durationMs")?.toLong() ?: 600000L
        require(duration>=600000) { "The full soak must last at least ten minutes" }
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        app.getSharedPreferences("camera",0).edit().putString("daily",OpenAiPhotography.json.encodeToString(DailyPhotoSettings.serializer(),DailyPhotoSettings())).commit()
        // A new recorder run identifies the evidence; never enable cloud inference or touch the API key.
        val metrics=CameraMetrics.get(app);val enabledBefore=metrics.enabled;metrics.enable(true)
        var shots=0
        val started=SystemClock.elapsedRealtime()
        fun waitUntil(condition: () -> Boolean) {
            val deadline=SystemClock.elapsedRealtime()+40000
            while (SystemClock.elapsedRealtime()<deadline) { if (condition()) return;SystemClock.sleep(100) }
            fail("Soak camera operation timed out")
        }
        try {
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                waitUntil { var ready=false;scenario.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
                    it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready }
                openProfessionalSettings()
                androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.pro_group_imaging)).perform(androidx.test.espresso.action.ViewActions.click())
                androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(R.id.pro_color_tab)).perform(androidx.test.espresso.action.ViewActions.scrollTo(),androidx.test.espresso.action.ViewActions.click())
                androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withText(R.string.color_warm)).perform(androidx.test.espresso.action.ViewActions.click())
                androidx.test.espresso.Espresso.onView(androidx.test.espresso.matcher.ViewMatchers.withId(android.R.id.button1)).perform(androidx.test.espresso.action.ViewActions.click())
                val begin=SystemClock.elapsedRealtime();var next=begin
                while (SystemClock.elapsedRealtime()-begin<duration) {
                    if (SystemClock.elapsedRealtime()>=next) {
                        val previous=PhotoRepository.get(app).latest()?.id
                        scenario.onActivity { assertTrue(it.findViewById<ImageButton>(R.id.shutter).performClick()) }
                        waitUntil { !PhotoRepository.get(app).busy && PhotoRepository.get(app).latest()?.id!=previous }
                        shots++;next=begin+shots*15000L
                        File(app.filesDir,"soak-progress.json").writeText(JSONObject().put("shots",shots).put("elapsedMs",SystemClock.elapsedRealtime()-begin).toString())
                    }
                    SystemClock.sleep(200)
                }
            }
            metrics.enable(false)
            File(app.filesDir,"soak-metrics.zip").outputStream().use(metrics::export)
            File(app.filesDir,"soak-result.json").writeText(JSONObject().put("durationMs",duration).put("totalElapsedMs",SystemClock.elapsedRealtime()-started)
                .put("shots",shots).put("style","warm").put("cloudEnabled",false).put("deviceModel",android.os.Build.MODEL)
                .put("scope","Native emulator viewfinder and capture; no cloud workload; not Redmi performance").toString(2))
        } finally { metrics.enable(enabledBefore) }
    }
}
