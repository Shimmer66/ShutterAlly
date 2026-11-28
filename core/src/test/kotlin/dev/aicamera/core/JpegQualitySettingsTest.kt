package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JpegQualitySettingsTest {
    @Test fun legacySettingsAndEditsKeepTheirPreviousQuality() {
        assertEquals(95,OpenAiPhotography.json.decodeFromString<DailyPhotoSettings>("{}").jpegQuality)
        assertEquals(95,OpenAiPhotography.json.decodeFromString<PhotoEdit>("{}").jpegQuality)
    }
    @Test fun captureQualitySurvivesCopiesAndCannotLeaveTheSupportedRange() {
        assertEquals(85,DailyPhotoSettings(jpegQuality=85).copy(aspect=PhotoAspect.SQUARE).jpegQuality)
        assertEquals(100,PhotoEdit(jpegQuality=100).copy(quarterTurns=1).jpegQuality)
        assertThrows(IllegalArgumentException::class.java) { DailyPhotoSettings(jpegQuality=101) }
        assertThrows(IllegalArgumentException::class.java) { PhotoEdit(jpegQuality=79) }
    }
}
