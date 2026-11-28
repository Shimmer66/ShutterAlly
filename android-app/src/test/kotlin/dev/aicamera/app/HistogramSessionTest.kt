package dev.aicamera.app

import dev.aicamera.core.PreviewHistogram
import org.junit.Assert.*
import org.junit.Test

class HistogramSessionTest {
    private val sample=PreviewHistogram(IntArray(64),0,0,1)
    @Test fun disablingClearsVisibleDataAndRejectsQueuedSample() {
        var displayed: PreviewHistogram?=null
        val queue=mutableListOf<()->Unit>()
        val session=HistogramSession { displayed=it }
        val consume=session.consumer({true},{queue+=it},{fail("unexpected error")})
        consume(sample);queue.removeAt(0)();assertSame(sample,displayed)
        consume(sample);session.invalidate();assertNull(displayed)
        queue.removeAt(0)();assertNull(displayed)
    }
    @Test fun oldFailureCannotDisableAReenabledHistogram() {
        var displayed: PreviewHistogram?=null;var failures=0
        val queue=mutableListOf<()->Unit>()
        val session=HistogramSession { displayed=it }
        val old=session.consumer({true},{queue+=it},{failures++})
        old(null)
        val fresh=session.consumer({true},{queue+=it},{failures++})
        fresh(sample);queue.forEach { it() }
        assertSame(sample,displayed);assertEquals(0,failures)
    }
    @Test fun inactiveCameraRejectsAnAlreadyQueuedResult() {
        var active=true;var displayed: PreviewHistogram?=null
        val queue=mutableListOf<()->Unit>()
        val consume=HistogramSession { displayed=it }.consumer({active},{queue+=it},{fail("stale error")})
        consume(sample);active=false;queue.single()();assertNull(displayed)
    }
}
