package dev.aicamera.core

import kotlin.math.abs

data class SubjectBox(val centerX: Double, val centerY: Double, val height: Double) {
    init { require(centerX.isFinite() && centerY.isFinite() && height.isFinite()); require(centerX in 0.0..1.0 && centerY in 0.0..1.0 && height in 0.0..1.0) }
}
data class Observation(val context: ContextVersion, val sourceNs: Long, val box: SubjectBox?, val people: Int?,
    val reliableFace: Boolean = false, val eyesOpen: Boolean = false, val clear: Boolean = false)
enum class GuidanceState { MISSING, AMBIGUOUS, STALE, GUIDING, ALIGNED }
data class Guidance(val state: GuidanceState, val deltaX: Double = 0.0, val deltaY: Double = 0.0, val scaleDelta: Double = 0.0,
    val expiresAtNs: Long? = null, val automaticEligible: Boolean = false, val context: ContextVersion? = null)
/** No cached ALIGNED result is returned without checking its source deadline. */
class GuidanceEngine(private val ttlNs: Long = 250_000_000L) {
    private var context: ContextVersion? = null
    private var target: SubjectBox? = null
    private var previousSource: Long? = null
    private var stableSince: Long? = null
    private var qualitySince: Long? = null
    private var aligned = false
    fun evaluate(nowNs: Long, observation: Observation, reference: SubjectBox, expectedContext: ContextVersion): Guidance {
        require(nowNs >= 0)
        if (observation.context != expectedContext) { clearHistory();return Guidance(GuidanceState.STALE) }
        if (context != observation.context || target != reference) reset(observation.context, reference)
        if (observation.sourceNs < 0 || observation.sourceNs > nowNs || nowNs - observation.sourceNs >= ttlNs) {
            clearHistory(); return Guidance(GuidanceState.STALE)
        }
        if (observation.people == null || observation.people > 1) { clearHistory(); return Guidance(GuidanceState.AMBIGUOUS) }
        val box = observation.box
        if (observation.people != 1 || box == null) { clearHistory(); return Guidance(GuidanceState.MISSING) }
        val dx = reference.centerX - box.centerX; val dy = reference.centerY - box.centerY; val dh = reference.height - box.height
        val within = abs(dx) <= (if (aligned) .05 else .03) && abs(dy) <= (if (aligned) .05 else .03) && abs(dh) <= (if (aligned) .08 else .05)
        val last = previousSource
        val consecutive = last == null || observation.sourceNs > last && observation.sourceNs - last <= 150_000_000L
        if (!within || !consecutive) { stableSince = null;qualitySince = null }
        if (within && (last == null || observation.sourceNs > last)) stableSince = stableSince ?: observation.sourceNs
        val quality = within && observation.reliableFace && observation.eyesOpen && observation.clear
        if (!quality) qualitySince = null
        else if (last == null || observation.sourceNs > last) qualitySince = qualitySince ?: observation.sourceNs
        previousSource = observation.sourceNs
        aligned = within && stableSince?.let { observation.sourceNs - it >= 500_000_000L } == true
        return Guidance(if (aligned) GuidanceState.ALIGNED else GuidanceState.GUIDING, dx,dy,dh,
            Math.addExact(observation.sourceNs,ttlNs), aligned && qualitySince?.let { observation.sourceNs - it >= 500_000_000L } == true, observation.context)
    }
    fun current(nowNs: Long, previous: Guidance): Guidance = if (previous.context != context || previous.expiresAtNs == null || nowNs >= previous.expiresAtNs) {
        clearHistory(); Guidance(GuidanceState.STALE)
    } else previous
    fun invalidate() { context=null;target=null;clearHistory() }
    private fun reset(c: ContextVersion, t: SubjectBox) { context=c;target=t;clearHistory() }
    private fun clearHistory() { previousSource=null;stableSince=null;qualitySince=null;aligned=false }
}
