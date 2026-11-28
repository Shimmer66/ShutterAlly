package dev.aicamera.core

/** Owned by CoachingSession's serialization domain. No model inference or IO runs here. */
internal class CoachPolicy(
    private var context: ContextVersion, private var template: PoseTemplate,
    private var expression: ExpressionGoal, private val minimumConfidence: Double = .7
) {
    private val ttlNs=250_000_000L
    private val stableNs=500_000_000L
    private var demonstrated=false
    private var paused=false
    private var phaseOverride: CoachPhase?=null
    private var last: CoachingObservation?=null
    private var previousSource: Long?=null
    private var previousFrame: String?=null
    private val stableSince=mutableMapOf<String,Long>()
    private var qualitySince: Long?=null
    private val skipped=mutableSetOf<String>()
    private var expressionSkipped=false
    private var completedAtCapture: List<String> = emptyList()

    fun reset(c: ContextVersion,t: PoseTemplate,e: ExpressionGoal,keepSkips: Boolean=false) {
        context=c;template=t;expression=e;phaseOverride=null;paused=false
        last=null;completedAtCapture=emptyList();clearHistory()
        if(!keepSkips) { demonstrated=false;skipped.clear();expressionSkipped=false }
    }
    fun confirmDemonstration() { demonstrated=true }
    fun pause() { paused=true;phaseOverride=null;completedAtCapture=emptyList();last=null;clearHistory() }
    fun overridePhase(phase: CoachPhase) {
        paused=false
        last?.let { o -> completedAtCapture=template.steps.filter { it.id !in skipped && stableSince[it.id]?.let { since -> o.sourceNs-since>=stableNs }==true }.map { it.id } }
        phaseOverride=phase;last=null;clearHistory()
    }
    fun skipStep(id: String) { require(template.steps.any { it.id==id });skipped+=id }
    fun skipExpression() { expressionSkipped=true }
    fun requireExpression() { expressionSkipped=false }
    fun expressionIsSkipped() = expressionSkipped
    fun invalidateObservation() { last=null;clearHistory() }
    private fun clearHistory() { previousSource=null;previousFrame=null;stableSince.clear();qualitySince=null }
    private fun known(o: CoachingObservation,s: CoachSignal): Double? = o.signals[s]?.takeIf {
        it.visible && it.confidence>=minimumConfidence
    }?.value
    private fun qualityGood(o: CoachingObservation) = safety.all { (s,min) -> known(o,s)?.let { it>=min }==true }
    private fun fresh(now: Long,o: CoachingObservation) = o.sourceNs<=now && now-o.sourceNs<ttlNs

    fun observe(now: Long,input: CoachingObservation): CoachSnapshot {
        if(input.context!=context) return snapshot(now) // A late result cannot replace the new plan.
        if(paused || phaseOverride!=null) return snapshot(now)
        val o=input.copy(signals=input.signals.toMap())
        if(!fresh(now,o) || !o.clockMappingValid || o.people!=1 || o.peopleConfidence<minimumConfidence || o.subjectTrackId==null) {
            last=o;clearHistory();return snapshot(now)
        }
        val previous=previousSource
        if(previous!=null && (o.sourceNs<=previous || o.frameId==previousFrame)) {
            // Never let repeated/out-of-order work count as another stable frame.
            if((o.sourceNs==previous || o.frameId==previousFrame) && o!=last) { last=null;clearHistory() }
            return snapshot(now)
        }
        if(previous!=null && o.sourceNs-previous>150_000_000L) { stableSince.clear();qualitySince=null }
        for(step in template.steps) {
            if(step.id in skipped) continue
            val within=known(o,step.signal)?.let { it in step.minimum..step.maximum }==true
            if(within) stableSince.putIfAbsent(step.id,o.sourceNs) else stableSince.remove(step.id)
        }
        if(qualityGood(o)) { if(qualitySince==null) qualitySince=o.sourceNs } else qualitySince=null
        last=o;previousSource=o.sourceNs;previousFrame=o.frameId
        return snapshot(now)
    }

    fun snapshot(now: Long): CoachSnapshot {
        require(now>=0)
        val o=last
        val completed=if(phaseOverride!=null) completedAtCapture else template.steps.filter { step -> step.id !in skipped && o!=null && stableSince[step.id]?.let { o.sourceNs-it>=stableNs }==true }.map { it.id }
        fun result(phase: CoachPhase,reason: String,cue: CoachCue?,unknown: List<CoachSignal> = emptyList(),eligible: Boolean=false) =
            CoachSnapshot(context,template.id,expression,phase,reason,cue,completed,skipped.toSet(),unknown,o?.sourceNs,
                o?.let { Math.addExact(it.sourceNs,ttlNs) },eligible,expressionSkipped=expressionSkipped)
        fun cue(key: String,actor: CoachActor,text: String,ref: CueReference = CueReference.NONE) = CoachCue("${context.cameraSessionId}:${context.referenceRevision}:${context.transformRevision}:${context.coachRevision}:$key",actor,ref,text)
        if(paused) return result(CoachPhase.PAUSED,"CANCELED",null)
        phaseOverride?.let { return result(it,it.name,if(it==CoachPhase.CAPTURED) cue("captured",CoachActor.PHOTOGRAPHER,"已拍到") else null) }
        if(!demonstrated) return result(CoachPhase.DEMONSTRATION,"SHOW_DEMONSTRATION",cue("demo",CoachActor.SUBJECT,template.steps.first().instruction))
        if(o==null) return result(CoachPhase.WAITING,"NO_OBSERVATION",cue("no-observation",CoachActor.PHOTOGRAPHER,"等待画面"))
        if(!fresh(now,o)) { clearHistory();return result(CoachPhase.WAITING,"STALE",null) }
        if(!o.clockMappingValid) return result(CoachPhase.WAITING,"CLOCK_UNKNOWN",cue("clock",CoachActor.PHOTOGRAPHER,"请手动拍摄"))
        if(o.people!=1 || o.peopleConfidence<minimumConfidence) return result(CoachPhase.WAITING,"SUBJECT_AMBIGUOUS",cue("people",CoachActor.PHOTOGRAPHER,"调整取景"))
        if(o.subjectTrackId==null) return result(CoachPhase.WAITING,"SUBJECT_UNKNOWN",cue("subject",CoachActor.PHOTOGRAPHER,"等待人物"))
        val unfinished=template.steps.firstOrNull { it.id !in skipped && it.id !in completed }
        if(unfinished!=null) {
            if(known(o,unfinished.signal)==null) return result(CoachPhase.WAITING,"POSE_UNKNOWN",cue("unknown-${unfinished.id}",CoachActor.PHOTOGRAPHER,"调整取景"),listOf(unfinished.signal))
            return result(CoachPhase.BODY,"ADJUST_BODY",cue(unfinished.id,CoachActor.SUBJECT,unfinished.instruction,CueReference.SUBJECT_BODY))
        }
        if(!expressionSkipped && expression==ExpressionGoal.GENTLE_SMILE) {
            val smile=known(o,CoachSignal.SMILE)
            if(smile==null) return result(CoachPhase.WAITING,"EXPRESSION_UNKNOWN",cue("smile-unknown",CoachActor.PHOTOGRAPHER,"等待表情"),listOf(CoachSignal.SMILE))
            if(smile<.35) return result(CoachPhase.EXPRESSION,"TRY_GENTLE_SMILE",cue("smile",CoachActor.SUBJECT,"提醒对方轻轻微笑"))
        }
        val unknown=safety.keys.filter { known(o,it)==null }
        if(unknown.isNotEmpty()) return result(CoachPhase.WAITING,"QUALITY_UNKNOWN",cue("quality-unknown",CoachActor.PHOTOGRAPHER,"暂不可判断"),unknown)
        if(!qualityGood(o)) {
            val key=safety.entries.first { (s,min) -> known(o,s)!!<min }.key
            val actor=if(key==CoachSignal.EYES_OPEN) CoachActor.SUBJECT else CoachActor.PHOTOGRAPHER
            val text=when(key) {
                CoachSignal.EYES_OPEN -> "提醒对方自然睁眼"
                CoachSignal.FRAMING_READY -> "调整取景"
                CoachSignal.MOTION_STABLE -> "稳住手机"
                else -> "调整取景"
            }
            return result(CoachPhase.EXPRESSION,"QUALITY_NOT_READY",cue("quality-$key",actor,text))
        }
        if(qualitySince?.let { o.sourceNs-it>=stableNs }!=true) return result(CoachPhase.EXPRESSION,"WAIT_STABLE_QUALITY",cue("steady",CoachActor.SUBJECT,"请对方保持一下"))
        if(!o.automaticProfileValidated) return result(CoachPhase.READY,"AUTO_PROFILE_UNVALIDATED",cue("unvalidated",CoachActor.PHOTOGRAPHER,"请手动拍摄"))
        return result(CoachPhase.READY,"READY",cue("ready",CoachActor.PHOTOGRAPHER,"可以拍了"),eligible=true)
    }
    companion object {
        private val safety=linkedMapOf(CoachSignal.FACE_RELIABLE to .8,CoachSignal.EYES_OPEN to .6,
            CoachSignal.IMAGE_CLEAR to .6,CoachSignal.MOTION_STABLE to .6,CoachSignal.FRAMING_READY to .5)
    }
}
