package dev.aicamera.app

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import dev.aicamera.core.*
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** All public operations run on main. At most one Bitmap/compression/network task; no frame queue. */
class GuidanceSession internal constructor(private val snapshot: () -> Snapshot?, private val listener: Listener,
    private val analyzer: () -> PhotoAnalyzer = { CloudPhotoClient() }) {
    internal var trace: (String,Map<String,Any?>) -> Unit={ _,_ -> }
    data class Snapshot(val bitmap: Bitmap, val sourceNs: Long, val capabilities: PhotoCapabilities,
        val camera: PhotoCameraState, val intent: PhotoIntent, val locks: Set<PhotoControl>,
        val imageCoordinates: PhotoImageCoordinates = PhotoImageCoordinates())
    interface Listener {
        fun state(label: Int)
        fun advice(reply: PhotoAdviceEnvelope)
    }
    private val handler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var config: UserPhotoApi? = null
    private var context = PhotoContext(UUID.randomUUID().toString())
    private val fence = PhotoReplyFence(context)
    @Volatile private var active = false
    @Volatile private var closed = false
    private var suspended = false
    private var singleRequest = false
    private val inFlight = AtomicBoolean(false)
    @Volatile private var client: PhotoAnalyzer? = null
    @Volatile private var generation = 0L
    internal val requestRevision: Long get() = generation
    private var lastSentMs = 0L
    private var previous: Pair<PhotoAdvice, ByteArray>? = null
    private var previousTime = 0L
    @Volatile private var review=PhotoReviewPolicy()
    private var forceNext = true
    private data class SceneEvidence(val source: PhotoAnalysisInput, val width: Int, val height: Int, val signature: IntArray)
    private var evidence: SceneEvidence? = null

    private val tick = object : Runnable {
        override fun run() {
            if (closed || !active) return
            sample()
            handler.postDelayed(this, 800)
        }
    }
    fun configure(value: UserPhotoApi?) {
        config = value
        stop()
        listener.state(if (value == null) R.string.ai_unconfigured else R.string.ai_off)
    }
    fun enabled() = active
    fun continuous() = active && !singleRequest
    fun ready() = config != null
    fun start() = start(false)
    fun requestOnce() = start(true)
    private fun start(once: Boolean) {
        if (closed || config == null) return
        evidence = null
        singleRequest=once
        active = true; forceNext = true; fence.start()
        listener.state(R.string.ai_waiting)
        handler.removeCallbacks(tick); handler.post(tick)
    }
    fun stop() {
        evidence = null
        active = false; generation++; fence.stop(); client?.cancel()
        handler.removeCallbacks(tick); previous = null; review=PhotoReviewPolicy()
    }
    fun suspend(value: Boolean, preservePrevious: Boolean = false) {
        suspended = value
        if (value) invalidate(controls = true, preservePrevious = preservePrevious)
        else forceNext = true
    }
    fun invalidate(camera: Boolean = false, controls: Boolean = false, intent: Boolean = false, preservePrevious: Boolean = false) {
        evidence = null
        context = context.copy(cameraRevision = context.cameraRevision + if (camera) 1 else 0,
            controlRevision = context.controlRevision + if (controls) 1 else 0,
            intentRevision = context.intentRevision + if (intent) 1 else 0)
        generation++; fence.revise(context); client?.cancel()
        if (!preservePrevious) previous = null
        review=PhotoReviewPolicy(); forceNext = true
    }
    fun refresh() {
        invalidate(intent = true, preservePrevious = true)
        listener.state(R.string.ai_waiting)
    }
    private fun sample() {
        val api = config ?: return
        if (!active || suspended || inFlight.get() || SystemClock.elapsedRealtime() - lastSentMs < 2000) return
        val startedNs=SystemClock.elapsedRealtimeNanos()
        val frame=try { snapshot() ?: return }
        catch (_: OutOfMemoryError) { stop(); listener.state(R.string.ai_memory_error); return }
        catch (_: Exception) { stop(); listener.state(R.string.ai_frame_error); return }
        trace("frame_copy",mapOf("durationNs" to SystemClock.elapsedRealtimeNanos()-startedNs))
        val ctx = context; val epoch = generation; val sequence = fence.next()
        val input = PhotoAnalysisInput(ctx, sequence, UUID.randomUUID().toString(), frame.sourceNs,
            1, 1, frame.capabilities, frame.camera, frame.intent, frame.locks,
            imageCoordinates = frame.imageCoordinates)
        inFlight.set(true)
        val once = singleRequest
        val force = forceNext
        val policy=review
        val prior = previous.takeIf { SystemClock.elapsedRealtime() - previousTime < 30_000 }
        val edge=if (prior?.first?.needsDetail==true) 2048 else 1280
        val sourceEdge=maxOf(frame.bitmap.width,frame.bitmap.height)
        worker.execute {
            var scaled: Bitmap? = null
            try {
                if (!active || closed || generation != epoch) throw CancellationException()
                // One-shot analysis uses the frame the photographer selected. Continuous guidance
                // checks a small signature before preparing an image for upload.
                val mark = signature(frame.bitmap)
                if (!once && policy.decide(mark, SystemClock.elapsedRealtime(), force) != PhotoReviewPolicy.Decision.SUBMIT)
                    return@execute
                val size = if (sourceEdge > edge) {
                    val factor = edge.toDouble() / sourceEdge
                    (frame.bitmap.width * factor).toInt().coerceAtLeast(1) to (frame.bitmap.height * factor).toInt().coerceAtLeast(1)
                } else frame.bitmap.width to frame.bitmap.height
                scaled = Bitmap.createScaledBitmap(frame.bitmap, size.first, size.second, true)
                if (!active || closed || generation!=epoch) throw CancellationException()
                fun encode(bitmap: Bitmap,quality: Int)=ByteArrayOutputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG,quality,it));it.toByteArray()
                }
                var bytes=encode(scaled,82)
                if (bytes.size>1024*1024) bytes=encode(scaled,60)
                if (bytes.size>1024*1024) throw CloudPhotoFailure(R.string.ai_image_too_large)
                val actual = input.copy(width = size.first, height = size.second)
                val requestClient = analyzer()
                client = requestClient
                if (!active || closed || generation != epoch || fence.current() != ctx) throw CancellationException()
                handler.post {
                    if (active && !closed && generation == epoch && fence.current() == ctx) {
                        lastSentMs = SystemClock.elapsedRealtime(); forceNext=false; if (!once) policy.submitted(mark)
                        listener.state(R.string.ai_analyzing)
                    } else requestClient.cancel()
                }
                trace("cloud_request",mapOf("frameId" to actual.frameId,"sessionId" to actual.context.sessionId,"sequence" to actual.sequence,
                    "width" to actual.width,"height" to actual.height,"bytes" to bytes.size,"durationNs" to SystemClock.elapsedRealtimeNanos()-startedNs))
                val result = requestClient.analyze(api, actual, bytes, prior)
                val safeAdvice = result.advice.withoutUncertainActions()
                val reply = if (safeAdvice === result.advice) result else result.copy(advice = safeAdvice)
                val reference = if (safeAdvice.assessment != PhotoAssessment.CANNOT_JUDGE)
                    SceneEvidence(actual, frame.bitmap.width, frame.bitmap.height, mark) else null
                handler.post {
                    if (!closed && generation == epoch && fence.accept(reply, SystemClock.elapsedRealtimeNanos())) {
                        evidence = reference
                        previous = reply.advice to bytes; previousTime = SystemClock.elapsedRealtime()
                        policy.replied(reply.advice,previousTime)
                        // One immediate higher-detail follow-up, without inventing pixels by upscaling.
                        if (reply.advice.needsDetail && edge==1280 && sourceEdge>1280) forceNext=true
                        trace("cloud_reply",mapOf("frameId" to reply.frameId,"sequence" to reply.sequence,"model" to reply.model,
                            "responseId" to reply.providerResponseId,"processingMs" to reply.processingMs,"inputTokens" to reply.inputTokens,
                            "outputTokens" to reply.outputTokens,"durationNs" to SystemClock.elapsedRealtimeNanos()-reply.sourceNs))
                        if (singleRequest) { active=false;singleRequest=false;fence.stop();handler.removeCallbacks(tick) }
                        listener.advice(reply)
                    } else if (active && !closed && generation == epoch) {
                        trace("cloud_discard",mapOf("frameId" to reply.frameId,"status" to "expired"))
                        stop(); listener.state(R.string.ai_expired)
                    }
                }
            } catch (_: CancellationException) {
                // Cancellation is expected when controls, lifecycle, or API configuration changes.
            } catch (_: OutOfMemoryError) {
                handler.post { if (!closed && active && generation==epoch) { stop(); listener.state(R.string.ai_memory_error) } }
            } catch (failure: Exception) {
                handler.post {
                    if (!closed && active && generation == epoch && fence.current() == ctx) {
                        trace("cloud_error",mapOf("status" to ((failure as? CloudPhotoFailure)?.label ?: R.string.ai_network_error)))
                        stop() // Explicit retry after an error; do not spend the user's quota in a retry loop.
                        listener.state((failure as? CloudPhotoFailure)?.label ?: R.string.ai_network_error)
                    }
                }
            } finally {
                if (scaled !== frame.bitmap) scaled?.recycle()
                frame.bitmap.recycle()
                // Release after already-posted reply/error callbacks commit on main; a queued tick
                // must not issue a newer sequence before the previous response is consumed.
                handler.post { inFlight.set(false) }
            }
        }
    }
    /** Called immediately before a cloud-originated write. Uses the same displayed viewport as upload;
     * only this local check reads a second frame, without compression or another provider request. */
    fun sceneStillMatches(reply: PhotoAdviceEnvelope, expiresAtNs: Long): Boolean {
        fun reject(reason: String): Boolean {
            trace("cloud_discard", mapOf("frameId" to reply.frameId, "status" to reason))
            return false
        }
        val reference = evidence ?: return reject("no_evidence")
        val source = reference.source
        if (SystemClock.elapsedRealtimeNanos() >= expiresAtNs) return reject("expired")
        if (closed || suspended || reply.advice.assessment == PhotoAssessment.CANNOT_JUDGE) return reject("ineligible")
        if (context != source.context || reply.context != source.context || reply.sequence != source.sequence ||
            reply.frameId != source.frameId || reply.sourceNs != source.sourceNs) return reject("superseded")
        return try {
            val live = snapshot() ?: return reject("preview_unavailable")
            try {
                when {
                    live.sourceNs < source.sourceNs -> reject("old_preview")
                    live.camera != source.current -> reject("settings_changed")
                    live.imageCoordinates != source.imageCoordinates || live.bitmap.width != reference.width ||
                        live.bitmap.height != reference.height -> reject("viewport_changed")
                    !PhotoReviewPolicy.sameSceneForAdjustment(reference.signature, signature(live.bitmap)) -> reject("scene_changed")
                    SystemClock.elapsedRealtimeNanos() >= expiresAtNs -> reject("expired")
                    else -> true
                }
            } finally {
                live.bitmap.recycle()
            }
        } catch (_: Exception) {
            reject("preview_unavailable")
        } catch (_: OutOfMemoryError) {
            reject("preview_unavailable")
        }
    }

    private fun signature(bitmap: Bitmap): IntArray {
        // Small color grid for motion/difference scheduling; it never identifies a face or expression.
        val edge = PhotoReviewPolicy.SIGNATURE_EDGE
        val small=Bitmap.createScaledBitmap(bitmap,edge,edge,true)
        return try { IntArray(edge * edge).also { small.getPixels(it,0,edge,0,0,edge,edge) } }
        finally { if (small !== bitmap) small.recycle() }
    }
    fun close() { closed = true; stop(); worker.shutdown() }
}
