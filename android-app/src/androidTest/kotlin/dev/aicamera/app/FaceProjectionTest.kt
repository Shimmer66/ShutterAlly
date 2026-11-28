package dev.aicamera.app

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FaceProjectionTest {
    private val sensor = Rect(0, 0, 400, 300)

    @Test fun legacyCropMapsTheZoomedQuadrantBeforePortraitRotationAndMirroring() {
        val crop = Rect(100, 75, 300, 225)
        val face = Rect(125, 90, 175, 120)
        val portrait = Matrix().apply { setValues(floatArrayOf(0f, -1f, 300f, 1f, 0f, 0f, 0f, 0f, 1f)) }
        assertEquals(RectF(210f, 50f, 270f, 150f), projectFace(face, sensor, crop, portrait, 300, 400))
        val mirrored = Matrix(portrait).apply { postScale(-1f, 1f, 150f, 200f) }
        assertEquals(RectF(30f, 50f, 90f, 150f), projectFace(face, sensor, crop, mirrored, 300, 400))
    }

    @Test fun fullArrayPostZoomIsNotZoomedTwiceAndOffscreenFacesAreExcluded() {
        val portraitCrop = Matrix().apply { setTranslate(-100f, 0f) }
        assertNull(projectFace(Rect(10, 20, 40, 60), sensor, sensor, portraitCrop, 200, 300))
        assertEquals(RectF(0f, 20f, 30f, 60f),
            projectFace(Rect(90, 20, 130, 60), sensor, sensor, portraitCrop, 200, 300))
    }
}
