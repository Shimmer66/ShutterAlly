package dev.aicamera.core

import java.nio.ByteBuffer
import kotlin.math.*

/** Statistics of the graded SDR preview, not a RAW exposure measurement. */
data class PreviewHistogram(val bins: IntArray, val clippedChannels: Int, val shadows: Int, val pixels: Int) {
    companion object {
        fun fromRgba(rgba: ByteBuffer, pixels: Int): PreviewHistogram {
            require(pixels in 1..65536 && rgba.remaining() >= pixels * 4)
            val bins=IntArray(64);var clippedChannels=0;var shadows=0
            repeat(pixels) {
                val r=rgba.get().toInt() and 255;val g=rgba.get().toInt() and 255;val b=rgba.get().toInt() and 255;rgba.get()
                bins[((77*r+150*g+29*b) shr 8) shr 2]++
                if(maxOf(r,g,b)>=250) clippedChannels++
                if(maxOf(r,g,b)<=5) shadows++
            }
            return PreviewHistogram(bins,clippedChannels,shadows,pixels)
        }
    }
}

object PhotoLevel {
    /** Gravity projected onto the display plane. Flat devices have no reliable horizon. */
    fun degrees(x: Float,y: Float,z: Float,displayRotation: Int): Float? {
        require(displayRotation in listOf(0,90,180,270))
        if(!x.isFinite() || !y.isFinite() || !z.isFinite()) return null
        val projected=hypot(x.toDouble(),y.toDouble())
        val total=sqrt(x.toDouble()*x+y.toDouble()*y+z.toDouble()*z)
        if(total<1 || projected/total<.25) return null
        val angle=Math.toDegrees(atan2(-x.toDouble(),y.toDouble()))+displayRotation
        return (((angle+90)%180+180)%180-90).toFloat()
    }
}
