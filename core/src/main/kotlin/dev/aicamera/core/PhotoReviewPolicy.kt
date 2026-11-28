package dev.aicamera.core

import kotlin.math.abs

/** Ordinary frame-difference scheduling. No person, expression, pose or readiness is inferred locally. */
class PhotoReviewPolicy {
    enum class Decision { WAIT_STABLE, UNCHANGED, SUBMIT }
    private var candidate: IntArray?=null
    private var submitted: IntArray?=null
    private var replyAtMs: Long?=null
    private var lastAdvice: PhotoAdvice?=null
    private var repeated=0
    private var intervalMs=6000L
    @Synchronized fun reset() {
        candidate=null; submitted=null; replyAtMs=null; lastAdvice=null; repeated=0; intervalMs=6000
    }
    data class Difference(val mean: Double,val localPixels: Int)
    companion object {
        const val SIGNATURE_EDGE = 64

        /** Check the photographed field before changing its parameters. Ignore isolated moving details,
         * while rejecting large light/color changes and substantial rearrangements within tiles. */
        fun sameSceneForAdjustment(source: IntArray, current: IntArray): Boolean {
            if (source.size != SIGNATURE_EDGE * SIGNATURE_EDGE || current.size != source.size) return false
            val tileEdge = 8
            val pixelsPerTile = tileEdge * tileEdge
            var changedTiles = 0
            var absoluteDifference = 0L
            for (top in 0 until SIGNATURE_EDGE step tileEdge) {
                for (left in 0 until SIGNATURE_EDGE step tileEdge) {
                    var red = 0
                    var green = 0
                    var blue = 0
                    for (y in top until top + tileEdge) {
                        for (x in left until left + tileEdge) {
                            val i = y * SIGNATURE_EDGE + x
                            val a = source[i]
                            val b = current[i]
                            val dr = (a ushr 16 and 255) - (b ushr 16 and 255)
                            val dg = (a ushr 8 and 255) - (b ushr 8 and 255)
                            val db = (a and 255) - (b and 255)
                            red += dr; green += dg; blue += db
                            absoluteDifference += abs(dr) + abs(dg) + abs(db)
                        }
                    }
                    if (maxOf(abs(red), abs(green), abs(blue)) >= 24 * pixelsPerTile) changedTiles++
                    if (changedTiles > 8) return false
                }
            }
            return absoluteDifference <= source.size * 3 * 32L
        }

        fun difference(a: IntArray,b: IntArray): Difference {
            require(a.isNotEmpty() && a.size==b.size)
            var total=0L; var local=0
            for (i in a.indices) {
                var max=0
                for (channel in 0..2) {
                    val shift=16-channel*8
                    val delta=abs((a[i] shr shift and 255)-(b[i] shr shift and 255))
                    total+=delta; max=maxOf(max,delta)
                }
                if (max>=18) local++
            }
            return Difference(total.toDouble()/(a.size*3),local)
        }
    }
    @Synchronized fun decide(mark: IntArray,nowMs: Long,forced: Boolean): Decision {
        require(mark.isNotEmpty() && nowMs>=0)
        val before=candidate; candidate=mark.copyOf()
        if (before==null || before.size!=mark.size || difference(before,mark).mean>8) return Decision.WAIT_STABLE
        if (forced || submitted==null) return Decision.SUBMIT
        val delta=difference(submitted!!,mark)
        val changed=delta.mean>=3 || delta.localPixels>=maxOf(2,mark.size/512)
        val deadline=replyAtMs?.let { nowMs-it>=intervalMs } ?: true
        return if (changed || deadline) Decision.SUBMIT else Decision.UNCHANGED
    }
    @Synchronized fun submitted(mark: IntArray) {
        submitted?.let {
            val delta=difference(it,mark)
            if (delta.mean>=3 || delta.localPixels>=maxOf(2,mark.size/512)) { repeated=0; lastAdvice=null }
        }
        submitted=mark.copyOf()
    }
    @Synchronized fun replied(advice: PhotoAdvice,nowMs: Long) {
        require(nowMs>=0)
        val previous=lastAdvice
        repeated=if (previous?.instruction==advice.instruction && previous.goal==advice.goal && previous.assessment==advice.assessment) minOf(repeated+1,3) else 0
        val base=if (advice.assessment==PhotoAssessment.CANNOT_JUDGE) 15000L else 6000L
        intervalMs=minOf(30000L,base*(1L shl repeated))
        replyAtMs=nowMs; lastAdvice=advice
    }
}
