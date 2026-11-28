package dev.aicamera.core

import kotlinx.serialization.Serializable

@Serializable data class PhotoCrop(val left: Double = 0.0, val top: Double = 0.0,
    val right: Double = 1.0, val bottom: Double = 1.0) {
    init { require(left in 0.0..1.0 && top in 0.0..1.0 && right in 0.0..1.0 && bottom in 0.0..1.0 &&
        right - left >= .01 - 1e-9 && bottom - top >= .01 - 1e-9) }
    val full: Boolean get() = this == PhotoCrop()
}
/** Local, non-destructive overlays. Coordinates are normalized to the rendered photo. */
@Serializable data class PhotoSticker(val id: String, val x: Double = .5, val y: Double = .5,
    val scale: Double = 1.0, val rotation: Double = 0.0) {
    init {
        require(id.isNotBlank() && id.length <= 32)
        require(x in 0.0..1.0 && y in 0.0..1.0 && scale in .25..4.0 && rotation.isFinite())
    }
}
/** User-authored text overlays. Coordinates are normalized to the rendered photo. */
@Serializable data class PhotoText(val text: String, val x: Double = .5, val y: Double = .86,
    val scale: Double = 1.0, val color: Int = -1, val rotation: Double = 0.0) {
    init {
        require(text.isNotBlank() && text.length <= 80 && text.none { it.isISOControl() && it != '\n' && it != '\t' })
        require(x in 0.0..1.0 && y in 0.0..1.0 && scale in .5..3.0 && rotation.isFinite())
    }
}
@Serializable data class PhotoEdit(val color: PhotoColor = PhotoColor(), val crop: PhotoCrop = PhotoCrop(),
    val quarterTurns: Int = 0, val kernelVersion: Int = PhotoColorKernel.VERSION, val jpegQuality: Int=95,
    val styleId: String = "none", val stickers: List<PhotoSticker> = emptyList(), val texts: List<PhotoText> = emptyList()) {
    init {
        require(quarterTurns in 0..3 && kernelVersion == PhotoColorKernel.VERSION && jpegQuality in 80..100)
        require(styleId.isNotBlank() && styleId.length <= 32 && stickers.size <= 16 && texts.size <= 8)
    }
    val original: Boolean get() = color.neutral && crop.full && quarterTurns == 0 && styleId == "none" && stickers.isEmpty() && texts.isEmpty()
}
