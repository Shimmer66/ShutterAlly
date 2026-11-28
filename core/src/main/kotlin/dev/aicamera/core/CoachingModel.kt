package dev.aicamera.core

import kotlinx.serialization.Serializable

@Serializable enum class ShotType { HALF_BODY, FULL_BODY }
@Serializable enum class CoachLook { NATURAL, SIMPLE, LIVELY }
@Serializable enum class ExpressionGoal { NEUTRAL, GENTLE_SMILE }
@Serializable enum class CoachActor { PHOTOGRAPHER, SUBJECT }
@Serializable enum class CueReference { DISPLAY_FRAME, SUBJECT_BODY, NONE }
@Serializable enum class CoachPhase { DEMONSTRATION, WAITING, BODY, EXPRESSION, READY, CAPTURING, CAPTURED, PAUSED }
@Serializable enum class CoachSignal(val minimum: Double, val maximum: Double) {
    SHOULDER_TURN_DEG(0.0,90.0), HEAD_YAW_DEG(-90.0,90.0), LEFT_ELBOW_DEG(0.0,180.0),
    SMILE(0.0,1.0), FACE_RELIABLE(0.0,1.0), EYES_OPEN(0.0,1.0), IMAGE_CLEAR(0.0,1.0),
    MOTION_STABLE(0.0,1.0), FRAMING_READY(0.0,1.0)
}
@Serializable data class SignalValue(val value: Double? = null, val confidence: Double = 0.0, val visible: Boolean = true) {
    init { require(confidence.isFinite() && confidence in 0.0..1.0);require(value==null || value.isFinite()) }
}
/** Values must refer to this exact source frame; tracker IDs are session-local, not face identities. */
@Serializable data class CoachingObservation(
    val context: ContextVersion, val frameId: String, val sourceNs: Long,
    val people: Int? = null, val peopleConfidence: Double = 0.0, val subjectTrackId: String? = null,
    val signals: Map<CoachSignal,SignalValue> = emptyMap(), val modelVersion: String,
    val clockMappingValid: Boolean = false, val automaticProfileValidated: Boolean = false
) {
    init {
        require(frameId.isNotBlank() && modelVersion.isNotBlank());require(sourceNs>=0)
        require(people==null || people>=0);require(peopleConfidence.isFinite() && peopleConfidence in 0.0..1.0)
        require(subjectTrackId==null || subjectTrackId.isNotBlank())
        require(signals.all { (signal,v) -> v.value==null || v.value in signal.minimum..signal.maximum })
    }
}
@Serializable data class PoseStep(val id: String, val signal: CoachSignal, val minimum: Double, val maximum: Double, val instruction: String) {
    init {
        require(id.isNotBlank() && instruction.isNotBlank())
        require(minimum.isFinite() && maximum.isFinite() && minimum<=maximum)
        require(minimum>=signal.minimum && maximum<=signal.maximum)
    }
}
@Serializable data class PoseTemplate(
    val id: String, val revision: String, val name: String, val look: CoachLook,
    val shots: Set<ShotType>, val demonstration: String, val illustration: String,
    val steps: List<PoseStep>, val evidence: String = "DRAFT_NOT_USER_VALIDATED"
) {
    init {
        require(id.isNotBlank() && revision.isNotBlank() && name.isNotBlank() && demonstration.isNotBlank())
        require(shots.isNotEmpty() && steps.isNotEmpty() && steps.map { it.id }.toSet().size==steps.size)
    }
}
/** actor executes the action; recipient reads the instruction on the camera screen. */
@Serializable data class CoachCue(
    val key: String,
    val actor: CoachActor,
    val reference: CueReference,
    val text: String,
    val recipient: CoachActor = CoachActor.PHOTOGRAPHER
)
@Serializable data class CoachSnapshot(
    val context: ContextVersion, val templateId: String, val expression: ExpressionGoal,
    val phase: CoachPhase, val reason: String, val cue: CoachCue?,
    val completedSteps: List<String> = emptyList(), val skippedSteps: Set<String> = emptySet(),
    val unknownSignals: List<CoachSignal> = emptyList(), val sourceNs: Long? = null,
    val expiresAtNs: Long? = null, val automaticEligible: Boolean = false,
    val autoArmed: Boolean = false, val expressionSkipped: Boolean = false
)

/** Draft thresholds describe a prototype pose range, never a beauty or emotion score. */
object PoseCatalog {
    val templates: List<PoseTemplate> = listOf(
        PoseTemplate("natural-turn","1","自然侧身",CoachLook.NATURAL,ShotType.entries.toSet(),
            "参考示意稍微侧身，脸保持朝向镜头附近；动作幅度以舒服为准。","poses/natural-turn.svg",
            listOf(PoseStep("body-turn",CoachSignal.SHOULDER_TURN_DEG,15.0,40.0,"请对方稍微侧身"),
                PoseStep("head-forward",CoachSignal.HEAD_YAW_DEG,-20.0,20.0,"请对方脸朝镜头"))),
        PoseTemplate("simple-front","1","简洁正面",CoachLook.SIMPLE,ShotType.entries.toSet(),
            "参考正面站姿，脸稍微转向镜头；可以保留自然中性表情。","poses/simple-front.svg",
            listOf(PoseStep("head-forward",CoachSignal.HEAD_YAW_DEG,-15.0,15.0,"请对方脸朝镜头"))),
        PoseTemplate("lively-left-arm","1","轻弯左臂",CoachLook.LIVELY,ShotType.entries.toSet(),
            "轻轻弯起你自己的左手臂，不需要复刻手指或固定身体比例。","poses/lively-left-arm.svg",
            listOf(PoseStep("left-arm",CoachSignal.LEFT_ELBOW_DEG,110.0,155.0,"请对方轻弯左臂"),
                PoseStep("head-forward",CoachSignal.HEAD_YAW_DEG,-25.0,25.0,"请对方脸朝镜头")))
    )
    fun get(id: String): PoseTemplate = templates.singleOrNull { it.id==id } ?: error("Unknown pose: $id")
}
