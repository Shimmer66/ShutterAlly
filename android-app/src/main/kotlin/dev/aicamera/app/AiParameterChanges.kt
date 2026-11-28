package dev.aicamera.app

import dev.aicamera.core.PhotoActionRules
import dev.aicamera.core.PhotoActions
import dev.aicamera.core.PhotoCameraState
import dev.aicamera.core.PhotoCapabilities
import dev.aicamera.core.PhotoControl
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/** Convert camera-independent EV to the lens' real index once for both preview and commit. */
internal fun parameterTargets(before: PhotoCameraState, actions: PhotoActions, caps: PhotoCapabilities): PhotoCameraState =
    before.copy(
        zoomRatio = actions.zoomRatio?.toFloat()?.toDouble() ?: before.zoomRatio,
        exposureIndex = actions.exposureEv?.let { PhotoActionRules.exposureIndex(it, caps) } ?: before.exposureIndex,
        color = actions.color ?: before.color
    )

internal fun PhotoCameraState.matches(other: PhotoCameraState, control: PhotoControl): Boolean = when (control) {
    PhotoControl.ZOOM -> abs(zoomRatio - other.zoomRatio) <= .0001
    PhotoControl.EXPOSURE -> exposureIndex == other.exposureIndex
    PhotoControl.COLOR -> color == other.color
}

internal fun suggestedParameterSummary(actions: PhotoActions, state: PhotoCameraState, caps: PhotoCapabilities): String? {
    if (!PhotoActionRules.permitted(actions, caps, emptySet())) return null
    return describeParameterChanges(state, parameterTargets(state, actions, caps), caps.exposureStep, PhotoControl.entries)
}

internal fun describeParameterChanges(before: PhotoCameraState, after: PhotoCameraState, evStep: Double,
                                      controls: Collection<PhotoControl>): String? {
    val number = DecimalFormat("0.##", DecimalFormatSymbols.getInstance(Locale.ROOT))
    fun signed(value: Double) = (if (value > 0) "+" else "") + number.format(value)
    val changes = buildList {
        if (PhotoControl.EXPOSURE in controls && before.exposureIndex != after.exposureIndex)
            add("EV ${signed(before.exposureIndex * evStep)}→${signed(after.exposureIndex * evStep)}")
        if (PhotoControl.ZOOM in controls && !before.matches(after, PhotoControl.ZOOM))
            add("变焦 ${number.format(before.zoomRatio)}×→${number.format(after.zoomRatio)}×")
        if (PhotoControl.COLOR in controls) {
            val a = before.color
            val b = after.color
            fun grade(label: String, from: Double, to: Double, ratio: Boolean = false) {
                if (from == to) return
                fun display(v: Double) = if (ratio) number.format(v) + "×" else signed(v * 100) + "%"
                add("$label ${display(from)}→${display(to)}")
            }
            grade("冷暖", a.temperature, b.temperature)
            grade("色调", a.tint, b.tint)
            grade("饱和度", a.saturation, b.saturation, ratio = true)
            grade("对比度", a.contrast, b.contrast, ratio = true)
            grade("高光", a.highlights, b.highlights)
            grade("阴影", a.shadows, b.shadows)
        }
    }
    if (changes.isEmpty()) return null
    val summary = changes.take(2).joinToString(" · ")
    return if (changes.size > 2) "$summary 等${changes.size}项" else summary
}

/** Only the last effective adjustment can be undone, and only for controls the user still leaves to AI. */
internal class AiParameterUndo {
    data class Adjustment(val before: PhotoCameraState, val after: PhotoCameraState, val fields: Set<PhotoControl>)
    var pending: Adjustment? = null
        private set

    fun record(before: PhotoCameraState, after: PhotoCameraState, changed: Set<PhotoControl>) {
        if (changed.isNotEmpty()) pending = Adjustment(before, after, changed.toSet())
    }

    fun stillOwned(current: PhotoCameraState): Adjustment? {
        val adjustment = pending ?: return null
        relinquish(adjustment.fields.filterNotTo(mutableSetOf()) { adjustment.after.matches(current, it) })
        return pending
    }

    fun relinquish(controls: Set<PhotoControl>) {
        val adjustment = pending ?: return
        if (controls.none { it in adjustment.fields }) return
        val remaining = adjustment.fields - controls
        pending = if (remaining.isEmpty()) null else adjustment.copy(fields = remaining)
    }

    fun restored(adjustment: Adjustment, restored: Set<PhotoControl>) {
        if (pending === adjustment) relinquish(restored)
    }

    fun clear() { pending = null }
}
