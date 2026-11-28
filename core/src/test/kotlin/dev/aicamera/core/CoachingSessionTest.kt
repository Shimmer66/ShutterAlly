package dev.aicamera.core

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CoachingSessionTest {
    private class Clock(var ns: Long=0): NanoClock { override fun now()=ns }
    private val initial=ContextVersion("camera",1,1)
    private val recipe=Recipe("r1")
    private fun frame(c: CoachingSession,t: Long,eye: Double=1.0,smile: Double=.6,track: String="subject-1") =
        CoachingObservation(c.snapshot().context,"frame-$t",t,1,1.0,track,
            mapOf(CoachSignal.SHOULDER_TURN_DEG to SignalValue(25.0,1.0),CoachSignal.HEAD_YAW_DEG to SignalValue(0.0,1.0),
                CoachSignal.LEFT_ELBOW_DEG to SignalValue(130.0,1.0),CoachSignal.SMILE to SignalValue(smile,1.0))+
                listOf(CoachSignal.FACE_RELIABLE,CoachSignal.IMAGE_CLEAR,CoachSignal.MOTION_STABLE,CoachSignal.FRAMING_READY).associateWith { SignalValue(1.0,1.0) }+
                (CoachSignal.EYES_OPEN to SignalValue(eye,1.0)),"TEST_STRUCTURED_VALUES",true,automaticProfileValidated=true)
    private fun ready(c: CoachingSession,clock: Clock) {
        c.confirmDemonstration()
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns)) }
        assertTrue(c.snapshot().automaticEligible)
    }
    @Test fun `neutral expression does not require a smile`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial)
        c.confirmDemonstration()
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns,smile=0.0)) }
        assertEquals(CoachPhase.READY,c.snapshot().phase)
    }
    @Test fun `smile is explicit and does not need an extra half second freeze`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial,expression=ExpressionGoal.GENTLE_SMILE)
        c.confirmDemonstration()
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns,smile=0.0)) }
        assertEquals(CoachPhase.EXPRESSION,c.snapshot().phase)
        clock.ns=600_000_000L
        assertEquals(CoachPhase.READY,c.observe(frame(c,clock.ns,smile=.6)).phase)
    }
    @Test fun `blink clears readiness without losing completed body steps`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock)
        clock.ns=600_000_000L;val blink=c.observe(frame(c,clock.ns,eye=0.0))
        assertFalse(blink.automaticEligible);assertEquals(2,blink.completedSteps.size)
        clock.ns=700_000_000L;val recovered=c.observe(frame(c,clock.ns))
        assertEquals(2,recovered.completedSteps.size);assertEquals("WAIT_STABLE_QUALITY",recovered.reason)
    }
    @Test fun `source expiry revokes readiness without another callback`() {
        val clock=Clock();var calls=0;val c=CoachingSession(clock,CaptureDevice { calls++ },initial);ready(c,clock);c.arm()
        clock.ns=750_000_000L
        assertEquals("STALE",c.snapshot().reason)
        assertEquals(Submission.Rejected("COACH_NOT_READY"),c.captureAutomatically("r","c",recipe));assertEquals(0,calls)
    }
    @Test fun `same frame cannot build stable time`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);c.confirmDemonstration()
        val f=frame(c,0)
        repeat(6) { clock.ns=it*40_000_000L;c.observe(f) }
        assertFalse(c.snapshot().automaticEligible);assertTrue(c.snapshot().completedSteps.isEmpty())
    }
    @Test fun `skipping a hidden body part is explicit and revokes auto arm`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial,templateId="lively-left-arm")
        c.confirmDemonstration();c.arm()
        val unknown=c.observe(frame(c,0).copy(signals=frame(c,0).signals-CoachSignal.LEFT_ELBOW_DEG))
        assertEquals("POSE_UNKNOWN",unknown.reason)
        val before=unknown.context;val skipped=c.skipStep("left-arm")
        assertNotEquals(before,skipped.context);assertFalse(skipped.autoArmed)
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns).copy(signals=frame(c,clock.ns).signals-CoachSignal.LEFT_ELBOW_DEG)) }
        assertTrue(c.snapshot().automaticEligible);assertEquals(setOf("left-arm"),c.snapshot().skippedSteps)
    }
    @Test fun `unknown expression is not treated as a smile`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial,expression=ExpressionGoal.GENTLE_SMILE)
        c.confirmDemonstration()
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns).copy(signals=frame(c,clock.ns).signals-CoachSignal.SMILE)) }
        assertEquals("EXPRESSION_UNKNOWN",c.snapshot().reason)
        c.skipExpression()
        repeat(6) { clock.ns=600_000_000L+it*100_000_000L;c.observe(frame(c,clock.ns)) }
        assertTrue(c.snapshot().automaticEligible)
    }
    @Test fun `new pose refuses late old context callbacks and old arm`() {
        val clock=Clock();var calls=0;val c=CoachingSession(clock,CaptureDevice { calls++ },initial);ready(c,clock);c.arm()
        val old=frame(c,clock.ns);val before=c.snapshot().context
        c.select("simple-front");assertTrue(c.snapshot().context.coachRevision>before.coachRevision)
        c.observe(old);assertEquals(CoachPhase.DEMONSTRATION,c.snapshot().phase);assertFalse(c.snapshot().autoArmed)
        assertEquals(Submission.Rejected("NOT_ARMED"),c.captureAutomatically("r","c",recipe));assertEquals(0,calls)
    }
    @Test fun `tracker change invalidates authorization without relabeling the incoming frame`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
        val old=c.snapshot().context;clock.ns=600_000_000L
        val changed=c.observe(frame(c,clock.ns,track="subject-2"))
        assertEquals("SUBJECT_CHANGED",changed.reason);assertNotEquals(old,changed.context)
        assertFalse(changed.automaticEligible);assertFalse(changed.autoArmed)
    }
    @Test fun `manual capture works even when the face is unknown`() {
        val clock=Clock();var calls=0;val c=CoachingSession(clock,CaptureDevice { calls++ },initial)
        assertTrue(c.captureManually("r","c",recipe) is Submission.Accepted)
        assertEquals(CoachPhase.CAPTURING,c.snapshot().phase);assertNotNull(c.settle("c"))
        assertEquals(CoachPhase.CAPTURED,c.snapshot().phase);assertEquals(1,calls)
    }
    @Test fun `manual capture after cancel leaves the paused state`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial)
        c.cancel();assertEquals(CoachPhase.PAUSED,c.snapshot().phase)
        assertTrue(c.captureManually("manual","photo",recipe) is Submission.Accepted)
        assertEquals(CoachPhase.CAPTURING,c.snapshot().phase)
        c.settle("photo");assertEquals(CoachPhase.CAPTURED,c.snapshot().phase)
    }
    @Test fun `cancel preserves in flight bytes but old completion cannot advance the new plan`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
        assertTrue(c.captureAutomatically("r","c",recipe) is Submission.Accepted)
        c.cancel();assertEquals("c",c.inFlightId());assertEquals(CoachPhase.PAUSED,c.snapshot().phase)
        assertNotNull(c.settle("c"));assertEquals(CoachPhase.PAUSED,c.snapshot().phase)
    }
    @Test fun `captured feedback preserves the body progress reached at submission`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
        assertTrue(c.captureAutomatically("r","c",recipe) is Submission.Accepted)
        assertEquals(2,c.snapshot().completedSteps.size);c.settle("c")
        assertEquals(2,c.snapshot().completedSteps.size);assertFalse(c.snapshot().automaticEligible)
    }
    @Test fun `low confidence invalid clock and multiple people never qualify`() {
        for(mode in listOf("confidence","clock","multiple")) {
            val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);c.confirmDemonstration()
            repeat(6) {
                clock.ns=it*100_000_000L;val f=frame(c,clock.ns)
                c.observe(when(mode) {
                    "confidence"->f.copy(signals=f.signals+(CoachSignal.HEAD_YAW_DEG to SignalValue(0.0,.1)))
                    "clock"->f.copy(clockMappingValid=false)
                    else->f.copy(people=2)
                })
            }
            assertFalse(c.snapshot().automaticEligible,mode)
        }
    }
    @Test fun `old serialized camera contexts default coach revision to zero`() {
        val old="""{"cameraSessionId":"cam","referenceRevision":1,"transformRevision":1}"""
        assertEquals(0L,Json.decodeFromString<ContextVersion>(old).coachRevision)
    }
    @Test fun `real model profiles default to no automatic capture authorization`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);c.confirmDemonstration();c.arm()
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns).copy(automaticProfileValidated=false)) }
        assertEquals("AUTO_PROFILE_UNVALIDATED",c.snapshot().reason);assertFalse(c.snapshot().automaticEligible)
        assertEquals(Submission.Rejected("COACH_NOT_READY"),c.captureAutomatically("r","c",recipe))
    }
    @Test fun `paused session is not resumed by a newly tracked person`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.cancel()
        clock.ns=600_000_000L;c.observe(frame(c,clock.ns,track="new-person"))
        assertEquals(CoachPhase.PAUSED,c.snapshot().phase)
    }
    @Test fun `selecting an expression after skipping it requires the new goal`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.skipExpression()
        c.setExpression(ExpressionGoal.GENTLE_SMILE)
        repeat(6) { clock.ns=600_000_000L+it*100_000_000L;c.observe(frame(c,clock.ns,smile=0.0)) }
        assertEquals("TRY_GENTLE_SMILE",c.snapshot().reason)
    }
    @Test fun `contradictory results for one frame revoke readiness`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
        c.observe(frame(c,clock.ns,eye=0.0))
        assertFalse(c.snapshot().automaticEligible)
        assertEquals(Submission.Rejected("COACH_NOT_READY"),c.captureAutomatically("r","c",recipe))
    }
    @Test fun `model profile changes invalidate old observation history and authorization`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
        clock.ns=600_000_000L
        val state=c.observe(frame(c,clock.ns).copy(modelVersion="changed-model"))
        assertEquals("MODEL_CHANGED",state.reason);assertFalse(state.autoArmed);assertFalse(state.automaticEligible)
    }
    @Test fun `late model or tracker metadata cannot reset newer valid guidance`() {
        for (change in listOf("model", "track", "people")) {
            val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock);c.arm()
            val before=c.snapshot();val old=frame(c,400_000_000L)
            val late=when(change) {
                "model" -> old.copy(modelVersion="old-model")
                "track" -> old.copy(subjectTrackId="old-person")
                else -> old.copy(people=2)
            }
            val after=c.observe(late)
            assertEquals(before.context,after.context,change)
            assertTrue(after.autoArmed,change);assertTrue(after.automaticEligible,change)
        }
    }
    @Test fun `a late single person result cannot replace a newer ambiguous frame`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial);ready(c,clock)
        val old=frame(c,clock.ns)
        clock.ns=600_000_000L;c.observe(frame(c,clock.ns).copy(people=2))
        assertEquals("SUBJECT_AMBIGUOUS",c.observe(old).reason)
        assertFalse(c.snapshot().automaticEligible)
    }
    @Test fun `explicitly selecting the same expression re-enables a skipped goal`() {
        val clock=Clock();val c=CoachingSession(clock,CaptureDevice {},initial,expression=ExpressionGoal.GENTLE_SMILE)
        c.confirmDemonstration();c.skipExpression();assertTrue(c.snapshot().expressionSkipped)
        c.setExpression(ExpressionGoal.GENTLE_SMILE);assertFalse(c.snapshot().expressionSkipped)
        repeat(6) { clock.ns=it*100_000_000L;c.observe(frame(c,clock.ns,smile=0.0)) }
        assertEquals("TRY_GENTLE_SMILE",c.snapshot().reason)
    }
    @Test fun `changing a plan and submitting a capture share one ordering`() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val clock=Clock()
        val c=CoachingSession(clock,CaptureDevice { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) },initial)
        ready(c,clock);c.arm();val pool=Executors.newFixedThreadPool(2)
        try {
            val submitted=pool.submit<Submission> { c.captureAutomatically("r","c",recipe) }
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val changed=pool.submit<CoachSnapshot> { c.select("simple-front") }
            release.countDown();assertTrue(submitted.get(5,TimeUnit.SECONDS) is Submission.Accepted)
            assertEquals("simple-front",changed.get(5,TimeUnit.SECONDS).templateId)
            assertNotNull(c.settle("c"));assertEquals(CoachPhase.DEMONSTRATION,c.snapshot().phase)
        } finally { release.countDown();pool.shutdownNow() }
    }
}
