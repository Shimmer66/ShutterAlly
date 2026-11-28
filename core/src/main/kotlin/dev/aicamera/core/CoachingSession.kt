package dev.aicamera.core

/** Serializes plan changes, observations and the actual capture call in one domain. */
class CoachingSession(
    private val clock: NanoClock,
    device: CaptureDevice,
    initialContext: ContextVersion,
    templateId: String = "natural-turn",
    private val shot: ShotType = ShotType.HALF_BODY,
    expression: ExpressionGoal = ExpressionGoal.NEUTRAL
) {
    private val lock = Any()
    private var context = initialContext.copy(coachRevision = Math.addExact(initialContext.coachRevision, 1))
    private var template = PoseCatalog.get(templateId)
    private var expressionGoal = expression
    private val capture = CaptureCoordinator(clock, device, context)
    private val policy = CoachPolicy(context, template, expression)
    private var autoGeneration: Long? = null
    private var armedAt = 0L
    private var track: String? = null
    private var modelProfile: Pair<String, Boolean>? = null
    private var latestObservation: CoachingObservation? = null

    init {
        require(shot in template.shots)
    }

    private fun currentState(now: Long = clock.now()): CoachSnapshot {
        if (autoGeneration != null && capture.inFlightId() == null && now - armedAt >= 30_000_000_000L) {
            capture.cancel()
            autoGeneration = null
        }
        return policy.snapshot(now).copy(autoArmed = autoGeneration != null)
    }

    private fun revisePlan(cameraContext: ContextVersion = context, keepSkips: Boolean = false) {
        val next = cameraContext.copy(coachRevision = Math.addExact(context.coachRevision, 1))
        context = next
        capture.reconfigure(next)
        autoGeneration = null
        latestObservation = null
        policy.reset(next, template, expressionGoal, keepSkips)
    }

    fun snapshot(): CoachSnapshot = synchronized(lock) { currentState() }

    fun confirmDemonstration(): CoachSnapshot = synchronized(lock) {
        policy.confirmDemonstration()
        currentState()
    }

    fun select(templateId: String, expression: ExpressionGoal? = null): CoachSnapshot = synchronized(lock) {
        val next = PoseCatalog.get(templateId)
        require(shot in next.shots)
        template = next
        expressionGoal = expression ?: expressionGoal
        revisePlan()
        currentState()
    }

    fun setExpression(goal: ExpressionGoal): CoachSnapshot = synchronized(lock) {
        if (expressionGoal != goal || policy.expressionIsSkipped()) {
            expressionGoal = goal
            revisePlan(keepSkips = true)
            policy.requireExpression()
        }
        currentState()
    }

    fun skipStep(id: String): CoachSnapshot = synchronized(lock) {
        require(template.steps.any { it.id == id })
        revisePlan(keepSkips = true)
        policy.skipStep(id)
        currentState()
    }

    fun skipExpression(): CoachSnapshot = synchronized(lock) {
        revisePlan(keepSkips = true)
        policy.skipExpression()
        currentState()
    }

    fun cancel(): CoachSnapshot = synchronized(lock) {
        revisePlan(keepSkips = true)
        policy.pause()
        currentState()
    }

    fun reconfigure(cameraContext: ContextVersion): CoachSnapshot = synchronized(lock) {
        revisePlan(cameraContext)
        track = null
        modelProfile = null
        currentState()
    }

    fun subjectChanged(): CoachSnapshot = synchronized(lock) {
        track = null
        revisePlan()
        currentState().copy(reason = "SUBJECT_CHANGED")
    }

    fun observe(observation: CoachingObservation): CoachSnapshot = synchronized(lock) {
        val now = clock.now()
        val state = currentState(now)
        if (observation.context != context || state.phase in terminalPhases) return@synchronized state

        // Keep this watermark even when the quality/stability history is cleared.
        // Otherwise late model/track results could invalidate a newer plan or replace an ambiguity.
        latestObservation?.let { previous ->
            if (observation.sourceNs < previous.sourceNs) return@synchronized state
            if (observation.sourceNs == previous.sourceNs || observation.frameId == previous.frameId) {
                if (observation != previous) policy.invalidateObservation()
                return@synchronized currentState(now)
            }
        }
        if (observation.sourceNs <= now) {
            latestObservation = observation.copy(signals = observation.signals.toMap())
        }

        val fresh = observation.sourceNs <= now && now - observation.sourceNs < 250_000_000L
        if (fresh && observation.people == 1 && observation.peopleConfidence >= .7 && observation.subjectTrackId != null) {
            val incomingProfile = observation.modelVersion to observation.automaticProfileValidated
            if (modelProfile != null && modelProfile != incomingProfile) {
                modelProfile = incomingProfile
                revisePlan()
                return@synchronized currentState(now).copy(reason = "MODEL_CHANGED")
            }
            modelProfile = incomingProfile
            if (track != null && track != observation.subjectTrackId) {
                track = null
                revisePlan()
                return@synchronized currentState(now).copy(reason = "SUBJECT_CHANGED")
            }
            track = observation.subjectTrackId
        }
        policy.observe(now, observation)
        currentState(now)
    }

    fun arm(): CoachSnapshot = synchronized(lock) {
        check(policy.snapshot(clock.now()).phase !in setOf(CoachPhase.PAUSED, CoachPhase.CAPTURED)) {
            "Choose a pose before re-arming"
        }
        autoGeneration = capture.arm()
        armedAt = clock.now()
        currentState()
    }

    fun captureAutomatically(requestId: String, captureId: String, recipe: Recipe): Submission = synchronized(lock) {
        val state = currentState()
        val generation = autoGeneration ?: return@synchronized Submission.Rejected("NOT_ARMED")
        if (!state.automaticEligible) return@synchronized Submission.Rejected("COACH_NOT_READY")
        val token = Eligibility(requestId, context, generation, state.sourceNs!!, state.expiresAtNs!!)
        submitted(capture.submit(CaptureRequest(requestId, captureId, context, recipe, TriggerMode.AUTO, eligibility = token)))
    }

    fun captureManually(requestId: String, captureId: String, recipe: Recipe): Submission = synchronized(lock) {
        autoGeneration = null
        submitted(capture.submit(CaptureRequest(requestId, captureId, context, recipe)))
    }

    private fun submitted(result: Submission): Submission {
        if (result is Submission.Accepted || result is Submission.DeviceFailure) {
            policy.overridePhase(CoachPhase.CAPTURING)
            autoGeneration = null
        }
        return result
    }

    /** Call after bytes are persisted or terminal failure/quiescence is confirmed. */
    fun settle(captureId: String, bytesDurable: Boolean = true): SubmittedCapture? = synchronized(lock) {
        val record = capture.settle(captureId)
        if (record != null && record.request.context == context) {
            if (bytesDurable) policy.overridePhase(CoachPhase.CAPTURED) else policy.pause()
        }
        record
    }

    fun inFlightId(): String? = synchronized(lock) { capture.inFlightId() }

    private companion object {
        val terminalPhases = setOf(CoachPhase.PAUSED, CoachPhase.CAPTURING, CoachPhase.CAPTURED)
    }
}
