package dev.aicamera.app

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class MotionExposure(val timeNs: Long, val iso: Int) {
    fun matches(readTimeNs: Long?, readIso: Int?): Boolean =
        readTimeNs != null && readIso != null && abs(readTimeNs.toDouble() / timeNs - 1) <= .12 &&
            abs(readIso.toDouble() / iso - 1) <= .12
}

internal enum class MotionRisk(val targetNs: Long? = null) {
    NOT_SAMPLED, REFRAMING, STILL, LOCAL_MOTION(6_250_000L), CAMERA_SHAKE(10_000_000L)
}

internal object MotionExposurePolicy {
    /** A scene exposure equivalent to 1/25 s at ISO 100 is the initial low-light boundary. */
    fun portraitStartZoom(timeNs: Long?, iso: Int?): Float {
        if (timeNs == null || timeNs <= 0 || iso == null || iso <= 0) return 1f
        return if (timeNs.toDouble() * iso / 100 <= 40_000_000 && iso <= 640) 2f else 1f
    }

    fun movement(subjectMoving: Boolean, cameraMoving: Boolean): MotionRisk = when {
        cameraMoving -> MotionRisk.CAMERA_SHAKE  // Gyro evidence of camera movement overrides frame differences.
        subjectMoving -> MotionRisk.LOCAL_MOTION
        else -> MotionRisk.STILL
    }

    fun exposure(targetNs: Long, previousNs: Long, previousIso: Int, timeRange: LongRange, isoRange: IntRange): MotionExposure? {
        if (targetNs <= 0 || previousNs !in timeRange || previousIso !in isoRange) return null
        val maxIso = minOf(1_600, isoRange.last)
        if (previousIso >= maxIso) return null
        // Give up some shutter speed before underexposing the subject or exceeding the noise budget.
        val exposureProduct = previousNs.toDouble() * previousIso
        val minForLight = ceil(exposureProduct / maxIso).toLong()
        val time = maxOf(minForLight, targetNs, timeRange.first)
        if (time >= previousNs * 0.8) return null
        return MotionExposure(time, (exposureProduct / time).roundToInt().coerceIn(isoRange.first, maxIso))
    }
}

/** GL-thread input, sampled on the same 16×16 grid with or without a visible histogram. */
internal class LumaMotionSampler {
    companion object {
        const val GRID_SIZE = 16
        private const val SAMPLE_COUNT = GRID_SIZE * GRID_SIZE
    }

    private var previous = IntArray(SAMPLE_COUNT)
    private var current = IntArray(SAMPLE_COUNT)
    private val tiles = IntArray(16)
    private var previousMs = Long.MIN_VALUE
    @Volatile private var lastLocalMotionMs = Long.MIN_VALUE

    fun subjectMoving(nowMs: Long) = lastLocalMotionMs >= nowMs - 450 && lastLocalMotionMs <= nowMs

    fun reset() {
        previousMs = Long.MIN_VALUE
        lastLocalMotionMs = Long.MIN_VALUE
    }

    fun sample(rgba: ByteBuffer, edge: Int, nowMs: Long) {
        val stride = edge / GRID_SIZE
        val center = stride / 2
        var rising = 0
        var falling = 0
        var totalDelta = 0
        var i = 0
        for (y in 0 until GRID_SIZE) {
            var pixel = ((stride * y + center) * edge + center) * 4
            for (x in 0 until GRID_SIZE) {
                val red = rgba.get(pixel).toInt() and 255
                val green = rgba.get(pixel + 1).toInt() and 255
                val blue = rgba.get(pixel + 2).toInt() and 255
                val value = (77 * red + 150 * green + 29 * blue) shr 8
                current[i] = value
                val delta = value - previous[i]
                totalDelta += delta
                if (delta > 3) rising++ else if (delta < -3) falling++
                i++
                pixel += stride * 4
            }
        }
        if (previousMs >= nowMs - 500 && previousMs < nowMs) {
            // Fit gain and offset only when a brightness change spans most of the scene.
            // A single moving subject must not determine its own exposure correction.
            val broadChange = maxOf(rising, falling) > SAMPLE_COUNT * 3 / 5
            if (hasLocalMotion(totalDelta, broadChange)) lastLocalMotionMs = nowMs
        }
        val spare = previous
        previous = current
        current = spare
        previousMs = nowMs
    }

    private fun hasLocalMotion(totalDelta: Int, broadChange: Boolean): Boolean {
        var gain = 256
        var offset = totalDelta * 256 / SAMPLE_COUNT
        if (broadChange) {
            var n = 0
            var sumOld = 0
            var sumNew = 0
            var sumSquares = 0
            var sumProducts = 0
            for (i in previous.indices) {
                val a = previous[i]
                val b = current[i]
                if (a in 4..251 && b in 4..251) {
                    n++
                    sumOld += a
                    sumNew += b
                    sumSquares += a * a
                    sumProducts += a * b
                }
            }
            // Exclude clipped samples. Near-flat scenes have insufficient contrast to estimate gain.
            val variance = n.toLong() * sumSquares - sumOld.toLong() * sumOld
            if (n >= 16 && variance > n * n * 16L) {
                val covariance = n.toLong() * sumProducts - sumOld.toLong() * sumNew
                gain = (256L * covariance / variance).toInt().coerceIn(64, 1024)
                offset = (sumNew * 256 - sumOld * gain) / n
            }
        }
        tiles.fill(0)
        for (y in 0 until GRID_SIZE) for (x in 0 until GRID_SIZE) {
            val i = y * GRID_SIZE + x
            val predicted = ((previous[i] * gain + offset + 128) shr 8).coerceIn(0, 255)
            // Cap isolated hot pixels. A genuine moving edge affects several nearby samples.
            tiles[(y / 4) * 4 + x / 4] += minOf(96, abs(current[i] - predicted))
        }
        val peak = tiles.max() / 16
        val average = tiles.sum() / SAMPLE_COUNT
        return peak >= 15 && peak >= average * 2 + 4
    }
}
