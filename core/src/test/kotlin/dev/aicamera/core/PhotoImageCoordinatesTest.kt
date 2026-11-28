package dev.aicamera.core

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class PhotoImageCoordinatesTest {
    @Test fun imageRequestPreservesPreviewCoordinatesIndependentlyOfSelfieSaving() {
        val api = UserPhotoApi("http://local.example/v1", "fixture-key", "vision")
        val cases = listOf(
            Triple(false, false, PhotoImageCoordinates()),
            Triple(false, true, PhotoImageCoordinates()),
            Triple(true, false, PhotoImageCoordinates(inputMirrored = true)),
            Triple(true, true, PhotoImageCoordinates(inputMirrored = true, savedPhotoMirrored = true))
        )
        for ((frontFacing, mirrorSelfies, expected) in cases) {
            val input = PhotoAnalysisInput(
                context = PhotoContext("directions"),
                sequence = 1,
                frameId = "frame",
                sourceNs = 10,
                width = 32,
                height = 24,
                capabilities = PhotoCapabilities(1.0, 4.0, -3, 3, 1.0, true, if (frontFacing) "front" else "back"),
                current = PhotoCameraState(),
                intent = PhotoIntent(),
                imageCoordinates = PhotoImageCoordinates.forCamera(frontFacing, mirrorSelfies)
            )
            val body = OpenAiPhotography.json.parseToJsonElement(
                OpenAiPhotography.request(api, input, "YWJj")
            ).jsonObject
            val content = body.getValue("input").jsonArray[0].jsonObject.getValue("content").jsonArray
            val metadata = content[0].jsonObject.getValue("text").jsonPrimitive.content
                .substringAfter("当前拍摄条件：")
            val sent = OpenAiPhotography.json.decodeFromString<PhotoAnalysisInput>(metadata)
            assertEquals(expected, sent.imageCoordinates)
        }
    }

    @Test fun olderInputsDefaultToDisplayedNonMirroredCoordinates() {
        val coordinates = OpenAiPhotography.json.decodeFromString<PhotoImageCoordinates>("{}")
        assertFalse(coordinates.inputMirrored)
        assertFalse(coordinates.savedPhotoMirrored)
        assertEquals(PhotoCoordinateReference.DISPLAYED_PREVIEW, coordinates.reference)
    }
}
