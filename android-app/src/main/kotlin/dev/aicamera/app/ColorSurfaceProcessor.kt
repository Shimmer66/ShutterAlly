package dev.aicamera.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.ProcessingException
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import dev.aicamera.core.PhotoColor
import dev.aicamera.core.PreviewHistogram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/** CameraX owns crop/rotation/mirror transforms; this processor changes only SDR color. */
class ColorSurfaceProcessor(private val failure: () -> Unit) : SurfaceProcessor {
    private val thread = HandlerThread("camera-color").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }
    val effect = object : CameraEffect(PREVIEW, executor, this, { reportFailure() }) {}
    @Volatile var recipe = PhotoColor()
    @Volatile var submittedFrames=0L; private set
    private var closing = false
    private var failed = false
    private var gl: ColorEgl? = null
    private var program: ColorGlProgram? = null
    @Volatile var histogramConsumer: ((PreviewHistogram?) -> Unit)? = null
        set(value) {
            val wasDisabled=field==null
            field=value
            if(wasDisabled && value!=null) handler.post { retrySamplingAfterMs=0; lastHistogramMs=0 }
        }
    private var analysisSurface: EGLSurface? = null
    private var analysisBuffer: ByteBuffer? = null
    private val motionTransform = FloatArray(16)
    private var sampledRecipe: PhotoColor? = null
    private var lastHistogramMs=0L
    @Volatile internal var motionSampler: LumaMotionSampler? = null
    private var lastMotionSampleMs = 0L
    private var retrySamplingAfterMs = 0L
    private data class Input(val id: Int, val texture: SurfaceTexture, val surface: Surface)
    private val inputs = mutableSetOf<Input>()
    private val outputs = mutableMapOf<SurfaceOutput, EGLSurface>()
    private val original = FloatArray(16)
    private val transformed = FloatArray(16)

    private fun initialize(): ColorEgl {
        if (gl == null) { gl = ColorEgl(); program = ColorGlProgram(true) }
        return checkNotNull(gl)
    }
    override fun onInputSurface(request: SurfaceRequest) {
        if (closing) { request.willNotProvideSurface(); return }
        try {
            val egl = initialize(); egl.current(egl.scratch)
            val names = IntArray(1); GLES20.glGenTextures(1, names, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, names[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val texture = SurfaceTexture(names[0]).apply { setDefaultBufferSize(request.resolution.width, request.resolution.height) }
            val input = Input(names[0], texture, Surface(texture)); inputs += input
            texture.setOnFrameAvailableListener({ render(input) }, handler)
            request.provideSurface(input.surface, executor) {
                texture.setOnFrameAvailableListener(null)
                input.surface.release(); texture.release()
                gl?.let { current -> current.current(current.scratch); GLES20.glDeleteTextures(1, intArrayOf(input.id), 0) }
                inputs -= input; finishIfClosed()
            }
        } catch (error: Exception) {
            request.willNotProvideSurface(); throw ProcessingException().apply { initCause(error) }
        }
    }
    override fun onOutputSurface(output: SurfaceOutput) {
        if (closing) { output.close(); return }
        try {
            val egl = initialize()
            val surface = output.getSurface(executor) {
                outputs.remove(output)?.let(egl::destroy); output.close(); finishIfClosed()
            }
            outputs[output] = egl.window(surface)
        } catch (error: Exception) { output.close(); throw ProcessingException().apply { initCause(error) } }
    }
    private fun render(input: Input) {
        if (closing || failed || input !in inputs) return
        try {
            val egl = initialize(); egl.current(egl.scratch)
            input.texture.updateTexImage(); input.texture.getTransformMatrix(original)
            val frameRecipe = recipe
            for ((output, surface) in outputs) {
                egl.current(surface)
                output.updateTransformMatrix(transformed, original)
                program!!.draw(input.id, transformed, frameRecipe, output.size.width, output.size.height)
                check(EGL14.eglSwapBuffers(egl.display, surface))
            }
            if (outputs.isNotEmpty()) {
                submittedFrames++
                samplePreview(egl, input.id, frameRecipe)
            }
        } catch (_: Exception) { reportFailure() }
    }
    private fun samplePreview(egl: ColorEgl, texture: Int, frameRecipe: PhotoColor) {
        val consumer = histogramConsumer
        val sampler = motionSampler
        if (consumer == null && sampler == null) return
        val now = android.os.SystemClock.elapsedRealtime()
        val needMotion = sampler != null && now - lastMotionSampleMs >= 200
        val needHistogram = consumer != null && now - lastHistogramMs >= 1000
        if ((!needMotion && !needHistogram) || now < retrySamplingAfterMs) return

        val edge = if (needHistogram) HISTOGRAM_SIZE else LumaMotionSampler.GRID_SIZE
        try {
            val surface = analysisSurface ?: egl.pbuffer(HISTOGRAM_SIZE, HISTOGRAM_SIZE).also { analysisSurface = it }
            val bytes = edge * edge * 4
            val pixels = analysisBuffer?.takeIf { it.capacity() >= bytes }
                ?: ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).also { analysisBuffer = it }
            egl.current(surface)
            val matrix = if (needHistogram) transformed else {
                // Align the 16 pixel centers with samples 2, 6, ... in the 64 pixel histogram.
                // Otherwise alternating readback sizes can mimic movement at a sharp edge.
                val shift = 0.5f / HISTOGRAM_SIZE
                Matrix.translateM(motionTransform, 0, transformed, 0, shift, shift, 0f)
                motionTransform
            }
            program!!.draw(texture, matrix, frameRecipe, edge, edge)
            pixels.clear()
            GLES20.glReadPixels(0, 0, edge, edge, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
            if (needMotion && sampler != null) {
                if (sampledRecipe != frameRecipe) sampler.reset()
                sampledRecipe = frameRecipe
                lastMotionSampleMs = now
                sampler.sample(pixels, edge, now)
            }
            if (needHistogram) {
                lastHistogramMs = now
                pixels.rewind()
                consumer?.invoke(PreviewHistogram.fromRgba(pixels, edge * edge))
            }
        } catch (_: Exception) {
            retrySamplingAfterMs = now + 3000
            if (needHistogram) consumer?.invoke(null)
        }
    }

    private companion object {
        const val HISTOGRAM_SIZE = 64
    }

    private fun reportFailure() { if (!failed && !closing) { failed=true; failure() } }
    fun close() { handler.post {
        closing = true
        for (input in inputs) input.texture.setOnFrameAvailableListener(null)
        for ((output, surface) in outputs) { gl?.destroy(surface); output.close() }
        outputs.clear(); finishIfClosed()
    } }
    private fun finishIfClosed() {
        if (!closing || inputs.isNotEmpty() || outputs.isNotEmpty()) return
        gl?.let { egl -> analysisSurface?.let(egl::destroy);egl.current(egl.scratch);program?.close();egl.close() }
        analysisSurface=null;analysisBuffer=null;histogramConsumer=null;motionSampler=null
        program = null; gl = null; thread.quitSafely()
    }
}
