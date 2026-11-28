package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

class CloudPhotographyTest {
    private val caps = PhotoCapabilities(1.0, 8.0, -6, 6, 1.0 / 3, true, "back")
    private val context = PhotoContext("session")
    private val advice = PhotoAdvice(PhotoAssessment.REVISE, CoachActor.SUBJECT, PhotoGoal.BODY,
        "请对方稍微侧身", "人物正面较平", false, null)
    private fun input(sequence: Long = 1, ctx: PhotoContext = context, locks: Set<PhotoControl> = emptySet()) =
        PhotoAnalysisInput(ctx, sequence, "frame", 100, 1280, 960, caps, PhotoCameraState(), PhotoIntent(), locks)
    private fun reply(sequence: Long = 1, ctx: PhotoContext = context, source: Long = 100) =
        PhotoAdviceEnvelope(ctx, sequence, "frame", source, "user-model", "response", 1000, 10, 10, advice)
    private fun raw(value: PhotoAdvice = advice, status: String = "completed"): String = buildJsonObject {
        put("id", "provider-response"); put("model", "user-model"); put("status", status)
        putJsonObject("usage") { put("input_tokens", 800); put("output_tokens", 80) }
        putJsonArray("output") { add(buildJsonObject {
            put("type", "message"); putJsonArray("content") { add(buildJsonObject {
                put("type", "output_text"); put("text", OpenAiPhotography.json.encodeToString(value))
            }) }
        }) }
    }.toString()

    @Test fun userConfigurationRejectsCredentialsInUrlAndMalformedFields() {
        for (url in listOf("ftp://example.test/v1", "https://user:pass@example.test/v1", "https://example.test/v1?key=secret", "file:///tmp/a", "https://example.test/v1#fragment", "http://example.test:65536/v1")) {
            assertThrows(IllegalArgumentException::class.java) { UserPhotoApi(url, "secret", "model") }
        }
        assertThrows(IllegalArgumentException::class.java) { UserPhotoApi("https://example.test/v1", "key\ninjection", "model") }
        assertThrows(IllegalArgumentException::class.java) { UserPhotoApi("https://example.test/v1", "key", "") }
        val config = UserPhotoApi(" https://example.test/custom/v1/ ", "secret", " user-model ")
        assertEquals("https://example.test/custom/v1/responses", config.responsesUrl)
        assertFalse(config.toString().contains("secret"))
        assertFalse(config.toString().contains("example.test"))
    }
    @Test fun userCanChooseHttpOrHttpsWithoutSilentRewriting() {
        for (base in listOf("http://192.168.1.10:8080/v1","http://127.0.0.1:8787/v1","http://[::1]:8787/v1","https://example.test/v1")) {
            assertEquals("$base/responses",UserPhotoApi(base,"placeholder","chosen-model").responsesUrl)
        }
    }

    @Test fun requestContainsUserModelRealFramesBoundedHistoryAndStrictSchemaButNoKey() {
        val api = UserPhotoApi("https://example.test/v1", "secret-credential", "chosen-by-user")
        val body = OpenAiPhotography.request(api, input(), "bmV3", advice to "b2xk")
        val root = OpenAiPhotography.json.parseToJsonElement(body).jsonObject
        assertEquals("chosen-by-user", root["model"]!!.jsonPrimitive.content)
        assertFalse(root["store"]!!.jsonPrimitive.boolean)
        assertFalse(body.contains(api.key)); assertFalse(body.contains(api.baseUrl))
        val content = root["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        assertEquals(listOf("data:image/jpeg;base64,b2xk", "data:image/jpeg;base64,bmV3"), content.mapNotNull {
            it.jsonObject["image_url"]?.jsonPrimitive?.content
        })
        val format = root["text"]!!.jsonObject["format"]!!.jsonObject
        assertTrue(format["strict"]!!.jsonPrimitive.boolean)
        val schema = format["schema"]!!.jsonObject
        assertFalse(schema["additionalProperties"]!!.jsonPrimitive.boolean)
        assertEquals(schema["properties"]!!.jsonObject.keys, schema["required"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet())
    }

    @Test fun completeProviderResponseCarriesSourceIdentityAndActualUsage() {
        val result = OpenAiPhotography.response(raw(), input(5), 1234)
        assertEquals(advice, result.advice); assertEquals(input(5).context, result.context)
        assertEquals(5, result.sequence); assertEquals(100, result.sourceNs)
        assertEquals(800, result.inputTokens); assertEquals(80, result.outputTokens)
        assertEquals("provider-response", result.providerResponseId)
    }

    @Test fun cannotJudgeWithEvPlusOneKeepsTextAndDetailRequestButStripsAllActions() {
        val uncertain = advice.copy(assessment = PhotoAssessment.CANNOT_JUDGE, needsDetail = true,
            actions = PhotoActions(exposureEv = 1.0))
        assertEquals(uncertain.copy(actions = null), OpenAiPhotography.response(raw(uncertain), input(), 2000).advice)
        val confident = uncertain.copy(assessment = PhotoAssessment.REVISE, needsDetail = false)
        assertEquals(confident, OpenAiPhotography.response(raw(confident), input(), 2000).advice)
    }

    @Test fun incompleteRefusedUnparseableAndWrongRecipientNeverBecomeHints() {
        assertThrows(IllegalArgumentException::class.java) { OpenAiPhotography.response(raw(status = "incomplete"), input(), 1) }
        assertThrows(Exception::class.java) { OpenAiPhotography.response("{}", input(), 1) }
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiPhotography.response(raw(advice.copy(instruction = "侧身")), input(), 1)
        }
        val refusal = """{"status":"completed","output":[{"content":[{"type":"refusal","refusal":"No"}]}]}"""
        assertThrows(IllegalStateException::class.java) { OpenAiPhotography.response(refusal, input(), 1) }
    }

    @Test fun halfDetentsAreSymmetricAroundZero() {
        val step = caps.exposureStep
        assertEquals(1, PhotoActionRules.exposureIndex(step / 2, caps))
        assertEquals(-1, PhotoActionRules.exposureIndex(-step / 2, caps))
        assertEquals(0, PhotoActionRules.exposureIndex(step * .49, caps))
    }
    @Test fun lockedOrUnsupportedModelActionsAreRejected() {
        val action = advice.copy(actions = PhotoActions(zoomRatio = 2.0))
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiPhotography.response(raw(action), input(locks = setOf(PhotoControl.ZOOM)), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            OpenAiPhotography.response(raw(advice.copy(actions = PhotoActions(exposureEv = 3.0))), input(), 1)
        }
        assertEquals(2, PhotoActionRules.exposureIndex(.6, caps))
        assertFalse(PhotoActionRules.permitted(PhotoActions(color = PhotoColor(tint = .1)), caps, setOf(PhotoControl.COLOR)))
    }

    @Test fun onlyLatestReplyMayBeConsumedOnce() {
        val fence = PhotoReplyFence(context); fence.start()
        val first = fence.next(); val second = fence.next()
        assertFalse(fence.accept(reply(first), 1000))
        assertTrue(fence.accept(reply(second), 1000))
        assertFalse(fence.accept(reply(second), 1001))
    }

    @Test fun manualChangeCapturePauseAndLensChangeSupersedeInFlightReply() {
        val fence = PhotoReplyFence(context); fence.start()
        val sequence = fence.next()
        fence.revise(context.copy(controlRevision = 1))
        assertFalse(fence.accept(reply(sequence), 1000))
        val newSeq = fence.next()
        fence.stop(); fence.start()
        assertFalse(fence.accept(reply(newSeq, fence.current()), 1000))
        val third = fence.next()
        fence.revise(fence.current().copy(cameraRevision = 1))
        assertFalse(fence.accept(reply(third, context.copy(controlRevision = 1)), 1000))
    }

    @Test fun futureOrExpiredFramesNeverPass() {
        val fence = PhotoReplyFence(context); fence.start(); fence.next()
        assertFalse(fence.accept(reply(source = 2000), 1000))
        assertFalse(fence.accept(reply(), 8_000_000_100))
        assertTrue(fence.accept(reply(), 7_000_000_000))
    }
}
