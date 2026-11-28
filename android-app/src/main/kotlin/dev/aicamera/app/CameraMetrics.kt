package dev.aicamera.app

import android.content.Context
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToLong

/** Opt-in, bounded local diagnostics. Never accepts arbitrary text, images, API settings or error bodies. */
class CameraMetrics private constructor(private val app: Context) {
    private val preferences=app.getSharedPreferences("metrics",Context.MODE_PRIVATE)
    @Volatile var enabled=preferences.getBoolean("enabled",false); private set
    private val worker=ScheduledThreadPoolExecutor(1) { task -> backgroundThread(task,"camera-metrics") }.apply { removeOnCancelPolicy=true }
    private val memoryWorker=java.util.concurrent.Executors.newSingleThreadExecutor { task -> backgroundThread(task,"camera-memory") }
    private val memoryInFlight=java.util.concurrent.atomic.AtomicBoolean()
    private val pending=AtomicInteger()
    private val dropped=AtomicLong()
    private val errors=AtomicLong()
    private val runId=java.util.UUID.randomUUID().toString()
    private val files=File(app.filesDir,"diagnostics").apply { mkdirs() }
    private val diskLock=Any()
    fun enable(value: Boolean) {
        if (enabled==value) return
        enabled=value;preferences.edit().putBoolean("enabled",value).apply()
        enqueue(base(if (value) "recording_start" else "recording_stop"))
    }
    fun event(type: String,values: Map<String,Any?> = emptyMap()) {
        if (!enabled) return
        runCatching { recordEvent(type,values) }.onFailure { errors.incrementAndGet() }
    }
    /** Read only the saved capture's exposure tags, on the repository's background executor. */
    fun recordStillExposure(id: String, jpeg: File) {
        if (!enabled) return
        try {
            val exif = ExifInterface(jpeg)
            val seconds = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
            val iso = exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)
            event("capture_exif", buildMap {
                put("captureId", id)
                if (seconds.isFinite() && seconds > 0) put("stillExposureNs", (seconds * 1e9).roundToLong())
                if (iso > 0) put("stillIso", iso)
            })
        } catch (_: java.io.IOException) {
            // Metadata is optional, the repository can still publish a decodable JPEG.
        } catch (_: RuntimeException) {
            // Some devices write invalid exposure rationals.
        }
    }
    private fun recordEvent(type: String,values: Map<String,Any?>) {
        if (!type.matches(Regex("[a-z0-9_]{1,48}"))) return
        val record=base(type)
        for ((key,value) in values) {
            if (key !in allowed) continue
            when (value) {
                is Boolean,is Int,is Long -> record.put(key,value)
                is Double -> if (value.isFinite()) record.put(key,value)
                is Float -> if (value.isFinite()) record.put(key,value)
                is String -> if (key in identifiers && value.length<=128 && value.none { it.isISOControl() }) record.put(key,value)
            }
        }
        enqueue(record)
    }
    /** Called only for a resumed viewfinder; closing releases its Activity-bound supplier. */
    fun sample(source: () -> Pair<Long,Long>): AutoCloseable {
        if (!enabled) return AutoCloseable {}
        var previous: Pair<Long,Long>?=null
        var lastSampleNs=0L
        var nextMemoryMs=0L
        val task=worker.scheduleWithFixedDelay({
            if (enabled) runCatching {
                val begin=SystemClock.elapsedRealtimeNanos()
                val current=source()
                val record=base("resource_sample").put("submittedFrames",current.second).put("renderSession",current.first)
                    .put("javaHeapUsedBytes",Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())
                if (SystemClock.elapsedRealtime()>=nextMemoryMs) { requestMemory();nextMemoryMs=SystemClock.elapsedRealtime()+5000 }
                previous?.let { old ->
                    if (old.first==current.first && current.second>=old.second) {
                        val elapsed=record.getLong("elapsedNs")-lastSampleNs
                        if (elapsed>0) record.put("submittedFps",(current.second-old.second)*1e9/elapsed)
                    }
                }
                previous=current;lastSampleNs=record.getLong("elapsedNs")
                record.put("samplingCostNs",SystemClock.elapsedRealtimeNanos()-begin)
                write(record)
            }.onFailure { errors.incrementAndGet() }
        },0,1,TimeUnit.SECONDS)
        return AutoCloseable { task.cancel(false) }
    }
    private fun requestMemory() {
        if (!memoryInFlight.compareAndSet(false,true)) return
        memoryWorker.execute {
            val begin=SystemClock.elapsedRealtimeNanos()
            val cpu=android.os.Debug.threadCpuTimeNanos()
            try {
                val memory=CameraDiagnostics.memory(app)
                if (enabled) enqueue(base("memory_sample").put("memory",memory).put("samplingCostNs",SystemClock.elapsedRealtimeNanos()-begin)
                    .put("cpuCostNs",android.os.Debug.threadCpuTimeNanos()-cpu))
            } catch (_: Exception) { errors.incrementAndGet() }
            catch (_: OutOfMemoryError) { errors.incrementAndGet() }
            finally { memoryInFlight.set(false) }
        }
    }
    private fun base(type: String)=JSONObject().put("schemaVersion",2).put("type",type)
        .put("runId",runId).put("processId",android.os.Process.myPid())
        .put("wallMs",System.currentTimeMillis()).put("elapsedNs",SystemClock.elapsedRealtimeNanos())
        .put("droppedEvents",dropped.get()).put("writeErrors",errors.get())
    private fun enqueue(record: JSONObject) {
        if (pending.incrementAndGet()>64) { pending.decrementAndGet();dropped.incrementAndGet();return }
        worker.execute { try { write(record) } catch (_: Exception) { errors.incrementAndGet() } finally { pending.decrementAndGet() } }
    }
    private fun write(record: JSONObject)=synchronized(diskLock) {
        val current=File(files,"performance-0.jsonl")
        if (current.length()>=512*1024) {
            File(files,"performance-3.jsonl").delete()
            for (index in 2 downTo 0) File(files,"performance-$index.jsonl").takeIf { it.exists() }?.renameTo(File(files,"performance-${index+1}.jsonl"))
        }
        current.appendText(record.toString()+"\n")
    }
    /** Export runs off main; serialize with writes so rotation cannot race a ZIP entry. */
    fun export(output: OutputStream) {
        check(Thread.currentThread().name !in setOf("camera-metrics","camera-memory"))
        worker.submit {}.get(10,TimeUnit.SECONDS)
        memoryWorker.submit {}.get(10,TimeUnit.SECONDS)
        worker.submit {}.get(10,TimeUnit.SECONDS)
        synchronized(diskLock) {
        ZipOutputStream(output).use { zip ->
            for (file in files.listFiles().orEmpty().filter { it.name.matches(Regex("performance-[0-3]\\.jsonl")) || it.name=="camera-capabilities.json" }.sortedBy { it.name }) {
                zip.putNextEntry(ZipEntry(file.name));file.inputStream().use { it.copyTo(zip) };zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry("scope.json"))
            zip.write(JSONObject().put("deviceModel",android.os.Build.MODEL).put("sdk",android.os.Build.VERSION.SDK_INT)
                .put("frameRateMeaning","GPU submitted throughput, not screen presentation fps")
                .put("containsImages",false).put("containsApiConfiguration",false).toString().toByteArray());zip.closeEntry()
        }
        }
    }
    companion object {
        private fun backgroundThread(task: Runnable,name: String)=Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        },name).apply { isDaemon=true }
        private val identifiers=setOf("captureId","frameId","sessionId","status","stage","model","responseId","aspect","motionKind")
        private val allowed=identifiers+setOf("durationNs","cpuDurationNs","sequence","processingMs","inputTokens","outputTokens","width","height","zoomRatio","exposureIndex","success","bytes",
            "targetTimeNs","requestedTimeNs","requestedIso","previewTimeNs","previewIso",
            "stillExposureNs","stillIso")
        @Volatile private var instance: CameraMetrics?=null
        fun get(context: Context): CameraMetrics=instance ?: synchronized(this) { instance ?: CameraMetrics(context.applicationContext).also { instance=it } }
    }
}
