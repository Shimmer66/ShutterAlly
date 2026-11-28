package dev.aicamera.core

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assertions.*

class GuidanceTest {
    private val context=ContextVersion("camera",1,1)
    private val box=SubjectBox(.5,.5,.7)
    private fun observation(t: Long, clear: Boolean=true, version: ContextVersion=context)=Observation(version,t,box,1,true,true,clear)
    @Test fun `six fresh observations yield stable body and quality`() {
        val engine=GuidanceEngine();var result=Guidance(GuidanceState.STALE)
        repeat(6) { val t=it*100_000_000L;result=engine.evaluate(t,observation(t),box,context) }
        assertEquals(GuidanceState.ALIGNED,result.state);assertTrue(result.automaticEligible)
    }
    @Test fun `expired result is removed even with no new model callback`() {
        val engine=GuidanceEngine();var result=Guidance(GuidanceState.STALE)
        repeat(6) { val t=it*100_000_000L;result=engine.evaluate(t,observation(t),box,context) }
        assertEquals(GuidanceState.STALE,engine.current(750_000_000L,result).state)
    }
    @Test fun `a long sampling gap cannot count as stable time`() {
        val e=GuidanceEngine();e.evaluate(0,observation(0),box,context)
        val result=e.evaluate(600_000_000L,observation(600_000_000L),box,context)
        assertFalse(result.automaticEligible);assertEquals(GuidanceState.GUIDING,result.state)
    }
    @Test fun `quality must be continuously good not only on the final frame`() {
        val e=GuidanceEngine();repeat(5) { val t=it*100_000_000L;e.evaluate(t,observation(t,clear=false),box,context) }
        val result=e.evaluate(500_000_000L,observation(500_000_000L),box,context)
        assertEquals(GuidanceState.ALIGNED,result.state);assertFalse(result.automaticEligible)
    }
    @Test fun `reference revision discards accumulated history`() {
        val e=GuidanceEngine();repeat(6) { val t=it*100_000_000L;e.evaluate(t,observation(t),box,context) }
        assertFalse(e.evaluate(600_000_000L,observation(600_000_000L,version=context.copy(referenceRevision=2)),box,context.copy(referenceRevision=2)).automaticEligible)
    }
    @Test fun `unknown or multiple people do not produce aligned`() {
        val e=GuidanceEngine()
        assertEquals(GuidanceState.AMBIGUOUS,e.evaluate(0,observation(0).copy(people=null),box,context).state)
        assertEquals(GuidanceState.AMBIGUOUS,e.evaluate(0,observation(0).copy(people=2),box,context).state)
    }
    @Test fun `late old context cannot replace the active reference`() {
        val e=GuidanceEngine();val next=context.copy(referenceRevision=2)
        assertEquals(GuidanceState.STALE,e.evaluate(0,observation(0),box,next).state)
    }
    @Test fun `explicit invalidation clears old visible alignment without a new frame`() {
        val e=GuidanceEngine();var last=Guidance(GuidanceState.STALE)
        repeat(6) { val t=it*100_000_000L;last=e.evaluate(t,observation(t),box,context) }
        e.invalidate();assertEquals(GuidanceState.STALE,e.current(510_000_000L,last).state)
    }
    @Test fun `replaying one source frame does not accumulate stability`() {
        val e=GuidanceEngine();repeat(5) { e.evaluate(it*40_000_000L,observation(0),box,context) }
        assertFalse(e.evaluate(200_000_000L,observation(0),box,context).automaticEligible)
    }
}
