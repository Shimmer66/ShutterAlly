package dev.aicamera.app

import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.Face
import android.hardware.camera2.params.MeteringRectangle
import android.os.SystemClock
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.view.PreviewView
import kotlin.math.abs

/** Uses HAL face metadata and passive AF/AE regions. Never requests an AF lock for an automatic target. */
@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
internal class FaceMetering {
    data class Sample(
        val faces: Array<Face>, val crop: Rect?, val time: Long,
        val detectMode: Int, val appliedAf: Rect?, val appliedAe: Rect?
    )

    private val tracker = FaceSubjectTracker()
    private val visible = ArrayList<MeteringFace>()
    private val clipped = Rect()
    private val projected = RectF()
    private var activeArray: Rect? = null
    private var supportsAf = false
    private var supportsAe = false
    @Volatile private var detectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    @Volatile var enabled = false
        private set
    @Volatile private var region: Rect? = null
    private var lastFaceAt = 0L
    var visibleCount = 0
        private set
    var reportedMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        private set
    var afRegionApplied = false
        private set
    var aeRegionApplied = false
        private set

    fun configure(info: CameraCharacteristics?, mode: ShootingMode, standardSession: Boolean) {
        val keys = info?.availableCaptureRequestKeys.orEmpty()
        val outputs = info?.availableCaptureResultKeys.orEmpty()
        val modes = info?.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)
        supportsAf = CaptureRequest.CONTROL_AF_REGIONS in keys && (info?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        supportsAe = CaptureRequest.CONTROL_AE_REGIONS in keys && (info?.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
        activeArray = info?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        detectMode = if (standardSession && (supportsAf || supportsAe) && activeArray != null &&
            CaptureRequest.STATISTICS_FACE_DETECT_MODE in keys && CaptureResult.STATISTICS_FACES in outputs &&
            (info?.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) ?: 0) > 0) {
            listOf(CaptureRequest.STATISTICS_FACE_DETECT_MODE_FULL, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
                .firstOrNull { modes?.contains(it) == true } ?: CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        } else CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        setMode(mode)
    }

    fun setMode(mode: ShootingMode) {
        reset()
        enabled = detectMode != CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF &&
            (mode == ShootingMode.PHOTO || mode == ShootingMode.PORTRAIT)
    }

    fun disable() {
        detectMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
        enabled = false
        reset()
    }

    private fun reset() {
        tracker.reset()
        visible.clear()
        region = null
        lastFaceAt = 0
        visibleCount = 0
        afRegionApplied = false
        aeRegionApplied = false
        reportedMode = CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
    }

    fun addOptions(builder: CaptureRequestOptions.Builder) {
        if (!enabled) return
        builder.setCaptureRequestOption(CaptureRequest.STATISTICS_FACE_DETECT_MODE, detectMode)
        val weights = region?.let { arrayOf(MeteringRectangle(it, MeteringRectangle.METERING_WEIGHT_MAX)) } ?: return
        if (supportsAf) builder.setCaptureRequestOption(CaptureRequest.CONTROL_AF_REGIONS, weights)
        if (supportsAe) builder.setCaptureRequestOption(CaptureRequest.CONTROL_AE_REGIONS, weights)
    }

    fun sample(result: CaptureResult, now: Long): Sample {
        val detected = result[CaptureResult.STATISTICS_FACES] ?: NO_FACES
        val checkRegions = region != null
        return Sample(detected, if (detected.isNotEmpty()) result[CaptureResult.SCALER_CROP_REGION] else null, now,
            result[CaptureResult.STATISTICS_FACE_DETECT_MODE] ?: CaptureResult.STATISTICS_FACE_DETECT_MODE_OFF,
            if (checkRegions && supportsAf) result[CaptureResult.CONTROL_AF_REGIONS]?.firstOrNull()?.rect else null,
            if (checkRegions && supportsAe) result[CaptureResult.CONTROL_AE_REGIONS]?.firstOrNull()?.rect else null)
    }

    /** Caller submits the ordinary tap/lock options immediately, clearing any automatic regions. */
    fun userTap(view: PreviewView, x: Float, y: Float, lock: Boolean) {
        if (!enabled || view.width <= 0 || view.height <= 0) return
        tracker.tap(x / view.width, y / view.height, lock, SystemClock.elapsedRealtime())
        region = null
        afRegionApplied = false
        aeRegionApplied = false
    }

    /** Called on main, where PreviewView exposes the active crop, orientation and mirror transform. */
    fun update(view: PreviewView, sample: Sample, allowRegionChange: Boolean): Boolean {
        if (!enabled || view.width <= 0 || view.height <= 0 || SystemClock.elapsedRealtime() - sample.time > 500) return false
        val array = activeArray ?: return false
        val crop = sample.crop?.takeUnless { it.isEmpty } ?: array
        if (sample.faces.isEmpty()) {
            visible.clear()
        } else {
            val transform = view.sensorToViewTransform ?: return false
            visible.clear()
            for ((index, face) in sample.faces.withIndex()) {
                if (face.score < 50) continue
                clipped.set(face.bounds)
                if (!clipped.intersect(crop)) continue
                val display = projectFace(clipped, array, crop, transform, view.width, view.height, projected) ?: continue
                visible.add(MeteringFace(face.id.takeUnless { it == Face.ID_UNSUPPORTED }, display.left / view.width,
                    display.top / view.height, display.right / view.width, display.bottom / view.height, index))
            }
        }
        visibleCount = visible.size
        reportedMode = sample.detectMode
        afRegionApplied = region != null && region == sample.appliedAf
        aeRegionApplied = region != null && region == sample.appliedAe
        val subject = tracker.update(visible, sample.time)
        if (!allowRegionChange || subject == null && sample.time - lastFaceAt < 650) return false
        val next = subject?.let {
            lastFaceAt = sample.time
            clipped.apply { set(sample.faces[it.sourceIndex].bounds); intersect(crop) }
        }
        val previous = region
        if (previous == next) return false
        if (previous != null && next != null && crop.contains(previous) &&
            abs(next.centerX() - previous.centerX()) < previous.width() * .16f &&
            abs(next.centerY() - previous.centerY()) < previous.height() * .16f &&
            abs(next.width() - previous.width()) < previous.width() * .22f &&
            abs(next.height() - previous.height()) < previous.height() * .22f) return false
        region = next?.let(::Rect)
        afRegionApplied = false
        aeRegionApplied = false
        return true
    }

    private companion object { val NO_FACES = emptyArray<Face>() }
}

/** Expand legacy scaler zoom before applying CameraX rotation, viewport crop and preview mirroring. */
internal fun projectFace(bounds: Rect, array: Rect, crop: Rect, transform: Matrix, width: Int, height: Int,
                         display: RectF = RectF()): RectF? {
    val scaleX = array.width().toFloat() / crop.width()
    val scaleY = array.height().toFloat() / crop.height()
    display.set(
        array.left + (bounds.left - crop.left) * scaleX,
        array.top + (bounds.top - crop.top) * scaleY,
        array.left + (bounds.right - crop.left) * scaleX,
        array.top + (bounds.bottom - crop.top) * scaleY
    )
    transform.mapRect(display)
    return display.takeIf { it.intersect(0f, 0f, width.toFloat(), height.toFloat()) }
}
