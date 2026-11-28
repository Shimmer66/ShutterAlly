package dev.aicamera.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CaptureCoordinatorTest {
    private class Clock(var ns: Long=0): NanoClock { override fun now()=ns }
    private val context=ContextVersion("camera-1",1,1)
    private fun request(id: String="r1", generation: Long=1, mode: TriggerMode=TriggerMode.AUTO, expires: Long=250_000_000L,
        version: ContextVersion=context, captureMode: CaptureMode=CaptureMode.SINGLE) = CaptureRequest(id,"c-$id",version,Recipe("v1"),mode,captureMode,
        if(mode==TriggerMode.AUTO) Eligibility(id,version,generation,0,expires) else null, if(captureMode==CaptureMode.GROUP) "group-1" else null)
    @Test fun `legally submitted result remains valid after cancellation and expiry`() {
        val clock=Clock();val actual=mutableListOf<SubmittedCapture>();val c=CaptureCoordinator(clock,CaptureDevice { actual+=it },context)
        val gen=c.arm();clock.ns=240_000_000L
        assertTrue(c.submit(request(generation=gen)) is Submission.Accepted)
        clock.ns=450_000_000L
        assertEquals("c-r1",c.cancel().inFlightCaptureId)
        assertNotNull(c.settle("c-r1"));assertEquals(1,actual.size)
    }
    @Test fun `cancel before submission prevents device call`() {
        val clock=Clock();var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context)
        val gen=c.arm();c.cancel()
        assertEquals(Submission.Rejected("NOT_ARMED"),c.submit(request(generation=gen)));assertEquals(0,calls)
    }
    @Test fun `deadline itself is expired`() {
        val clock=Clock();var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context)
        val gen=c.arm();clock.ns=250_000_000L
        assertEquals(Submission.Rejected("TOKEN_EXPIRED"),c.submit(request(generation=gen)));assertEquals(0,calls)
    }
    @Test fun `clock advance between validation and call is checked again`() {
        var ticks=0;val times=listOf(0L,0L,240_000_000L,250_000_000L)
        val clock=NanoClock { times[(ticks++).coerceAtMost(times.lastIndex)] }
        var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context);val gen=c.arm()
        assertEquals(Submission.Rejected("TOKEN_EXPIRED"),c.submit(request(generation=gen)));assertEquals(0,calls)
    }
    @Test fun `reference changes invalidate a token without losing in flight bytes`() {
        val clock=Clock();val c=CaptureCoordinator(clock,CaptureDevice {},context);val gen=c.arm()
        assertTrue(c.submit(request(generation=gen)) is Submission.Accepted)
        c.reconfigure(context.copy(referenceRevision=2))
        assertNotNull(c.settle("c-r1"))
        assertTrue(c.submit(request("r2",gen)) is Submission.Rejected)
    }
    @Test fun `same request cannot expose twice`() {
        val clock=Clock();var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context)
        val r=request(mode=TriggerMode.MANUAL)
        assertTrue(c.submit(r) is Submission.Accepted);c.settle(r.captureId)
        assertEquals(Submission.Rejected("REQUEST_ALREADY_CONSUMED"),c.submit(r));assertEquals(1,calls)
    }
    @Test fun `long lived token cannot authorize an old observation`() {
        val clock=Clock();var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context)
        val gen=c.arm();clock.ns=1_000_000_000L
        assertEquals(Submission.Rejected("SOURCE_STALE"),c.submit(request(generation=gen,expires=Long.MAX_VALUE)))
        assertNull(c.inFlightId());assertEquals(0,calls)
    }
    @Test fun `fresh observation cannot mint an excessively long token`() {
        var calls=0;val c=CaptureCoordinator(Clock(),CaptureDevice { calls++ },context)
        val gen=c.arm()
        assertEquals(Submission.Rejected("TOKEN_TTL_TOO_LONG"),c.submit(request(generation=gen,expires=250_000_001L)))
        assertEquals(0,calls);assertTrue(c.submit(request(generation=gen)) is Submission.Accepted);assertEquals(1,calls)
    }
    @Test fun `source age deadline cannot be extended by the caller`() {
        val clock=Clock();var calls=0;val c=CaptureCoordinator(clock,CaptureDevice { calls++ },context)
        val gen=c.arm();clock.ns=250_000_000L
        assertEquals(Submission.Rejected("SOURCE_STALE"),c.submit(request(generation=gen,expires=Long.MAX_VALUE)))
        assertEquals(0,calls)
    }
    @Test fun `capture identity cannot be reused and late completion cannot clear another capture`() {
        var calls=0;val c=CaptureCoordinator(Clock(),CaptureDevice { calls++ },context)
        val first=request("first",mode=TriggerMode.MANUAL)
        assertTrue(c.submit(first) is Submission.Accepted);assertNotNull(c.settle(first.captureId))
        assertEquals(Submission.Rejected("CAPTURE_ALREADY_CONSUMED"),c.submit(request("second",mode=TriggerMode.MANUAL).copy(captureId=first.captureId)))
        val next=request("second",mode=TriggerMode.MANUAL)
        assertTrue(c.submit(next) is Submission.Accepted)
        assertNull(c.settle(first.captureId));assertEquals(next.captureId,c.inFlightId())
        assertEquals(Submission.Busy,c.submit(request("third",mode=TriggerMode.MANUAL)));assertEquals(2,calls)
    }
    @Test fun `uncertain device submission still consumes capture identity`() {
        var calls=0;val c=CaptureCoordinator(Clock(),CaptureDevice { calls++;error("Uncertain") },context)
        val first=request("first",mode=TriggerMode.MANUAL)
        assertTrue(c.submit(first) is Submission.DeviceFailure);c.settle(first.captureId)
        assertEquals(Submission.Rejected("CAPTURE_ALREADY_CONSUMED"),c.submit(request("second",mode=TriggerMode.MANUAL).copy(captureId=first.captureId)))
        assertEquals(1,calls)
    }
    @Test fun `request and capture identities must not be blank`() {
        assertThrows(IllegalArgumentException::class.java) { request(mode=TriggerMode.MANUAL).copy(requestId=" ") }
        assertThrows(IllegalArgumentException::class.java) { request(mode=TriggerMode.MANUAL).copy(captureId="") }
    }
    @Test fun `manual takeover invalidates waiting auto token`() {
        val c=CaptureCoordinator(Clock(),CaptureDevice {},context);val gen=c.arm()
        val manual=request("manual",mode=TriggerMode.MANUAL)
        assertTrue(c.submit(manual) is Submission.Accepted);c.settle(manual.captureId)
        assertEquals(Submission.Rejected("NOT_ARMED"),c.submit(request(generation=gen)))
    }
    @Test fun `busy tap does not become an invisible queued capture`() {
        var calls=0;val c=CaptureCoordinator(Clock(),CaptureDevice { calls++ },context)
        c.submit(request("first",mode=TriggerMode.MANUAL))
        assertEquals(Submission.Busy,c.submit(request("second",mode=TriggerMode.MANUAL)))
        c.settle("c-first");assertNull(c.inFlightId());assertEquals(1,calls)
    }
    @Test fun `adapter uncertainty fails closed until explicit settlement`() {
        val c=CaptureCoordinator(Clock(),CaptureDevice { error("adapter failed after handing off") },context)
        assertTrue(c.submit(request(mode=TriggerMode.MANUAL)) is Submission.DeviceFailure)
        assertEquals(Submission.Busy,c.submit(request("second",mode=TriggerMode.MANUAL)))
        assertNotNull(c.settle("c-r1"))
    }
    @Test fun `arm timeout is distinct from source expiry`() {
        val clock=Clock();val c=CaptureCoordinator(clock,CaptureDevice {},context);val gen=c.arm();clock.ns=30_000_000_000L
        val token=Eligibility("r1",context,gen,clock.ns,clock.ns+250_000_000L)
        assertEquals(Submission.Rejected("ARM_TIMEOUT"),c.submit(request(generation=gen).copy(eligibility=token)))
    }
    @Test fun `publication of capture request and cancellation have one ordering`() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val clock=Clock()
        val c=CaptureCoordinator(clock,CaptureDevice { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) },context)
        val gen=c.arm();val executor=Executors.newFixedThreadPool(2)
        try {
            val submit=executor.submit<Submission> { c.submit(request(generation=gen)) }
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val cancel=executor.submit<CancellationReceipt> { c.cancel() }
            release.countDown()
            assertTrue(submit.get(5,TimeUnit.SECONDS) is Submission.Accepted)
            assertEquals("c-r1",cancel.get(5,TimeUnit.SECONDS).inFlightCaptureId)
        } finally { release.countDown();executor.shutdownNow() }
    }
}
