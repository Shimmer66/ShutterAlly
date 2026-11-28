package dev.aicamera.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class GroupCoordinatorTest {
    private val context=ContextVersion("camera",1,1)
    private val recipe=Recipe("r1")
    @Test fun `cancel with a submitted member refunds only unused reservations`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger)
        groups.begin("g",3,context,recipe);val first=groups.next("g")!!
        assertEquals(0,ledger.snapshot().free)
        assertEquals(GroupCaptureState.STOPPING,groups.stop("g","CANCEL").state)
        assertEquals(2,ledger.snapshot().free)
        assertEquals(CapacityLedger.Phase.SUBMITTED,ledger.snapshot().phases[first.ticketId])
        val done=groups.bytesDurable("g",first)
        assertEquals(GroupCaptureState.SEALED,done.state);assertEquals(GroupResult.PARTIAL,done.result)
        assertTrue(ledger.beginPixels(first.ticketId));ledger.finishPixels(first.ticketId)
        assertEquals(3,ledger.snapshot().free);assertNull(groups.next("g"))
    }
    @Test fun `cancel before first photo seals empty and returns all capacity`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger);groups.begin("g",3,context,recipe)
        val end=groups.stop("g","BACKGROUND")
        assertEquals(GroupCaptureState.SEALED,end.state);assertEquals(GroupResult.EMPTY,end.result);assertEquals(3,ledger.snapshot().free)
    }
    @Test fun `whole groups reserve atomically`() {
        val ledger=CapacityLedger();assertTrue(ledger.reserve(listOf("existing")))
        val groups=GroupCoordinator(ledger);assertNull(groups.begin("g",3,context,recipe));assertEquals(1,ledger.snapshot().used)
    }
    @Test fun `normal full group seals without holding pixel ownership for pending selection`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger);groups.begin("g",3,context,recipe)
        repeat(3) { val member=groups.next("g")!!;groups.bytesDurable("g",member);assertTrue(ledger.beginPixels(member.ticketId));ledger.finishPixels(member.ticketId) }
        assertEquals(GroupResult.COMPLETE,groups.get("g").result);assertEquals(GroupCaptureState.SEALED,groups.get("g").state)
        assertEquals(3,ledger.snapshot().free)
    }
    @Test fun `a group failure stops later members and late asset is adopted once`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger);groups.begin("g",3,context,recipe);val first=groups.next("g")!!
        groups.failAndQuiesced("g",first)
        assertEquals(3,ledger.snapshot().free);assertNull(groups.next("g"))
        assertEquals(1,groups.recoverAsset("g",first.captureId).durable)
        assertEquals(1,groups.recoverAsset("g",first.captureId).durable)
        assertEquals(0,groups.get("g").failed)
    }
    @Test fun `already durable asset is not double counted on recovery`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger);groups.begin("g",1,context,recipe);val member=groups.next("g")!!
        groups.bytesDurable("g",member)
        assertEquals(1,groups.recoverAsset("g",member.captureId).durable)
    }
    @Test fun `full pixel slot remains exclusive across photos`() {
        val ledger=CapacityLedger();ledger.reserve(listOf("a","b"));ledger.submitted("a");ledger.submitted("b");ledger.durable("a");ledger.durable("b")
        assertTrue(ledger.beginPixels("a"));assertFalse(ledger.beginPixels("b"))
        ledger.finishPixels("a");assertTrue(ledger.beginPixels("b"));ledger.finishPixels("b")
        assertEquals(3,ledger.snapshot().free)
    }
    @Test fun `group members preserve the accepted context and recipe`() {
        val groups=GroupCoordinator(CapacityLedger());groups.begin("g",2,context,recipe)
        val member=groups.next("g")!!;val request=member.request("request1")
        assertEquals(context,request.context);assertEquals(recipe,request.recipe);assertEquals("g",request.groupId)
    }
    @Test fun `repeated canceled groups do not leak tickets`() {
        val ledger=CapacityLedger();val groups=GroupCoordinator(ledger)
        repeat(100) { val id="g$it";groups.begin(id,3,context,recipe);groups.stop(id,"CANCEL");assertEquals(3,ledger.snapshot().free) }
    }
}
