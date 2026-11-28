package dev.aicamera.core

import kotlinx.serialization.json.*

class ContractViolation(message: String): IllegalArgumentException(message)
class EventContract private constructor(private val schema: JsonObject, val metricSources: JsonObject) {
    val eventNames: Set<String> = schema.getValue("events").jsonObject.keys
    fun validate(event: JsonObject) {
        fun reject(reason: String): Nothing = throw ContractViolation(reason)
        val name=event["eventName"]?.jsonPrimitive?.contentOrNull ?: reject("eventName required")
        val spec=schema["events"]!!.jsonObject[name]?.jsonObject ?: reject("Unknown event: $name")
        val required=schema["base_required_fields"]!!.jsonArray + spec["required_fields"]!!.jsonArray
        required.forEach { key -> if(event[key.jsonPrimitive.content]==null || event[key.jsonPrimitive.content]==JsonNull) reject("Missing field: ${key.jsonPrimitive.content}") }
        if(event["eventVersion"]?.jsonPrimitive?.intOrNull!=schema["eventVersion"]!!.jsonPrimitive.int) reject("Unsupported eventVersion")
        fun number(key: String): Long = event[key]?.jsonPrimitive?.longOrNull ?: reject("Integer required: $key")
        if(number("monotonicNs")<0) reject("Negative timestamp")
        if(name=="capture_submitted") {
            val validated=number("validatedAtNs");val submitted=number("submittedAtNs")
            if(validated>submitted) reject("Validation after submission")
            val mode=event["mode"]!!.jsonPrimitive.content
            if(mode !in setOf("MANUAL","AUTO")) reject("Invalid trigger mode")
            if(event["captureMode"]!!.jsonPrimitive.content !in setOf("SINGLE","GROUP")) reject("Invalid capture mode")
            if(mode=="AUTO") {
                schema["conditional_rules"]!!.jsonArray.first { rule ->
                    val condition=rule.jsonObject["when"]!!.jsonObject
                    condition["eventName"]?.jsonPrimitive?.content=="capture_submitted" && condition["mode"]?.jsonPrimitive?.content=="AUTO"
                }.jsonObject["require"]!!.jsonArray.forEach {
                    if(event[it.jsonPrimitive.content]==null || event[it.jsonPrimitive.content]==JsonNull) reject("Missing automatic context: ${it.jsonPrimitive.content}")
                }
                if(submitted>=number("eligibilityExpiresAtNs")) reject("Expired at submission")
                event["invalidatedAtNs"]?.takeIf { it!=JsonNull }?.let { if(submitted>=number("invalidatedAtNs")) reject("Invalidated before submission") }
            }
        }
        if(name=="capture_exposed" && event["measurementGrade"]?.jsonPrimitive?.content!="DIRECT") reject("Exposure must be directly observed")
        if(name=="export_committed" && event["uriPublishedVerified"]?.jsonPrimitive?.booleanOrNull!=true) reject("Publication is not verified")
        if(name=="group_started" && event["requestedCount"]?.jsonPrimitive?.intOrNull !in 1..3) reject("Invalid group size")
    }
    fun validateMetricReferences() {
        metricSources.getValue("metrics").jsonObject.forEach { (metric,spec) ->
            spec.jsonObject.getValue("events").jsonArray.forEach { require(it.jsonPrimitive.content in eventNames) { "Unknown source for $metric: $it" } }
        }
    }
    companion object {
        fun bundled(): EventContract {
            fun resource(name: String): JsonObject {
                val text=EventContract::class.java.getResourceAsStream("/contracts/$name")?.bufferedReader()?.use { it.readText() }
                    ?: error("Missing contract resource: $name")
                return Json.parseToJsonElement(text).jsonObject
            }
            return EventContract(resource("event-schema.json"),resource("metric-sources.json")).also { it.validateMetricReferences() }
        }
    }
}
