package dev.aicamera.core

import kotlinx.serialization.Serializable

/** Wire contract for cloud advice. These are not fresh local observations or exposure tokens. */
@Serializable data class PhotoContext(val sessionId: String, val cameraRevision: Long = 0,
    val controlRevision: Long = 0, val intentRevision: Long = 0) {
    init { require(sessionId.isNotBlank() && cameraRevision >= 0 && controlRevision >= 0 && intentRevision >= 0) }
}

@Serializable data class PhotoColor(val temperature: Double = 0.0, val tint: Double = 0.0,
    val contrast: Double = 1.0, val saturation: Double = 1.0,
    val highlights: Double = 0.0, val shadows: Double = 0.0) {
    init {
        require(temperature in -1.0..1.0 && tint in -1.0..1.0 && contrast in .5..1.5 &&
            saturation in 0.0..2.0 && highlights in -1.0..1.0 && shadows in -1.0..1.0)
    }
    val neutral: Boolean get() = this == PhotoColor()
}

@Serializable enum class PhotoControl { ZOOM, EXPOSURE, COLOR }
@Serializable enum class PhotoAssessment { CONTINUE, REVISE, CANNOT_JUDGE }
@Serializable enum class PhotoGoal { COMPOSITION, BODY, EXPRESSION, LIGHT, COLOR }

@Serializable data class PhotoCapabilities(val minZoom: Double, val maxZoom: Double,
    val minExposureIndex: Int, val maxExposureIndex: Int, val exposureStep: Double,
    val hasFlash: Boolean, val lens: String, val supportsColor: Boolean = false) {
    init {
        require(minZoom.isFinite() && maxZoom.isFinite() && minZoom > 0 && maxZoom >= minZoom)
        require(minExposureIndex <= 0 && maxExposureIndex >= 0 && exposureStep.isFinite() && exposureStep >= 0)
        require(lens.isNotBlank())
    }
}
@Serializable data class PhotoCameraState(val zoomRatio: Double = 1.0, val exposureIndex: Int = 0,
    val color: PhotoColor = PhotoColor()) {
    init { require(zoomRatio.isFinite() && zoomRatio > 0) }
}
@Serializable data class PhotoIntent(val expression: ExpressionGoal = ExpressionGoal.NEUTRAL,
    val look: String = "自然", val framing: String = "半身", val request: String = "",
    val history: List<PhotographyTurn> = emptyList()) {
    init {
        require(look.isNotBlank() && look.length <= 24 && framing.isNotBlank() && framing.length <= 24)
        require(request.length<=500 && request.none { it.isISOControl() && it!='\n' && it!='\t' })
        require(history.size<=6 && history.sumOf { it.text.length }<=1500)
    }
}
@Serializable enum class PhotographySpeaker { USER, ASSISTANT }
@Serializable data class PhotographyTurn(val role: PhotographySpeaker,val text: String) {
    init { require(text.isNotBlank() && text.length<=500 && text.none { it.isISOControl() && it!='\n' && it!='\t' }) }
}
@Serializable data class PhotoActions(val zoomRatio: Double? = null, val exposureEv: Double? = null,
    val color: PhotoColor? = null) {
    init {
        require(zoomRatio == null || zoomRatio.isFinite() && zoomRatio > 0)
        require(exposureEv == null || exposureEv.isFinite())
    }
    val empty: Boolean get() = zoomRatio == null && exposureEv == null && color == null
}
@Serializable data class PhotoAdvice(val assessment: PhotoAssessment, val actor: CoachActor,
    val goal: PhotoGoal, val instruction: String, val evidence: String,
    val needsDetail: Boolean, val actions: PhotoActions?) {
    init { require(instruction.isNotBlank() && instruction.length <= 60 && evidence.length <= 200) }

    /** Uncertain observations may guide the photographer or request more detail, never change the camera. */
    fun withoutUncertainActions(): PhotoAdvice =
        if (assessment == PhotoAssessment.CANNOT_JUDGE && actions != null) copy(actions = null) else this
}
@Serializable enum class PhotoCoordinateReference { DISPLAYED_PREVIEW }
/** Directions refer to the upright preview actually sent, independently of saved-selfie mirroring. */
@Serializable data class PhotoImageCoordinates(
    val reference: PhotoCoordinateReference = PhotoCoordinateReference.DISPLAYED_PREVIEW,
    val inputMirrored: Boolean = false,
    val savedPhotoMirrored: Boolean = false
) {
    companion object {
        fun forCamera(frontFacing: Boolean, mirrorSelfies: Boolean) = PhotoImageCoordinates(
            inputMirrored = frontFacing,
            savedPhotoMirrored = frontFacing && mirrorSelfies
        )
    }
}
@Serializable data class PhotoAnalysisInput(val context: PhotoContext, val sequence: Long,
    val frameId: String, val sourceNs: Long, val width: Int, val height: Int,
    val capabilities: PhotoCapabilities, val current: PhotoCameraState, val intent: PhotoIntent,
    val manualLocks: Set<PhotoControl> = emptySet(),
    val imageCoordinates: PhotoImageCoordinates = PhotoImageCoordinates()) {
    init {
        require(sequence > 0 && frameId.isNotBlank() && sourceNs >= 0)
        require(width in 1..2048 && height in 1..2048)
    }
}
@Serializable data class PhotoAdviceEnvelope(val context: PhotoContext, val sequence: Long,
    val frameId: String, val sourceNs: Long, val model: String, val providerResponseId: String,
    val processingMs: Long, val inputTokens: Long, val outputTokens: Long, val advice: PhotoAdvice) {
    init {
        require(sequence > 0 && sourceNs >= 0 && processingMs >= 0 && inputTokens >= 0 && outputTokens >= 0)
        require(frameId.isNotBlank() && model.isNotBlank() && providerResponseId.isNotBlank())
    }
}

/** Reject stale, duplicate, canceled and manually superseded replies before applying any hint or action. */
class PhotoReplyFence(initial: PhotoContext) {
    private var context = initial
    private var issued = 0L
    private var consumed = 0L
    private var active = false
    @Synchronized fun start() { active = true }
    @Synchronized fun stop() { active = false; issued = Math.addExact(issued, 1) }
    @Synchronized fun revise(next: PhotoContext) { context = next; issued = Math.addExact(issued, 1) }
    @Synchronized fun next(): Long { check(active); issued = Math.addExact(issued, 1); return issued }
    @Synchronized fun current(): PhotoContext = context
    @Synchronized fun accept(reply: PhotoAdviceEnvelope, nowNs: Long, maxAgeNs: Long = 8_000_000_000L): Boolean {
        if (!active || reply.context != context || reply.sequence != issued || reply.sequence <= consumed ||
            reply.sourceNs > nowNs || nowNs - reply.sourceNs >= maxAgeNs) return false
        consumed = reply.sequence
        return true
    }
}

/** Same quantization and bounds for UI and AI; return actual realizable absolute targets. */
object PhotoActionRules {
    fun exposureIndex(ev: Double, capabilities: PhotoCapabilities): Int {
        require(ev.isFinite() && capabilities.exposureStep > 0)
        val index = ev / capabilities.exposureStep
        // At half a detent, brighten and darken by equal amounts in opposite directions.
        val distance = kotlin.math.floor(kotlin.math.abs(index) + .5)
        return (if (index < 0) -distance else distance).toInt()
            .coerceIn(capabilities.minExposureIndex, capabilities.maxExposureIndex)
    }
    fun permitted(actions: PhotoActions, caps: PhotoCapabilities, locks: Set<PhotoControl>): Boolean =
        (actions.zoomRatio == null || PhotoControl.ZOOM !in locks && actions.zoomRatio in caps.minZoom..caps.maxZoom) &&
        (actions.exposureEv == null || PhotoControl.EXPOSURE !in locks && caps.exposureStep > 0 &&
            actions.exposureEv >= caps.minExposureIndex * caps.exposureStep - .0001 &&
            actions.exposureEv <= caps.maxExposureIndex * caps.exposureStep + .0001) &&
        (actions.color == null || caps.supportsColor && PhotoControl.COLOR !in locks)
}
