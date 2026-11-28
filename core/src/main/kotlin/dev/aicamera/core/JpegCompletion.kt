package dev.aicamera.core

import java.io.InputStream

/** Checks the main JPEG through EOI. An embedded thumbnail or vendor footer is not the main image. */
object JpegCompletion {
    fun complete(source: InputStream): Boolean {
        val input = MarkerReader(source)
        if (input.byte() != 0xff || input.byte() != 0xd8) return false
        var entropy = false
        var frame = false
        var scan = false
        while (true) {
            if (entropy) {
                if (!input.findMarkerPrefix()) return false
            } else if (input.byte() != 0xff) return false

            var marker = input.byte()
            while (marker == 0xff) marker = input.byte()
            when {
                marker < 0 -> return false
                entropy && (marker == 0 || marker in 0xd0..0xd7) -> continue
                marker == 0xd9 -> return frame && scan
                marker == 0xd8 || marker == 0 || marker in 0xd0..0xd7 -> return false
                marker == 1 -> continue
            }
            val high = input.byte()
            val low = input.byte()
            if (high < 0 || low < 0) return false
            val length = (high shl 8 or low) - 2
            if (length < 0 || !input.skip(length)) return false
            if (marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc) frame = true
            if (marker == 0xda) scan = true
            entropy = marker == 0xda || marker == 0xdc && entropy
        }
    }

    private class MarkerReader(private val source: InputStream) {
        private val block = ByteArray(64 * 1024)
        private var position = 0
        private var limit = 0

        private fun refill(): Boolean {
            position = 0
            limit = source.read(block)
            return limit > 0
        }

        fun byte(): Int {
            if (position >= limit && !refill()) return -1
            return block[position++].toInt() and 255
        }

        // Entropy data occupies most of a photo. Scan bytes in the current block without stream calls.
        fun findMarkerPrefix(): Boolean {
            do {
                var cursor = position
                while (cursor < limit && block[cursor] != 0xff.toByte()) cursor++
                if (cursor < limit) {
                    position = cursor + 1
                    return true
                }
            } while (refill())
            return false
        }

        fun skip(length: Int): Boolean {
            var remaining = length
            while (remaining > 0) {
                if (position >= limit && !refill()) return false
                val count = minOf(remaining, limit - position)
                position += count
                remaining -= count
            }
            return true
        }
    }
}
