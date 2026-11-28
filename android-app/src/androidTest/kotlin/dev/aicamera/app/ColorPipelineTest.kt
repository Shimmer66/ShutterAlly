package dev.aicamera.app

import android.graphics.Bitmap
import android.graphics.Color
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ColorPipelineTest {
    @Test fun textOnlyEditSurvivesCropRotationAndIsWrittenToTheJpeg() {
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val source = File.createTempFile("text-source", ".jpg", directory)
        val output = File.createTempFile("text-export", ".jpg", directory)
        val dark = Bitmap.createBitmap(180, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        try {
            source.outputStream().use { check(dark.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
            val edit = PhotoEdit(crop = PhotoCrop(0.0, 0.0, .9, 1.0), quarterTurns = 1,
                texts = listOf(PhotoText("TEST", .5, .5, 3.0)))
            PhotoImagePipeline.write(source, output, edit)
            val result = PhotoImagePipeline.decode(output)
            try {
                val pixels = IntArray(result.width * result.height)
                result.getPixels(pixels, 0, result.width, 0, 0, result.width, result.height)
                assertTrue("White caption should appear on the black photo", pixels.count { Color.red(it) > 160 } > 30)
            } finally { result.recycle() }
        } finally { dark.recycle(); source.delete(); output.delete() }
    }

    @Test fun previewShaderMatchesSavedImageMathAcrossRecipesAndColors() {
        val colors = IntArray(256) { i -> Color.rgb(i, (i * 37) % 256, (i * 91) % 256) }
        val source = Bitmap.createBitmap(colors, 16, 16, Bitmap.Config.ARGB_8888)
        val egl = ColorEgl(); val target = egl.pbuffer(16, 16); egl.current(target)
        val program = ColorGlProgram(false)
        val texture = IntArray(1); GLES20.glGenTextures(1, texture, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, source, 0)
        val identity = FloatArray(16); Matrix.setIdentityM(identity, 0)
        val recipes = listOf(PhotoColor(), PhotoColor(temperature = 1.0), PhotoColor(tint = -1.0),
            PhotoColor(contrast = 1.5), PhotoColor(saturation = 0.0), PhotoColor(highlights = -1.0, shadows = 1.0),
            PhotoColor(-.3, .7, .8, 1.7, .6, -.6), PhotoColor())
        try {
            for (recipe in recipes) {
                val expected = colors.copyOf(); PhotoColorKernel(recipe).apply(expected)
                program.draw(texture[0], identity, recipe, 16, 16)
                val data = ByteBuffer.allocateDirect(16 * 16 * 4).order(ByteOrder.nativeOrder())
                GLES20.glReadPixels(0, 0, 16, 16, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, data)
                assertEquals(GLES20.GL_NO_ERROR, GLES20.glGetError())
                for (i in expected.indices) for (channel in 0..2) {
                    val rendered = data.get(i * 4 + channel).toInt() and 255
                    val reference = expected[i] shr ((2-channel)*8) and 255
                    assertTrue("GPU/CPU mismatch: $recipe pixel $i channel $channel ($rendered/$reference)", abs(rendered-reference) <= 2)
                }
            }
        } finally {
            GLES20.glDeleteTextures(1, texture, 0); program.close(); egl.destroy(target); egl.close(); source.recycle()
        }
    }

    @Test fun allExifOrientationsAreNormalizedOnceAndEditedJpegHasNormalOrientation() {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "orientation-test").apply { mkdirs() }
        val source = File(directory, "source.jpg"); val output = File(directory, "styled.jpg")
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW)
        val bitmap = Bitmap.createBitmap(80, 60, Bitmap.Config.ARGB_8888)
        for (y in 0 until 60) for (x in 0 until 80) bitmap.setPixel(x, y, colors[(if (y >= 30) 2 else 0) + if (x >= 40) 1 else 0])
        source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }; bitmap.recycle()
        val mappings = listOf(intArrayOf(0,1,2,3), intArrayOf(1,0,3,2), intArrayOf(3,2,1,0), intArrayOf(2,3,0,1),
            intArrayOf(0,2,1,3), intArrayOf(2,0,3,1), intArrayOf(3,1,2,0), intArrayOf(1,3,0,2))
        try {
            for (orientation in 1..8) {
                ExifInterface(source).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString()); saveAttributes() }
                val decoded = PhotoImagePipeline.decode(source)
                try {
                    assertEquals(if (orientation >= 5) 60 else 80, decoded.width)
                    assertEquals(if (orientation >= 5) 80 else 60, decoded.height)
                    val points = arrayOf(5 to 5, decoded.width-6 to 5, 5 to decoded.height-6, decoded.width-6 to decoded.height-6)
                    for (i in points.indices) {
                        val actual = decoded.getPixel(points[i].first, points[i].second)
                        val expected = colors[mappings[orientation-1][i]]
                        for (shift in listOf(16,8,0)) assertTrue(abs((actual shr shift and 255) - (expected shr shift and 255)) < 8)
                    }
                    PhotoImagePipeline.write(source, output, PhotoEdit(color = PhotoColor(saturation = .9)))
                    assertEquals(ExifInterface.ORIENTATION_NORMAL, ExifInterface(output).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
                    PhotoImagePipeline.decode(output).let { result ->
                        assertEquals(decoded.width, result.width); assertEquals(decoded.height, result.height); result.recycle()
                    }
                } finally { decoded.recycle() }
            }
            PhotoImagePipeline.write(source, output, PhotoEdit(crop = PhotoCrop(0.0, 0.0, .5, 1.0), quarterTurns = 1,
                color = PhotoColor(temperature = .2)))
            PhotoImagePipeline.decode(output).let { assertEquals(80, it.width); assertEquals(30, it.height); it.recycle() }
        } finally { directory.deleteRecursively() }
    }
}
