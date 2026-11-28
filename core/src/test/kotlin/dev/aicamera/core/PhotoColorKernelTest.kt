package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PhotoColorKernelTest {
    @Test fun neutralPreservesEveryChannelAndAlphaExactly() {
        val pixels = IntArray(65536) { it * 997 }
        val before = pixels.copyOf(); PhotoColorKernel(PhotoColor()).apply(pixels)
        assertArrayEquals(before, pixels)
    }
    @Test fun warmTintAndSaturationAffectTheirIntendedChannels() {
        val warm = intArrayOf(0xff808080.toInt()); PhotoColorKernel(PhotoColor(temperature = 1.0)).apply(warm)
        assertTrue((warm[0] shr 16 and 255) > (warm[0] and 255))
        val gray = intArrayOf(0x7fa04020); PhotoColorKernel(PhotoColor(saturation = 0.0)).apply(gray)
        assertEquals(gray[0] shr 16 and 255, gray[0] shr 8 and 255)
        assertEquals(gray[0] shr 8 and 255, gray[0] and 255)
        assertEquals(0x7f, gray[0] ushr 24)
    }
    @Test fun tonalControlsSeparateShadowsAndHighlights() {
        val base = intArrayOf(0xff202020.toInt(), 0xffdfdfdf.toInt())
        val shadows = base.copyOf(); PhotoColorKernel(PhotoColor(shadows = 1.0)).apply(shadows)
        val highlights = base.copyOf(); PhotoColorKernel(PhotoColor(highlights = -1.0)).apply(highlights)
        assertTrue((shadows[0] and 255) - 32 > (shadows[1] and 255) - 223)
        assertTrue(223 - (highlights[1] and 255) > 32 - (highlights[0] and 255))
    }
    @Test fun bufferBoundsAndUntouchedRegionsAreRespected() {
        val pixels = intArrayOf(1, 0xff808080.toInt(), 3)
        val kernel = PhotoColorKernel(PhotoColor(temperature = 1.0))
        kernel.apply(pixels, 1, 1)
        assertEquals(1, pixels[0]); assertEquals(3, pixels[2]); assertNotEquals(0xff808080.toInt(), pixels[1])
        assertThrows(IllegalArgumentException::class.java) { kernel.apply(pixels, 1, Int.MAX_VALUE) }
    }
    @Test fun editGeometryAndRecipeVersionAreValidated() {
        assertThrows(IllegalArgumentException::class.java) { PhotoCrop(left = .8, right = .7) }
        assertThrows(IllegalArgumentException::class.java) { PhotoCrop(left = Double.NaN) }
        assertThrows(IllegalArgumentException::class.java) { PhotoEdit(quarterTurns = 4) }
        assertThrows(IllegalArgumentException::class.java) { PhotoEdit(kernelVersion = 2) }
    }
    @Test fun decimalCropBoundaryDoesNotFailBecauseOfFloatingPointSubtraction() {
        assertDoesNotThrow { PhotoCrop(left=.68,right=.69) }
        assertThrows(IllegalArgumentException::class.java) { PhotoCrop(left=.68,right=.689) }
    }
}
