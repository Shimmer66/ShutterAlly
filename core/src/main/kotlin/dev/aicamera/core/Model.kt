package dev.aicamera.core

import kotlinx.serialization.Serializable

fun interface NanoClock { fun now(): Long }
fun interface IdSource { fun next(): String }

@Serializable
data class ContextVersion(val cameraSessionId: String, val referenceRevision: Long, val transformRevision: Long, val coachRevision: Long = 0) {
    init { require(cameraSessionId.isNotBlank()); require(referenceRevision >= 0 && transformRevision >= 0 && coachRevision >= 0) }
}
@Serializable
data class Recipe(val revision: String, val style: String = "warm", val strength: Double = 0.35) {
    init { require(revision.isNotBlank()); require(strength in 0.0..1.0) }
}
enum class TriggerMode { MANUAL, AUTO }
enum class CaptureMode { SINGLE, GROUP }
data class Eligibility(val requestId: String, val context: ContextVersion, val armGeneration: Long, val sourceNs: Long, val expiresAtNs: Long) {
    init { require(requestId.isNotBlank()); require(sourceNs >= 0 && expiresAtNs > sourceNs) }
}
data class CaptureRequest(val requestId: String, val captureId: String, val context: ContextVersion, val recipe: Recipe,
    val mode: TriggerMode = TriggerMode.MANUAL, val captureMode: CaptureMode = CaptureMode.SINGLE, val eligibility: Eligibility? = null, val groupId: String? = null) {
    init {
        require(requestId.isNotBlank() && captureId.isNotBlank()) { "Request and capture identities must not be blank" }
        require((captureMode==CaptureMode.GROUP)==(groupId!=null)) { "Group identity must match capture mode" }
    }
}
data class SubmitDecision(val requestId: String, val captureId: String, val validatedAtNs: Long, val submittedAtNs: Long,
    val armGeneration: Long?, val context: ContextVersion)
data class SubmittedCapture(val request: CaptureRequest, val decision: SubmitDecision)
fun interface CaptureDevice { /** Return promptly; completion is reported separately. */ fun submit(capture: SubmittedCapture) }
sealed interface Submission {
    data class Accepted(val capture: SubmittedCapture): Submission
    data class Rejected(val reason: String): Submission
    data object Busy: Submission
    data class DeviceFailure(val reason: String): Submission
}
data class CancellationReceipt(val generation: Long, val inFlightCaptureId: String?)
