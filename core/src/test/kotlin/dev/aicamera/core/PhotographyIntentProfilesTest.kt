package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PhotographyIntentProfilesTest {
    @Test fun customIntentIsInTheImageRequestWithoutCredentials() {
        val api=UserPhotoApi("http://local.example:8080/v1","credential-placeholder","vision-user")
        val intent=PhotoIntent(request="逆光人像，人物亮一点，保留背景\n颜色自然")
        val input=PhotoAnalysisInput(PhotoContext("test"),1,"frame",10,32,24,
            PhotoCapabilities(1.0,4.0,-3,3,1.0,true,"back"),PhotoCameraState(),intent)
        val body=OpenAiPhotography.request(api,input,"YWJj")
        assertTrue(body.contains("逆光人像"));assertTrue(body.contains("保留背景"))
        assertFalse(body.contains(api.key));assertTrue(body.contains("input_image"))
    }
    @Test fun assistantHistoryIsBoundedAndTravelsWithTheCurrentImageRequest() {
        val history=listOf(PhotographyTurn(PhotographySpeaker.USER,"逆光人像"),PhotographyTurn(PhotographySpeaker.ASSISTANT,"向左移动"))
        val input=PhotoAnalysisInput(PhotoContext("history"),1,"frame",10,32,24,
            PhotoCapabilities(1.0,4.0,-3,3,1.0,true,"back"),PhotoCameraState(),PhotoIntent(request="再亮一点",history=history))
        val body=OpenAiPhotography.request(UserPhotoApi("http://local.example/v1","fixture","vision"),input,"YWJj")
        assertTrue(body.contains("逆光人像"));assertTrue(body.contains("再亮一点"));assertTrue(body.contains("向左移动"))
        assertThrows(IllegalArgumentException::class.java) { PhotoIntent(history=List(4) { PhotographyTurn(PhotographySpeaker.USER,"x".repeat(500)) }) }
    }
    @Test fun invalidIntentCannotBeSavedOrSent() {
        assertThrows(IllegalArgumentException::class.java) { PhotoIntent(request="x".repeat(501)) }
        assertThrows(IllegalArgumentException::class.java) { PhotoIntent(request="invalid\u0000input") }
        assertDoesNotThrow { PhotoIntent(request="自然\n全身") }
    }
    @Test fun sharedImageConnectionUsesCurrentAnalysisCredentialsAndItsOwnModel() {
        val analysis=UserPhotoApi("http://user.example:8000/v1","analysis-credential","vision")
        val profiles=PhotoModelProfiles(analysis,"image-user")
        assertEquals(analysis.baseUrl,profiles.imageApi!!.baseUrl)
        assertEquals(analysis.key,profiles.imageApi!!.key);assertEquals("image-user",profiles.imageApi!!.model)
        assertFalse(profiles.toString().contains(analysis.key))
    }
    @Test fun separateImageProfileDoesNotAccidentallyReuseTheAnalysisKey() {
        val analysis=UserPhotoApi("https://analysis.example/v1","analysis-placeholder","vision")
        val image=UserPhotoApi("http://image.example:9000/v1","image-placeholder","image")
        val profiles=PhotoModelProfiles(analysis,separateImageApi=image)
        assertFalse(profiles.sharesConnection);assertSame(image,profiles.imageApi)
        assertThrows(IllegalArgumentException::class.java) { PhotoModelProfiles(imageModel="image") }
        assertNull(PhotoModelProfiles(analysis).imageApi)
    }
}
