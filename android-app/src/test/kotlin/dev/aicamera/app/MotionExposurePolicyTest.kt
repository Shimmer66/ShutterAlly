package dev.aicamera.app

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class MotionExposurePolicyTest {
    private val times = 100_000L..200_000_000L
    private val sensitivities = 50..6400

    @Test fun aBrightPortraitStartsCloserWhileUnknownOrDimUsesTheMainView() {
        assertEquals(2f, MotionExposurePolicy.portraitStartZoom(8_000_000, 120))
        assertEquals(1f, MotionExposurePolicy.portraitStartZoom(33_000_000, 640))
        assertEquals(1f, MotionExposurePolicy.portraitStartZoom(null, null))
    }

    @Test fun movingSubjectUsesAShorterShutterThanShakeAndStationarySubjectsStayAutomatic() {
        assertEquals(6_250_000L, MotionExposurePolicy.movement(true, false).targetNs)
        assertEquals(10_000_000L, MotionExposurePolicy.movement(false, true).targetNs)
        assertEquals(MotionRisk.CAMERA_SHAKE, MotionExposurePolicy.movement(true, true))
        assertNull(MotionExposurePolicy.movement(false, false).targetNs)
    }

    @Test fun confirmsOnlyCloseExposureAndIsoReadbacks() {
        val request = MotionExposure(6_250_000L, 400)
        assertTrue(request.matches(6_100_000L, 395))
        assertFalse(request.matches(30_000_000L, 100))
        assertFalse(request.matches(null, 400))
    }

    @Test fun shorterExposureKeepsTheMeasuredBrightnessAndRespectsSensorAndNoiseLimits() {
        assertEquals(MotionExposure(6_250_000, 800),
            MotionExposurePolicy.exposure(6_250_000, 25_000_000, 200, times, sensitivities))
        assertEquals(MotionExposure(12_500_000, 800),
            MotionExposurePolicy.exposure(6_250_000, 25_000_000, 400, times, 50..800))
        assertEquals(MotionExposure(12_500_000, 1600),
            MotionExposurePolicy.exposure(6_250_000, 25_000_000, 800, times, sensitivities))
        assertNull(MotionExposurePolicy.exposure(6_250_000, 5_000_000, 100, times, sensitivities))
        assertNull(MotionExposurePolicy.exposure(6_250_000, 25_000_000, 1600, times, sensitivities))
    }

    private fun rgba(edge: Int, value: (Int, Int) -> Int): ByteBuffer {
        val buffer = ByteBuffer.allocate(edge * edge * 4)
        for (y in 0 until edge) for (x in 0 until edge) {
            val light = value(x, y).toByte()
            buffer.put(light).put(light).put(light).put(255.toByte())
        }
        return buffer
    }

    @Test fun meterIgnoresUniformLightingChangesAndStaleFramesButSeesLocalMotion() {
        val meter = LumaMotionSampler()
        meter.sample(rgba(64) { _, _ -> 60 }, 64, 1000)
        meter.sample(rgba(64) { _, _ -> 110 }, 64, 1200)
        assertFalse(meter.subjectMoving(1200))
        meter.sample(rgba(64) { x, y -> if (x in 16..31 && y in 32..47) 180 else 110 }, 64, 1400)
        assertTrue(meter.subjectMoving(1450))
        assertFalse(meter.subjectMoving(1900))
        meter.sample(rgba(64) { _, _ -> 20 }, 64, 2200)
        assertFalse(meter.subjectMoving(2200))
    }

    @Test fun globalExposureGainWithClippedHighlightsDoesNotMaskALaterMovingPatch() {
        val meter = LumaMotionSampler()
        fun base(x: Int, y: Int) = if (x in 4..7 && y in 4..7) 165 + (x + 3*y) % 40 else 24 + (x + 2*y) % 18
        fun brighter(x: Int, y: Int) = (base(x, y) * 3 / 2 + 10).coerceAtMost(255)
        meter.sample(rgba(16, ::base), 16, 1000)
        meter.sample(rgba(16, ::brighter), 16, 1200)
        assertFalse(meter.subjectMoving(1200))
        meter.sample(rgba(16) { x, y -> if (x in 8..11 && y in 4..7) 170 else brighter(x, y) }, 16, 1400)
        assertTrue(meter.subjectMoving(1400))
    }

    @Test fun isolatedHotPixelDoesNotShortenTheShutter() {
        val meter = LumaMotionSampler()
        meter.sample(rgba(16) { _, _ -> 5 }, 16, 1000)
        meter.sample(rgba(16) { x, y -> if (x == 9 && y == 7) 255 else 5 }, 16, 1200)
        assertFalse(meter.subjectMoving(1200))
    }

    @Test fun histogramAndMotionSamplesShareTheGridAndColorChangesDiscardPreviousEvidence() {
        val meter = LumaMotionSampler()
        fun texture(x: Int, y: Int) = (x * 47 + y * 193) % 256
        meter.sample(rgba(16) { x, y -> texture(x * 4 + 2, y * 4 + 2) }, 16, 1000)
        meter.sample(rgba(64, ::texture), 64, 1200)
        assertFalse(meter.subjectMoving(1200))
        meter.sample(rgba(16) { x, y -> if (x in 4..7 && y in 4..7) 0 else texture(x * 4 + 2, y * 4 + 2) }, 16, 1400)
        assertTrue(meter.subjectMoving(1400))
        meter.reset()
        meter.sample(rgba(16) { _, _ -> 240 }, 16, 1600)
        assertFalse(meter.subjectMoving(1600))
    }
}
