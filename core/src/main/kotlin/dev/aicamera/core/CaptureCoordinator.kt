package dev.aicamera.core

/** One serialization domain for authorization, invalidation and the actual device call. No slow IO belongs here. */
class CaptureCoordinator(private val clock: NanoClock, private val device: CaptureDevice, initialContext: ContextVersion) {
    private companion object { const val MAX_SOURCE_AGE_NS = 250_000_000L }
    private val fence = Any()
    private var current = initialContext
    private var generation = 0L
    private var armed = false
    private var armDeadline = 0L
    private var autoSubmitted = false
    private var cooldownUntil = 0L
    private var inFlight: SubmittedCapture? = null
    private val consumed = mutableSetOf<String>()
    private val consumedCaptures = mutableSetOf<String>()

    fun arm(): Long = synchronized(fence) {
        check(inFlight == null) { "Capture in flight" }
        check(clock.now() >= cooldownUntil) { "Automatic capture cooling down" }
        generation++; armed = true; autoSubmitted = false
        armDeadline = Math.addExact(clock.now(), 30_000_000_000L)
        generation
    }
    fun cancel(): CancellationReceipt = synchronized(fence) {
        generation++; armed = false
        CancellationReceipt(generation, inFlight?.request?.captureId)
    }
    fun reconfigure(context: ContextVersion) = synchronized(fence) {
        current = context; generation++; armed = false
        // The old legitimate in-flight result is deliberately retained.
    }
    fun submit(request: CaptureRequest): Submission = synchronized(fence) {
        if (request.mode == TriggerMode.MANUAL) { generation++; armed = false }
        if (inFlight != null) return@synchronized Submission.Busy
        if (request.requestId in consumed) return@synchronized Submission.Rejected("REQUEST_ALREADY_CONSUMED")
        if (request.captureId in consumedCaptures) return@synchronized Submission.Rejected("CAPTURE_ALREADY_CONSUMED")
        if (request.context != current) return@synchronized Submission.Rejected("CONTEXT_CHANGED")
        val validated = clock.now()
        if (request.mode == TriggerMode.AUTO) {
            val token = request.eligibility ?: return@synchronized Submission.Rejected("TOKEN_REQUIRED")
            val reason = invalid(token, request, validated)
            if (reason != null) return@synchronized Submission.Rejected(reason)
        }
        val submitted = clock.now()
        if (request.mode == TriggerMode.AUTO) {
            val reason = invalid(request.eligibility!!, request, submitted)
            if (reason != null) return@synchronized Submission.Rejected(reason)
        }
        val record = SubmittedCapture(request, SubmitDecision(request.requestId, request.captureId, validated, submitted,
            if (request.mode == TriggerMode.AUTO) generation else null, current))
        consumed += request.requestId
        consumedCaptures += request.captureId
        inFlight = record
        if (request.mode == TriggerMode.AUTO) autoSubmitted = true
        try { device.submit(record); Submission.Accepted(record) }
        catch (failure: Exception) {
            // A throwing adapter may have submitted to hardware: fail closed until explicitly settled.
            Submission.DeviceFailure(failure.message ?: failure.javaClass.simpleName)
        }
    }
    private fun invalid(token: Eligibility, request: CaptureRequest, now: Long): String? = when {
        !armed || token.armGeneration != generation -> "NOT_ARMED"
        token.requestId != request.requestId -> "TOKEN_REQUEST_MISMATCH"
        token.context != current || request.context != current -> "CONTEXT_CHANGED"
        token.sourceNs > now -> "FUTURE_SOURCE"
        now >= token.expiresAtNs -> "TOKEN_EXPIRED" // Half-open validity: expiresAt itself is invalid.
        now - token.sourceNs >= MAX_SOURCE_AGE_NS -> "SOURCE_STALE"
        token.expiresAtNs - token.sourceNs > MAX_SOURCE_AGE_NS -> "TOKEN_TTL_TOO_LONG"
        !autoSubmitted && now >= armDeadline -> "ARM_TIMEOUT"
        else -> null
    }
    /** Call only after the adapter has persisted bytes or confirmed failure/quiescence. */
    fun settle(captureId: String): SubmittedCapture? = synchronized(fence) {
        val record = inFlight ?: return@synchronized null
        if (record.request.captureId != captureId) return@synchronized null
        inFlight = null
        if (record.request.mode == TriggerMode.AUTO && record.request.captureMode == CaptureMode.SINGLE) finishAutomaticLocked()
        record
    }
    fun finishGroup() = synchronized(fence) { finishAutomaticLocked() }
    private fun finishAutomaticLocked() {
        armed = false; generation++
        cooldownUntil = Math.addExact(clock.now(), 2_000_000_000L)
    }
    fun inFlightId(): String? = synchronized(fence) { inFlight?.request?.captureId }
}
