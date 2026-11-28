package dev.aicamera.demo

import dev.aicamera.core.CoachingObservation
import dev.aicamera.core.ExpressionGoal
import dev.aicamera.core.PoseCatalog
import kotlinx.serialization.json.*

/** Validate the complete replay before claiming a workspace or preparing any capture intent. */
internal fun validateCoachingReplay(events: List<JsonObject>, initialPose: String) {
    require(events.isNotEmpty() && events.size <= 10_000) { "Replay must contain 1..10000 events" }
    var previousNs = -1L
    var template = PoseCatalog.get(initialPose)
    for (event in events) {
        val milliseconds = event.getValue("atMs").jsonPrimitive.long
        require(milliseconds >= 0)
        val nanoseconds = Math.multiplyExact(milliseconds, 1_000_000L)
        require(nanoseconds >= previousNs) { "Replay time must be monotonic" }
        previousNs = nanoseconds
        when (val type = event.getValue("type").jsonPrimitive.content) {
            "frame" -> Json.decodeFromJsonElement(CoachingObservation.serializer(), event.getValue("observation"))
            "select" -> template = PoseCatalog.get(event.getValue("templateId").jsonPrimitive.content)
            "expression" -> ExpressionGoal.valueOf(event.getValue("goal").jsonPrimitive.content)
            "skip" -> require(template.steps.any { it.id == event.getValue("stepId").jsonPrimitive.content }) { "Unknown pose step" }
            "confirm", "tick", "cancel", "skip-expression", "subject-changed", "arm" -> Unit
            else -> error("Unknown replay event: $type")
        }
    }
}
