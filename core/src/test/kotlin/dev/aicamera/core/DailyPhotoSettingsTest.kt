package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlin.math.abs

class DailyPhotoSettingsTest {
    @Test fun formatsFitBothOrientationsWithoutStretchingOrOverflow() {
        for ((w,h) in listOf(1080 to 1600,1600 to 700,1 to 1,390 to 520)) for (aspect in PhotoAspect.entries) for (landscape in listOf(true,false)) {
            val (width,height)=PhotoViewfinderGeometry.fit(w,h,aspect,landscape)
            assertTrue(width in 1..w && height in 1..h)
            if (width>2 && height>2) {
                val ratio=if (landscape) aspect.landscapeRatio else 1/aspect.landscapeRatio
                assertTrue(abs(width-height*ratio)<=ratio+1)
            }
        }
    }
    @Test fun invalidOrExcessiveResolutionCannotEnterPersistentSettings() {
        assertThrows(IllegalArgumentException::class.java) { DailyPhotoSettings(timerSeconds=2) }
        assertThrows(IllegalArgumentException::class.java) { DailyPhotoSettings(width=4000) }
        assertThrows(IllegalArgumentException::class.java) { DailyPhotoSettings(width=10000,height=10000) }
        assertDoesNotThrow { DailyPhotoSettings(width=4000,height=3000) }
    }
    @Test fun countdownFiresAtDeadlineExactlyOnceAndDoesNotSkipTheFirstNumber() {
        val countdown=PhotoCountdown(); val token=countdown.start(3,100)
        assertEquals(3,countdown.remaining(token,100)); assertEquals(1,countdown.remaining(token,3099))
        assertFalse(countdown.consume(token,3099)); assertTrue(countdown.consume(token,3100))
        assertFalse(countdown.consume(token,3101)); assertFalse(countdown.active())
    }
    @Test fun canceledLifecycleOrSupersededTimerCannotCaptureLater() {
        val countdown=PhotoCountdown(); val first=countdown.start(10,0)
        countdown.cancel(); assertNull(countdown.remaining(first,10000)); assertFalse(countdown.consume(first,10000))
        val second=countdown.start(3,10000)
        assertFalse(countdown.consume(first,13000)); assertTrue(countdown.consume(second,13000))
    }
}
