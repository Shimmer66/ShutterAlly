package dev.aicamera.app

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import dev.aicamera.core.PhotoColor
import dev.aicamera.core.PhotoColorKernel
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** All methods are confined to the owning GL thread. No per-frame bitmap or readback. */
internal class ColorEgl {
    val display: EGLDisplay = DisplayOwner.acquire()
    val config: EGLConfig
    val context: EGLContext
    val scratch: EGLSurface
    init {
        var createdContext=EGL14.EGL_NO_CONTEXT
        var createdScratch=EGL14.EGL_NO_SURFACE
        try {
            val options = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            check(EGL14.eglChooseConfig(display, intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE), 0, options, 0, 1, count, 0) && count[0] > 0)
            config = checkNotNull(options[0])
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            createdContext=context
            check(context != EGL14.EGL_NO_CONTEXT)
            scratch = pbuffer(1, 1); createdScratch=scratch; current(scratch)
        } catch (failure: Throwable) {
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT)
            if (createdScratch!=EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,createdScratch)
            if (createdContext!=EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display,createdContext)
            DisplayOwner.release(); throw failure
        }
    }
    fun pbuffer(width: Int, height: Int): EGLSurface = EGL14.eglCreatePbufferSurface(display, config,
        intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE), 0).also { check(it != EGL14.EGL_NO_SURFACE) }
    fun window(surface: android.view.Surface): EGLSurface = EGL14.eglCreateWindowSurface(display, config, surface,
        intArrayOf(EGL14.EGL_NONE), 0).also { check(it != EGL14.EGL_NO_SURFACE) }
    fun current(surface: EGLSurface) { check(EGL14.eglMakeCurrent(display, surface, surface, context)) }
    fun destroy(surface: EGLSurface) { current(scratch); EGL14.eglDestroySurface(display, surface) }
    fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, scratch); EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        DisplayOwner.release()
    }
    private object DisplayOwner {
        private var display=EGL14.EGL_NO_DISPLAY
        private var owners=0
        @Synchronized fun acquire(): EGLDisplay {
            if (owners==0) {
                display=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
                check(display!=EGL14.EGL_NO_DISPLAY && EGL14.eglInitialize(display,IntArray(2),0,IntArray(2),0))
            }
            owners++; return display
        }
        @Synchronized fun release() {
            check(owners>0)
            owners--
            if (owners==0) { EGL14.eglTerminate(display); display=EGL14.EGL_NO_DISPLAY }
        }
    }
}

internal class ColorGlProgram(external: Boolean) {
    private val target = if (external) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D
    private val vertices = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0)
    }
    private fun shader(type: Int, source: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, source); GLES20.glCompileShader(id)
        val result = IntArray(1); GLES20.glGetShaderiv(id, GLES20.GL_COMPILE_STATUS, result, 0)
        if (result[0] == 0) { GLES20.glDeleteShader(id); error("Color shader compilation failed") }
        return id
    }
    private val program: Int
    private val position: Int
    private val transform: Int
    private val offset: Int
    private val tone: Int
    private val neutral: Int
    private var lastRecipe: PhotoColor? = null
    init {
        val vertex = shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec2 aPosition; uniform mat4 uTransform; varying vec2 vTexture;
            void main() { gl_Position=vec4(aPosition,0.0,1.0); vTexture=(uTransform*vec4((aPosition+1.0)*0.5,0.0,1.0)).xy; }
        """)
        val fragment = shader(GLES20.GL_FRAGMENT_SHADER,
            (if (external) "#extension GL_OES_EGL_image_external : require\n" else "") +
                "precision highp float; varying vec2 vTexture; uniform " + (if (external) "samplerExternalOES" else "sampler2D") + " uTexture;\n" +
                PhotoColorKernel.glsl + "\nuniform bool uNeutral;\nvoid main(){ vec4 c=texture2D(uTexture,vTexture); gl_FragColor=uNeutral ? c : vec4(grade(c.rgb),c.a); }")
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex); GLES20.glAttachShader(program, fragment); GLES20.glLinkProgram(program)
        GLES20.glDeleteShader(vertex); GLES20.glDeleteShader(fragment)
        val result = IntArray(1); GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, result, 0)
        check(result[0] != 0)
        position = GLES20.glGetAttribLocation(program, "aPosition"); transform = GLES20.glGetUniformLocation(program, "uTransform")
        offset = GLES20.glGetUniformLocation(program, "uOffset"); tone = GLES20.glGetUniformLocation(program, "uTone")
        neutral = GLES20.glGetUniformLocation(program, "uNeutral")
    }
    fun draw(texture: Int, matrix: FloatArray, recipe: PhotoColor, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height); GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(target, texture)
        GLES20.glUniformMatrix4fv(transform, 1, false, matrix, 0)
        if (recipe != lastRecipe) {
            val bypass = recipe.neutral
            GLES20.glUniform1i(neutral, if (bypass) 1 else 0)
            if (!bypass) {
                GLES20.glUniform3f(offset, (.08 * recipe.temperature - .04 * recipe.tint).toFloat(), (.06 * recipe.tint).toFloat(),
                    (-.08 * recipe.temperature - .04 * recipe.tint).toFloat())
                GLES20.glUniform4f(tone, recipe.contrast.toFloat(), recipe.saturation.toFloat(), recipe.highlights.toFloat(), recipe.shadows.toFloat())
            }
            lastRecipe = recipe
        }
        vertices.position(0); GLES20.glEnableVertexAttribArray(position)
        GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(position)
    }
    fun close() { GLES20.glDeleteProgram(program) }
}
