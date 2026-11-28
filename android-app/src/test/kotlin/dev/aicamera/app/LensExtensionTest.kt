package dev.aicamera.app

import dev.aicamera.core.DailyPhotoSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LensExtensionTest {
    private val format = DailyPhotoSettings()
    private val supported = VendorPhotoEffect.entries.toSet()

    @Test fun ordinaryPhotoRequiresOptInAndProNeverDelegates() {
        assertNull(LensExtension.select("0", ShootingMode.PHOTO, false, true, format, supported) { true })
        assertNull(LensExtension.select("0", ShootingMode.PRO, true, true, format, supported) { true })
        assertEquals(VendorPhotoEffect.HDR,
            LensExtension.select("0", ShootingMode.PHOTO, true, true, format, supported) { true }?.effect)
    }

    @Test fun portraitDefaultsToStandardAndNeverEnablesUnrequestedBokeh() {
        assertNull(LensExtension.select("0", ShootingMode.PORTRAIT, false, false, format, supported) { true })
        assertNull(LensExtension.select("0", ShootingMode.PORTRAIT, true, false, format, supported) { it.effect != VendorPhotoEffect.HDR })
        assertNull(LensExtension.select("0", ShootingMode.PORTRAIT, true, false, format, setOf(VendorPhotoEffect.BOKEH)) { true })
    }

    @Test fun portraitRespectsHdrButNightKeepsItsOwnCapturePipeline() {
        assertEquals(VendorPhotoEffect.BOKEH,
            LensExtension.select("0", ShootingMode.PORTRAIT, false, true, format, supported) { true }?.effect)
        assertEquals(VendorPhotoEffect.HDR,
            LensExtension.select("0", ShootingMode.PORTRAIT, true, true, format, supported) { true }?.effect)
        assertEquals(VendorPhotoEffect.NIGHT,
            LensExtension.select("0", ShootingMode.NIGHT, true, true, format, supported) { true }?.effect)
    }

    @Test fun failureFallsBackOnlyForFailedLensAndFormat() {
        val failed = LensExtension.select("0", ShootingMode.PORTRAIT, true, true, format, supported) { true }!!
        fun choose(id: String, photoFormat: DailyPhotoSettings, candidates: Set<VendorPhotoEffect>) =
            LensExtension.select(id, ShootingMode.PORTRAIT, true, true, photoFormat, candidates) { it != failed }?.effect
        assertEquals(VendorPhotoEffect.BOKEH, choose("0", format, supported))
        assertNull(choose("0", format, setOf(VendorPhotoEffect.HDR)))
        assertEquals(VendorPhotoEffect.HDR, choose("1", format, supported))
        assertEquals(VendorPhotoEffect.HDR, choose("0", format.copy(width = 1920, height = 1080), supported))
        assertNull(choose("1", format, emptySet()))
    }
}
