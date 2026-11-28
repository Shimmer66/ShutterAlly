package dev.aicamera.app

import dev.aicamera.core.PhotoActions
import dev.aicamera.core.PhotoCameraState
import dev.aicamera.core.PhotoCapabilities
import dev.aicamera.core.PhotoColor
import dev.aicamera.core.PhotoControl
import org.junit.Assert.*
import org.junit.Test

class AiParameterChangesTest {
    private val caps = PhotoCapabilities(1.0, 4.0, -6, 6, 1.0 / 3, false, "back", supportsColor = true)
    private val initial = PhotoCameraState()

    @Test fun previewUsesTheExposureIndexThatCanBeAppliedAndHidesNoOpValues() {
        assertNull(suggestedParameterSummary(PhotoActions(zoomRatio = 1.0, exposureEv = .05), initial, caps))
        assertEquals("EV 0→+0.33 · 变焦 1×→1.5×", suggestedParameterSummary(
            PhotoActions(zoomRatio = 1.5, exposureEv = .4), initial, caps))
        assertNull(suggestedParameterSummary(PhotoActions(exposureEv = 3.0), initial, caps))
        assertEquals("冷暖 0%→+20% · 饱和度 1×→1.2×", suggestedParameterSummary(
            PhotoActions(color = PhotoColor(temperature = .2, saturation = 1.2)), initial, caps))
    }

    @Test fun receiptIncludesOnlyAcknowledgedControlsEvenWhenOtherReadbacksDiffer() {
        val after = initial.copy(zoomRatio = 3.0, exposureIndex = -2)
        assertEquals("EV 0→-0.67", describeParameterChanges(initial, after, caps.exposureStep, setOf(PhotoControl.EXPOSURE)))
        assertNull(describeParameterChanges(initial, after, caps.exposureStep, emptySet()))
    }

    @Test fun undoingLastAdjustmentPreservesManualChangeAndNeverRevealsAnOlderAdjustment() {
        val undo = AiParameterUndo()
        val second = initial.copy(zoomRatio = 2.0, exposureIndex = 1)
        val fields = setOf(PhotoControl.ZOOM, PhotoControl.EXPOSURE)
        undo.record(initial, second, fields)
        undo.record(second, second.copy(exposureIndex = 2), fields)
        undo.relinquish(setOf(PhotoControl.ZOOM))
        val recent = requireNotNull(undo.pending)
        assertEquals(setOf(PhotoControl.EXPOSURE), recent.fields)
        assertEquals(1, recent.before.exposureIndex)
        undo.restored(recent, recent.fields)
        assertNull(undo.pending)
    }

    @Test fun partialUndoCanRetryAndStaleCompletionCannotEraseANewerStep() {
        val undo = AiParameterUndo()
        undo.record(initial, initial.copy(exposureIndex = 2, color = PhotoColor(tint = .4)), setOf(PhotoControl.EXPOSURE, PhotoControl.COLOR))
        val first = requireNotNull(undo.pending)
        undo.restored(first, setOf(PhotoControl.COLOR))
        assertEquals(setOf(PhotoControl.EXPOSURE), undo.pending?.fields)
        undo.record(initial.copy(exposureIndex = 2), initial.copy(zoomRatio = 2.0), setOf(PhotoControl.ZOOM))
        undo.restored(first, setOf(PhotoControl.EXPOSURE))
        assertEquals(setOf(PhotoControl.ZOOM), undo.pending?.fields)
        undo.clear()
        assertNull(undo.pending)
    }

    @Test fun supersedingAnAiControlOutsideTheGesturePathKeepsOnlyStillOwnedFields() {
        val undo = AiParameterUndo()
        val confirmed = initial.copy(zoomRatio = 2.0, exposureIndex = 2)
        undo.record(initial, confirmed, setOf(PhotoControl.ZOOM, PhotoControl.EXPOSURE))
        assertEquals(setOf(PhotoControl.EXPOSURE), undo.stillOwned(confirmed.copy(zoomRatio = 1.25))?.fields)
        assertNull(undo.stillOwned(initial))
        assertNull(undo.pending)
    }

    @Test fun aNewAdjustmentReplacesEvenAnUnrelatedOneAndANoOpKeepsTheLastChange() {
        val undo = AiParameterUndo()
        val zoomed = initial.copy(zoomRatio = 2.0)
        val brighter = zoomed.copy(exposureIndex = 1)
        undo.record(initial, zoomed, setOf(PhotoControl.ZOOM))
        undo.record(zoomed, brighter, setOf(PhotoControl.EXPOSURE))
        val last = requireNotNull(undo.pending)
        undo.record(brighter, brighter, emptySet())
        assertSame(last, undo.pending)
        assertEquals(zoomed, last.before)
        assertEquals(setOf(PhotoControl.EXPOSURE), last.fields)
        undo.relinquish(setOf(PhotoControl.EXPOSURE))
        assertNull(undo.pending)
    }
}
