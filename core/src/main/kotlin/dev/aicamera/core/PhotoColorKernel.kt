package dev.aicamera.core

import kotlin.math.roundToInt

/** v1 SDR/sRGB display-referred grading. Temperature is a creative offset, not sensor Kelvin. */
class PhotoColorKernel(recipe: PhotoColor) {
    private val redOffset = (.08 * recipe.temperature - .04 * recipe.tint).toFloat()
    private val greenOffset = (.06 * recipe.tint).toFloat()
    private val blueOffset = (-.08 * recipe.temperature - .04 * recipe.tint).toFloat()
    private val contrast = recipe.contrast.toFloat()
    private val saturation = recipe.saturation.toFloat()
    private val highlights = recipe.highlights.toFloat() * .18f
    private val shadows = recipe.shadows.toFloat() * .18f
    private val neutral = recipe.neutral

    fun apply(pixels: IntArray, offset: Int = 0, count: Int = pixels.size - offset) {
        require(offset >= 0 && count >= 0 && offset <= pixels.size - count)
        if (neutral) return
        for (i in offset until offset + count) {
            val pixel = pixels[i]
            var r = (pixel shr 16 and 255) / 255f + redOffset
            var g = (pixel shr 8 and 255) / 255f + greenOffset
            var b = (pixel and 255) / 255f + blueOffset
            val luma = (.2126f * r + .7152f * g + .0722f * b).coerceIn(0f, 1f)
            val lift = shadows * (1f - luma) * (1f - luma) + highlights * luma * luma
            r = (r + lift - .5f) * contrast + .5f
            g = (g + lift - .5f) * contrast + .5f
            b = (b + lift - .5f) * contrast + .5f
            val gray = .2126f * r + .7152f * g + .0722f * b
            fun channel(value: Float) = ((gray + (value - gray) * saturation).coerceIn(0f, 1f) * 255f).roundToInt()
            pixels[i] = (pixel and -0x1000000) or (channel(r) shl 16) or (channel(g) shl 8) or channel(b)
        }
    }

    companion object {
        const val VERSION = 1
        /** Same operations/order as apply(); instrumented tests compare rendered output to CPU pixels. */
        val glsl = """
            uniform vec3 uOffset;
            uniform vec4 uTone;
            vec3 grade(vec3 color) {
                vec3 c = color + uOffset;
                vec3 weights = vec3(0.2126, 0.7152, 0.0722);
                float luma = clamp(dot(c, weights), 0.0, 1.0);
                float lift = 0.18 * (uTone.w * (1.0-luma) * (1.0-luma) + uTone.z * luma * luma);
                c = (c + lift - 0.5) * uTone.x + 0.5;
                float gray = dot(c, weights);
                return clamp(vec3(gray) + (c-vec3(gray))*uTone.y, 0.0, 1.0);
            }
        """.trimIndent()
    }
}
