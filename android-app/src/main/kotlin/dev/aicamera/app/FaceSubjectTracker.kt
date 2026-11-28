package dev.aicamera.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Coordinates are normalized to the visible, rotated preview, including front-camera mirroring. */
internal data class MeteringFace(
    val id: Int?, val left: Float, val top: Float, val right: Float, val bottom: Float,
    val sourceIndex: Int = 0
) {
    val width get() = right - left
    val height get() = bottom - top
    val x get() = (left + right) / 2
    val y get() = (top + bottom) / 2
    val area get() = width * height

    fun contains(px: Float, py: Float) = px in left..right && py in top..bottom

    fun distanceSquared(px: Float, py: Float) = (x - px) * (x - px) + (y - py) * (y - py)

    /** SIMPLE mode has no face IDs. Require both overlap and a plausible change in size. */
    fun overlap(other: MeteringFace): Float {
        val sharedWidth = min(right, other.right) - max(left, other.left)
        if (sharedWidth <= 0f) return 0f
        val sharedHeight = min(bottom, other.bottom) - max(top, other.top)
        if (sharedHeight <= 0f) return 0f
        val previousArea = area
        val candidateArea = other.area
        if (min(previousArea, candidateArea) < max(previousArea, candidateArea) * .45f) return 0f
        val intersection = sharedWidth * sharedHeight
        return intersection / (previousArea + candidateArea - intersection)
    }
}

internal class FaceSubjectTracker {
    private var selected: MeteringFace? = null
    private var manualSubject = false
    private var lastSeen = 0L
    private var latest = emptyList<MeteringFace>()
    private var latestAt = 0L
    private var holdUntil = 0L

    fun tap(x: Float, y: Float, lock: Boolean, now: Long) {
        selected = null
        if (now - latestAt <= 500) {
            var closest = Float.POSITIVE_INFINITY
            for (face in latest) {
                if (!face.contains(x, y)) continue
                val distance = face.distanceSquared(x, y)
                if (distance < closest) {
                    closest = distance
                    selected = face
                }
            }
        }
        manualSubject = selected != null
        lastSeen = now
        // Let CameraX finish the explicit tap action before resuming passive metering.
        holdUntil = if (lock) Long.MAX_VALUE else now + 3100
    }

    fun update(faces: List<MeteringFace>, now: Long): MeteringFace? {
        latest = faces
        latestAt = now
        if (holdUntil == Long.MAX_VALUE) return null
        val previous = selected
        if (previous != null) {
            val same = match(previous, faces, now)
            if (same != null) {
                selected = same
                lastSeen = now
                return same.takeIf { now >= holdUntil }
            }
            if (now - lastSeen <= if (manualSubject) 2200 else 1000) return null
            selected = null
            manualSubject = false
        }
        if (now < holdUntil) return null
        // Largest face wins initially, with a slight preference for the center at equal sizes.
        selected = faces.maxByOrNull { it.area / (1f + abs(it.x - .5f) + abs(it.y - .5f)) }
        lastSeen = now
        return selected
    }

    private fun match(previous: MeteringFace, faces: List<MeteringFace>, now: Long): MeteringFace? {
        var best: MeteringFace? = null
        var bestScore = 0f
        var runnerUp = 0f
        for (i in faces.indices) {
            val face = faces[i]
            if (previous.id != null && face.id != null) {
                if (previous.id == face.id) return face
                continue
            }
            val score = previous.overlap(face)
            if (score > bestScore) {
                runnerUp = bestScore
                bestScore = score
                best = face
            } else if (score > runnerUp) {
                runnerUp = score
            }
        }
        if (bestScore < .18f) return null
        // Hold the subject while two anonymous faces still overlap its last known position.
        if (bestScore - runnerUp < .08f) {
            lastSeen = now
            return null
        }
        return best
    }

    fun reset() {
        selected = null
        manualSubject = false
        latest = emptyList()
        lastSeen = 0
        latestAt = 0
        holdUntil = 0
    }
}
