package dev.aicamera.app

import org.junit.Assert.*
import org.junit.Test

class CameraFrameSamplingTest {
    @Test fun idlePreviewCapsMetadataReadsAndActiveControlsBypassTheLimit() {
        for (fps in listOf(30, 60)) {
            var previous = CameraHardwareControls.Frame()
            var reads = 0
            repeat(fps) { index ->
                val now = 1000L + index * 1000 / fps
                if (previous.needsRefresh(now, false)) {
                    previous = CameraHardwareControls.Frame(observedAtMs = now)
                    reads++
                }
                assertTrue(previous.needsRefresh(now, true))
            }
            assertEquals(10, reads)
        }
    }
}
