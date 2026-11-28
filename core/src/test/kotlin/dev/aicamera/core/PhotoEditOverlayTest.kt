package dev.aicamera.core

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PhotoEditOverlayTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test fun overlayMakesEditNonOriginalAndRoundTrips() {
        val edit = PhotoEdit(
            styleId = "film",
            stickers = listOf(PhotoSticker("heart", .2, .3, 1.2, -8.0)),
            texts = listOf(PhotoText("周末记录", .5, .86))
        )
        assertFalse(edit.original)
        val restored = json.decodeFromString(PhotoEdit.serializer(), json.encodeToString(PhotoEdit.serializer(), edit))
        assertEquals(edit, restored)
    }

    @Test fun neutralEditRemainsOriginal() {
        assertTrue(PhotoEdit().original)
    }
}
