package dev.aicamera.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FaceSubjectTrackerTest {
    private val tracker = FaceSubjectTracker()
    private val near = MeteringFace(7, .15f, .20f, .45f, .75f)
    private val far = MeteringFace(9, .61f, .32f, .77f, .54f)

    @Test fun increasingSizeOrReorderingCannotStealTheCurrentSubject() {
        assertEquals(near, tracker.update(listOf(far, near), 100))
        val closer = far.copy(left = .50f, right = .98f, top = .10f, bottom = .90f)
        assertEquals(near, tracker.update(listOf(closer, near), 400))
        assertNull(tracker.update(listOf(closer), 900))
        assertEquals(closer, tracker.update(listOf(closer), 1600))
    }

    @Test fun tappingTheDistantFaceMakesItTheSubjectEvenAfterTemporaryOcclusion() {
        tracker.update(listOf(near, far), 100)
        tracker.tap(far.x, far.y, false, 180)
        assertNull(tracker.update(listOf(near, far), 400))
        assertNull(tracker.update(listOf(near, far), 2700))
        assertNull(tracker.update(listOf(near), 3600))
        val moved = far.copy(left = .47f, right = .63f)
        assertEquals(moved, tracker.update(listOf(near, moved), 4400))
    }

    @Test fun simpleModeTracksByOverlapAndToleratesBriefLoss() {
        val left = near.copy(id = null)
        val right = far.copy(id = null)
        tracker.update(listOf(left, right), 0)
        val moved = left.copy(left = .2f, right = .50f)
        assertEquals(moved, tracker.update(listOf(right, moved), 500))
        assertNull(tracker.update(listOf(right), 1000))
        assertEquals(moved, tracker.update(listOf(moved, right), 1400))
    }

    @Test fun backgroundTapAndLongPressTakePriority() {
        tracker.update(listOf(near), 100)
        tracker.tap(.9f, .1f, false, 150)
        assertNull(tracker.update(listOf(near), 3100))
        assertEquals(near, tracker.update(listOf(near), 3300))
        tracker.tap(near.x, near.y, true, 3350)
        assertNull(tracker.update(listOf(near), 21000))
        tracker.reset()
        assertEquals(far, tracker.update(listOf(far), 21100))
    }

    @Test fun overlappingAnonymousFacesHoldTheirTargetAcrossDetectionReordering() {
        val original = near.copy(id = null)
        val left = original.copy(left = .13f, right = .43f)
        val right = original.copy(left = .17f, right = .47f)
        tracker.update(listOf(original), 100)
        assertNull(tracker.update(listOf(left, right), 350))
        assertNull(tracker.update(listOf(right, left), 580))
        assertNull(tracker.update(listOf(left, right), 1700))
        assertEquals(right, tracker.update(listOf(right), 1900))
    }

    @Test fun hardwareIdResolvesOverlapAndTapUsesTheLatestFacesDuringALock() {
        tracker.update(listOf(near, far), 100)
        val overlapping = near.copy(id = far.id)
        assertEquals(near, tracker.update(listOf(overlapping, near), 400))
        tracker.tap(near.x, near.y, true, 450)
        assertNull(tracker.update(listOf(near, far), 2300))
        tracker.tap(far.x, far.y, false, 2400)
        for (t in 2500L until 5500L step 250L) assertNull(tracker.update(listOf(near, far), t))
        assertEquals(far, tracker.update(listOf(near, far), 5500))
    }
}
