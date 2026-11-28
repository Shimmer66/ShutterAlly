package dev.aicamera.core

import kotlinx.serialization.Serializable

@Serializable enum class PhotoAspect(val label: String, val landscapeRatio: Double) {
    FOUR_THREE("4:3",4.0/3), SIXTEEN_NINE("16:9",16.0/9), SQUARE("1:1",1.0)
}
@Serializable data class DailyPhotoSettings(val aspect: PhotoAspect=PhotoAspect.FOUR_THREE, val timerSeconds: Int=0,
    val width: Int?=null, val height: Int?=null, val jpegQuality: Int=95) {
    init {
        require(timerSeconds in setOf(0,3,10))
        require(jpegQuality in 80..100)
        require((width==null)==(height==null))
        if (width!=null && height!=null) require(width>0 && height>0 && width.toLong()*height<=40_000_000)
    }
}
object PhotoViewfinderGeometry {
    fun fit(width: Int, height: Int, aspect: PhotoAspect, landscape: Boolean): Pair<Int,Int> {
        require(width>0 && height>0)
        val ratio=if (landscape) aspect.landscapeRatio else 1/aspect.landscapeRatio
        return if (width.toDouble()/height>ratio) (height*ratio).toInt().coerceAtLeast(1) to height
            else width to (width/ratio).toInt().coerceAtLeast(1)
    }
}

/** Countdown deadlines are monotonic and consumable only once. Cancellation invalidates old ticks. */
class PhotoCountdown {
    private var epoch=0L
    private var deadline: Long?=null
    fun start(seconds: Int, nowMs: Long): Long {
        require(seconds in setOf(3,10) && nowMs>=0)
        epoch=Math.addExact(epoch,1); deadline=Math.addExact(nowMs,seconds*1000L); return epoch
    }
    fun cancel() { epoch=Math.addExact(epoch,1); deadline=null }
    fun active()=deadline!=null
    fun remaining(token: Long, nowMs: Long): Int? {
        if (token!=epoch || deadline==null) return null
        return (((deadline!!-nowMs).coerceAtLeast(0)+999)/1000).toInt()
    }
    fun consume(token: Long, nowMs: Long): Boolean {
        if (remaining(token,nowMs)!=0) return false
        deadline=null; return true
    }
}
