package dev.aicamera.core

/** Runtime reservations and full-pixel ownership are separate resources. */
class CapacityLedger(private val capacity: Int = 3) {
    enum class Phase { RESERVED, SUBMITTED, DURABLE, PROCESSING }
    data class Snapshot(val phases: Map<String, Phase>, val activePixelTicket: String?, val capacity: Int) {
        val used: Int get() = phases.size
        val free: Int get() = capacity - used
    }
    private val lock = Any()
    private val tickets = linkedMapOf<String, Phase>()
    private var pixelOwner: String? = null
    init { require(capacity > 0) }
    fun reserve(ids: List<String>): Boolean = synchronized(lock) {
        require(ids.isNotEmpty() && ids.toSet().size == ids.size && ids.none { it in tickets })
        if (tickets.size + ids.size > capacity) false else { ids.forEach { tickets[it] = Phase.RESERVED }; true }
    }
    private fun transition(id: String, from: Phase, to: Phase) {
        check(tickets[id] == from) { "Invalid ticket transition $id: ${tickets[id]} -> $to" }; tickets[id] = to
    }
    fun submitted(id: String) = synchronized(lock) { transition(id, Phase.RESERVED, Phase.SUBMITTED) }
    fun durable(id: String) = synchronized(lock) { transition(id, Phase.SUBMITTED, Phase.DURABLE) }
    fun beginPixels(id: String): Boolean = synchronized(lock) {
        check(tickets[id] == Phase.DURABLE)
        if (pixelOwner != null) false else { transition(id, Phase.DURABLE, Phase.PROCESSING); pixelOwner = id; true }
    }
    fun finishPixels(id: String) = synchronized(lock) {
        check(pixelOwner == id && tickets[id] == Phase.PROCESSING)
        pixelOwner = null; tickets.remove(id); Unit
    }
    fun releaseUnused(ids: Collection<String>) = synchronized(lock) {
        ids.filter { tickets[it] == Phase.RESERVED }.forEach { tickets.remove(it) }
    }
    /** Adapter completion/quiescence is required. Cancellation alone must never call this. */
    fun failSubmittedAndQuiesced(id: String) = synchronized(lock) {
        check(tickets[id] == Phase.SUBMITTED); tickets.remove(id); Unit
    }
    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(tickets.toMap(), pixelOwner, capacity) }
}

enum class GroupCaptureState { COLLECTING, STOPPING, SEALED }
enum class GroupResult { COMPLETE, PARTIAL, EMPTY }
data class GroupMember(val index: Int, val ticketId: String, val captureId: String, val groupId: String,
    val context: ContextVersion, val recipe: Recipe, val mode: TriggerMode) {
    fun request(requestId: String, token: Eligibility? = null) = CaptureRequest(requestId,captureId,context,recipe,mode,CaptureMode.GROUP,token,groupId)
}
data class GroupSnapshot(val id: String, val requested: Int, val state: GroupCaptureState, val submitted: Int,
    val durable: Int, val failed: Int, val resultRevision: Int, val inFlight: GroupMember?, val reason: String?) {
    val result get() = when { durable >= requested -> GroupResult.COMPLETE; durable > 0 -> GroupResult.PARTIAL; else -> GroupResult.EMPTY }
}
class GroupCoordinator(val ledger: CapacityLedger) {
    private data class Group(val id: String, val count: Int, val members: List<GroupMember>, var state: GroupCaptureState = GroupCaptureState.COLLECTING,
        var submitted: Int = 0, var durable: Int = 0, var failed: Int = 0, var revision: Int = 0,
        var inFlight: GroupMember? = null, var reason: String? = null, val durableIds: MutableSet<String> = mutableSetOf(), val failedIds: MutableSet<String> = mutableSetOf())
    private val lock = Any()
    private val groups = mutableMapOf<String, Group>()
    fun begin(id: String, count: Int, context: ContextVersion, recipe: Recipe, mode: TriggerMode=TriggerMode.MANUAL): GroupSnapshot? = synchronized(lock) {
        require(id.isNotBlank() && count in 1..3 && id !in groups)
        check(groups.values.none { it.state != GroupCaptureState.SEALED }) { "An active group already exists" }
        val members = (0 until count).map { GroupMember(it, "$id-ticket-$it", "$id-capture-$it",id,context,recipe,mode) }
        if (!ledger.reserve(members.map { it.ticketId })) return@synchronized null
        val group = Group(id, count, members); groups[id] = group; snapshot(group)
    }
    fun next(id: String): GroupMember? = synchronized(lock) {
        val g = groups.getValue(id)
        if (g.state != GroupCaptureState.COLLECTING || g.inFlight != null || g.submitted >= g.count) return@synchronized null
        val member = g.members[g.submitted]
        ledger.submitted(member.ticketId); g.submitted++; g.inFlight = member; member
    }
    fun stop(id: String, reason: String): GroupSnapshot = synchronized(lock) {
        val g = groups.getValue(id)
        if (g.state != GroupCaptureState.SEALED) {
            g.state = GroupCaptureState.STOPPING; g.reason = reason
            ledger.releaseUnused(g.members.map { it.ticketId }); sealIfReady(g)
        }
        snapshot(g)
    }
    fun bytesDurable(id: String, member: GroupMember): GroupSnapshot = synchronized(lock) {
        val g = groups.getValue(id); check(g.inFlight == member)
        ledger.durable(member.ticketId); g.durableIds += member.captureId; g.durable++; g.revision++; g.inFlight = null
        if (g.submitted == g.count) { g.state = GroupCaptureState.STOPPING; g.reason = "COMPLETE" }
        sealIfReady(g); snapshot(g)
    }
    fun failAndQuiesced(id: String, member: GroupMember): GroupSnapshot = synchronized(lock) {
        val g = groups.getValue(id); check(g.inFlight == member)
        ledger.failSubmittedAndQuiesced(member.ticketId); g.failedIds += member.captureId; g.failed++; g.inFlight = null
        g.state = GroupCaptureState.STOPPING; g.reason = "FAILURE"
        ledger.releaseUnused(g.members.map { it.ticketId }); sealIfReady(g); snapshot(g)
    }
    fun recoverAsset(id: String, captureId: String): GroupSnapshot = synchronized(lock) {
        val g = groups.getValue(id); check(g.state == GroupCaptureState.SEALED)
        require(captureId in g.members.take(g.submitted).map { it.captureId })
        if (g.durableIds.add(captureId)) { g.durable++; g.revision++; if(g.failedIds.remove(captureId)) g.failed-- }
        snapshot(g)
    }
    fun get(id: String): GroupSnapshot = synchronized(lock) { snapshot(groups.getValue(id)) }
    private fun sealIfReady(g: Group) { if (g.state == GroupCaptureState.STOPPING && g.inFlight == null) g.state = GroupCaptureState.SEALED }
    private fun snapshot(g: Group) = GroupSnapshot(g.id,g.count,g.state,g.submitted,g.durable,g.failed,g.revision,g.inFlight,g.reason)
}
