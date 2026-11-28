package dev.aicamera.app

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

class CaptureOptionSubmissionTest {
    @Test fun optionalFailureRetriesWithoutOverrideAndOnlyCompletesAfterRetry() {
        val requests=mutableListOf<Boolean>();val replies=mutableListOf<(Throwable?)->Unit>()
        var dropped=false;var completions=0
        val operation=CaptureOptionSubmission({true},{ optional,reply -> requests+=optional;replies+=reply },
            { dropped=true },{true},{ assertNull(it);completions++ })
        operation.start(true);replies[0](IllegalStateException())
        assertTrue(dropped);assertEquals(listOf(true,false),requests);assertEquals(0,completions)
        replies[0](null);assertEquals(0,completions)
        replies[1](null);replies[1](TimeoutException());assertEquals(1,completions)
    }
    @Test fun failedRetryIsReportedOnceWithoutLooping() {
        val replies=mutableListOf<(Throwable?)->Unit>();val failures=mutableListOf<Throwable?>()
        val error=IllegalStateException()
        CaptureOptionSubmission({true},{ _,reply -> replies+=reply },{},{true},{failures+=it}).start(true)
        replies[0](TimeoutException());replies[1](error)
        assertEquals(2,replies.size);assertEquals(listOf(error),failures)
    }
    @Test fun staleSessionCannotRetryOrFinish() {
        var active=true;var dropped=false;var finished=false
        lateinit var reply: (Throwable?)->Unit
        CaptureOptionSubmission({active},{ _,callback -> reply=callback },{dropped=true},{true},{finished=true}).start(true)
        active=false;reply(TimeoutException())
        assertFalse(dropped);assertFalse(finished)
    }
    @Test fun cancellationIsNotTreatedAsUnsupportedHardware() {
        var drops=0;var sends=0;var failure: Throwable?=null
        CaptureOptionSubmission({true},{ _,reply -> sends++;reply(CancellationException()) },{drops++},
            {it !is CancellationException},{failure=it}).start(true)
        assertEquals(1,sends);assertEquals(0,drops);assertTrue(failure is CancellationException)
    }
}
