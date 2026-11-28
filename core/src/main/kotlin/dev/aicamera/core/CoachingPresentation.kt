package dev.aicamera.core

import kotlinx.serialization.Serializable

/** Screen recipient and action executor are deliberately separate. */
@Serializable data class CoachingPresentation(
    val recipient: CoachActor,
    val actionActor: CoachActor?,
    val role: String?,
    val text: String,
    val pose: String,
    val illustration: String,
    val progress: String,
    val expression: String
)

object CoachingPresenter {
    fun present(state: CoachSnapshot): CoachingPresentation {
        val template = PoseCatalog.get(state.templateId)
        val cue = state.cue
        val statusOnly = state.phase in setOf(CoachPhase.READY, CoachPhase.CAPTURING, CoachPhase.CAPTURED, CoachPhase.PAUSED)
        val text = cue?.text ?: when (state.phase) {
            CoachPhase.PAUSED -> "已取消"
            CoachPhase.CAPTURING -> "拍摄中"
            else -> "等待画面"
        }
        return CoachingPresentation(
            recipient = CoachActor.PHOTOGRAPHER,
            actionActor = cue?.actor,
            role = if (cue == null || statusOnly) null else if (cue.actor == CoachActor.SUBJECT) "指导对方" else "调整取景",
            text = text,
            pose = template.name,
            illustration = template.illustration,
            progress = "进度 ${state.completedSteps.size + state.skippedSteps.size}/${template.steps.size}",
            expression = when {
                state.expressionSkipped -> "表情已跳过"
                state.expression == ExpressionGoal.GENTLE_SMILE -> "微笑"
                else -> "自然"
            }
        )
    }
}
