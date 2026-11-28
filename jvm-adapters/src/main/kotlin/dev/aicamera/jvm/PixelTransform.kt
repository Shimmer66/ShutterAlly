package dev.aicamera.jvm

import java.awt.image.BufferedImage
import java.awt.image.ComponentSampleModel
import java.awt.image.DataBufferByte
import kotlin.math.roundToInt

/** Bulk row conversion plus integer lookup tables; no allocation per pixel. */
internal object PixelTransform {
    fun apply(source: BufferedImage, orientation: Int, warmStrength: Double? = null): BufferedImage {
        require(orientation in 1..8)
        require(warmStrength == null || warmStrength in 0.0..1.0)
        if (orientation == 1 && warmStrength == null) return source
        val lookup = warmStrength?.let(::WarmLookup)
        // Custom rasters can interpret a DataBuffer offset differently from public RGB access.
        // Restrict direct access to zero-offset storage; use the generic path otherwise.
        val directBgr = source.type == BufferedImage.TYPE_3BYTE_BGR &&
            (source.raster.dataBuffer as DataBufferByte).offset == 0
        if (orientation == 1 && directBgr) {
            lookup!!.applyBgr(source)
            return source
        }
        val width = source.width
        val height = source.height
        val row = IntArray(width)
        if (orientation == 1) {
            for (y in 0 until height) {
                source.getRGB(0, y, width, 1, row, 0, width)
                for (x in row.indices) row[x] = lookup!!.color(row[x])
                source.setRGB(0, y, width, 1, row, 0, width)
            }
            return source
        }
        val outputWidth = if (orientation >= 5) height else width
        val outputHeight = if (orientation >= 5) width else height
        val output = BufferedImage(outputWidth, outputHeight, BufferedImage.TYPE_3BYTE_BGR)
        // Only access the known compact destination, never an arbitrary source raster.
        val pixels = (output.raster.dataBuffer as DataBufferByte).data
        if (directBgr) {
            rotateBgr(source, pixels, orientation, lookup)
            return output
        }
        val stride = destinationStride(orientation, height)
        for (y in 0 until height) {
            source.getRGB(0, y, width, 1, row, 0, width)
            var destination = destinationStart(orientation, width, height, y)
            for (x in row.indices) {
                val color = lookup?.color(row[x]) ?: row[x]
                val offset = destination * 3
                pixels[offset] = color.toByte()
                pixels[offset + 1] = (color ushr 8).toByte()
                pixels[offset + 2] = (color ushr 16).toByte()
                destination += stride
            }
        }
        return output
    }

    private fun destinationStart(orientation: Int, width: Int, height: Int, y: Int): Int = when (orientation) {
        2 -> y * width + width - 1
        3 -> (height - 1 - y) * width + width - 1
        4 -> (height - 1 - y) * width
        5 -> y
        6 -> height - 1 - y
        7 -> (width - 1) * height + height - 1 - y
        else -> (width - 1) * height + y
    }

    private fun destinationStride(orientation: Int, height: Int): Int = when (orientation) {
        2, 3 -> -1
        4 -> 1
        5, 6 -> height
        else -> -height
    }

    private val identity = IntArray(256) { it }

    private fun rotateBgr(source: BufferedImage, output: ByteArray, orientation: Int, lookup: WarmLookup?) {
        val raster = source.raster
        val model = raster.sampleModel as ComponentSampleModel
        val buffer = raster.dataBuffer as DataBufferByte
        val data = buffer.data
        val bands = model.bandOffsets
        val origin = buffer.offset - raster.sampleModelTranslateY * model.scanlineStride -
            raster.sampleModelTranslateX * model.pixelStride
        val red = lookup?.red ?: identity
        val green = lookup?.green ?: identity
        val blue = lookup?.blue ?: identity
        val width = source.width
        val height = source.height
        val stride = destinationStride(orientation, height) * 3
        // Keep both source and destination tiles in cache for transposed orientations.
        for (tileY in 0 until height step 32) for (tileX in 0 until width step 32) {
            val endX = minOf(tileX + 32, width)
            for (y in tileY until minOf(tileY + 32, height)) {
                var input = origin + y * model.scanlineStride + tileX * model.pixelStride
                var destination = (destinationStart(orientation, width, height, y) +
                    tileX * destinationStride(orientation, height)) * 3
                for (x in tileX until endX) {
                    output[destination] = blue[data[input + bands[2]].toInt() and 255].toByte()
                    output[destination + 1] = green[data[input + bands[1]].toInt() and 255].toByte()
                    output[destination + 2] = red[data[input + bands[0]].toInt() and 255].toByte()
                    input += model.pixelStride
                    destination += stride
                }
            }
        }
    }

    private class WarmLookup(strength: Double) {
        // Preserve the reference operation order and rounding exactly.
        val red = IntArray(256) { (it + (255 - it) * .15 * strength).roundToInt().coerceIn(0,255) }
        val green = IntArray(256) { (it + (255 - it) * .03 * strength).roundToInt().coerceIn(0,255) }
        val blue = IntArray(256) { (it * (1 - .12 * strength)).roundToInt().coerceIn(0,255) }
        fun applyBgr(image: BufferedImage) {
            val raster = image.raster
            val model = raster.sampleModel as ComponentSampleModel
            val buffer = raster.dataBuffer as DataBufferByte
            val data = buffer.data
            val bands = model.bandOffsets
            // Include the raster translation and buffer offset so child images keep their bounds.
            val origin = buffer.offset - raster.sampleModelTranslateY * model.scanlineStride -
                raster.sampleModelTranslateX * model.pixelStride
            for (y in 0 until image.height) {
                var pixel = origin + y * model.scanlineStride
                repeat(image.width) {
                    data[pixel + bands[0]] = red[data[pixel + bands[0]].toInt() and 255].toByte()
                    data[pixel + bands[1]] = green[data[pixel + bands[1]].toInt() and 255].toByte()
                    data[pixel + bands[2]] = blue[data[pixel + bands[2]].toInt() and 255].toByte()
                    pixel += model.pixelStride
                }
            }
        }
        fun color(rgb: Int): Int = (255 shl 24) or (red[rgb ushr 16 and 255] shl 16) or
            (green[rgb ushr 8 and 255] shl 8) or blue[rgb and 255]
    }
}
