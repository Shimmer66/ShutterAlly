package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PhotoReviewPolicyTest {
    private val frame=IntArray(4096) { 0xff808080.toInt() }
    private val advice=PhotoAdvice(PhotoAssessment.REVISE,CoachActor.SUBJECT,PhotoGoal.EXPRESSION,"请对方轻轻微笑","",false,null)
    @Test fun exposureDriftAndSmallMovementStayEligibleButRelightingAndReframingDoNot() {
        val source = IntArray(64 * 64) { i -> if (i % 64 < 32) 0xff505050.toInt() else 0xffa0a0a0.toInt() }
        assertTrue(PhotoReviewPolicy.sameSceneForAdjustment(source, source))
        val minorChange = IntArray(source.size) { source[it] + 0x070707 }
        for (y in 20 until 25) for (x in 18 until 27) minorChange[y * 64 + x] = 0xffc0a0a0.toInt()
        assertTrue(PhotoReviewPolicy.sameSceneForAdjustment(source, minorChange))
        assertFalse(PhotoReviewPolicy.sameSceneForAdjustment(source, IntArray(source.size) { source[it] + 0x303030 }))
        val reframed = IntArray(source.size) { source[it / 64 * 64 + 63 - it % 64] }
        assertFalse(PhotoReviewPolicy.sameSceneForAdjustment(source, reframed))
    }

    @Test fun firstOrMovingFrameWaitsForAStableCandidateEvenOnExplicitRefresh() {
        val policy=PhotoReviewPolicy()
        assertEquals(PhotoReviewPolicy.Decision.WAIT_STABLE,policy.decide(frame,0,true))
        assertEquals(PhotoReviewPolicy.Decision.WAIT_STABLE,policy.decide(IntArray(4096) { -1 },800,true))
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(IntArray(4096) { -1 },1600,true))
    }
    @Test fun smallLocalChangeIsNotLostInGlobalAverage() {
        val policy=PhotoReviewPolicy(); policy.decide(frame,0,true); policy.submitted(frame); policy.replied(advice,0)
        val changed=frame.copyOf(); repeat(8) { changed[200+it]=0xffd08080.toInt() }
        assertTrue(PhotoReviewPolicy.difference(frame,changed).mean<1)
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(changed,800,false))
    }
    @Test fun stillFrameGetsACloudReviewWithoutManualNextButton() {
        val policy=PhotoReviewPolicy();policy.decide(frame,0,true);policy.submitted(frame);policy.replied(advice,0)
        assertEquals(PhotoReviewPolicy.Decision.UNCHANGED,policy.decide(frame,5999,false))
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(frame,6000,false))
    }
    @Test fun identicalAdviceBacksOffButActualChangesAndExplicitRefreshStillWork() {
        val policy=PhotoReviewPolicy();policy.decide(frame,0,true);policy.submitted(frame)
        policy.replied(advice,0);policy.replied(advice,6000)
        assertEquals(PhotoReviewPolicy.Decision.UNCHANGED,policy.decide(frame,12000,false))
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(frame,18000,false))
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(frame,18001,true))
        policy.reset();assertEquals(PhotoReviewPolicy.Decision.WAIT_STABLE,policy.decide(frame,19000,true))
    }
    @Test fun cannotJudgeUsesSlowerReviewRatherThanInventedLocalSuccess() {
        val policy=PhotoReviewPolicy();policy.decide(frame,0,true);policy.submitted(frame)
        policy.replied(advice.copy(assessment=PhotoAssessment.CANNOT_JUDGE),0)
        assertEquals(PhotoReviewPolicy.Decision.UNCHANGED,policy.decide(frame,6000,false))
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(frame,15000,false))
    }
    @Test fun actualAdjustmentResetsRepetitionBackoff() {
        val policy=PhotoReviewPolicy();policy.decide(frame,0,true);policy.submitted(frame)
        policy.replied(advice,0);policy.replied(advice,6000)
        val changed=frame.copyOf();repeat(8) { changed[it]=0xffd08080.toInt() }
        policy.submitted(changed);policy.replied(advice,12000)
        policy.decide(changed,13000,false)
        assertEquals(PhotoReviewPolicy.Decision.SUBMIT,policy.decide(changed,18000,false))
    }
}
