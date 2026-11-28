package dev.aicamera.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import kotlinx.serialization.json.*

class EventContractTest {
    private val contract=EventContract.bundled()
    private fun fixture()=Json.parseToJsonElement(javaClass.getResourceAsStream("/contracts/behavior-examples.json")!!.bufferedReader().use { it.readText() }).jsonObject
    @Test fun `all documented example records obey the actual bundled dictionary`() {
        val events=fixture()["metric_fixture"]!!.jsonObject["events"]!!.jsonArray
        assertEquals(108,events.size);events.forEach { contract.validate(it.jsonObject) }
    }
    @Test fun `all metric event references resolve`() { contract.validateMetricReferences();assertEquals(38,contract.eventNames.size) }
    @Test fun `legacy event names fail closed`() {
        assertThrows(ContractViolation::class.java) { contract.validate(buildJsonObject { put("eventName","export_completed");put("eventVersion",1);put("monotonicNs",0) }) }
    }
    @Test fun `write completion cannot masquerade as publication`() {
        val event=fixture()["metric_fixture"]!!.jsonObject["events"]!!.jsonArray.map { it.jsonObject }.first { it["eventName"]!!.jsonPrimitive.content=="export_committed" }
        assertThrows(ContractViolation::class.java) { contract.validate(JsonObject(event+ ("uriPublishedVerified" to JsonPrimitive(false)))) }
    }
    @Test fun `token deadline is checked at submission not at exposure`() {
        val event=fixture()["metric_fixture"]!!.jsonObject["events"]!!.jsonArray.map { it.jsonObject }.first { it["eventName"]!!.jsonPrimitive.content=="capture_submitted" && it["mode"]!!.jsonPrimitive.content=="AUTO" }
        val expired=JsonObject(event+("eligibilityExpiresAtNs" to event.getValue("submittedAtNs")))
        assertThrows(ContractViolation::class.java) { contract.validate(expired) }
    }
}
