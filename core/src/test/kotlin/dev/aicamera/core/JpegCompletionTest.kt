package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class JpegCompletionTest {
    private fun bytes(vararg values: Int)=values.map { it.toByte() }.toByteArray()
    private val head=bytes(0xff,0xd8,0xff,0xc0,0,2,0xff,0xda,0,2)
    private fun complete(value: ByteArray)=JpegCompletion.complete(value.inputStream())
    @Test fun requiresMainFrameScanAndEndMarker() {
        assertFalse(complete(bytes(0xff,0xd8,0xff,0xd9)))
        assertFalse(complete(head+bytes(5,6,0xff)))
        assertTrue(complete(head+bytes(5,6,0xff,0xd9)))
    }
    @Test fun footerAfterCompleteImageDoesNotMakeAValidCaptureDisappear() {
        assertTrue(complete(head+bytes(5,6,0xff,0xd9)+ByteArray(1000)))
    }
    @Test fun embeddedExifThumbnailEndMarkerDoesNotValidateTruncatedMainImage() {
        val embedded=bytes(0xff,0xd8,0xff,0xe1,0,6,0xff,0xd9,0,0)+head.drop(2).toByteArray()
        assertFalse(complete(embedded+bytes(1,2,3)))
        assertTrue(complete(embedded+bytes(1,2,3,0xff,0xd9)))
    }
    @Test fun byteStuffingAndRestartMarkersAreNotMainImageEnds() {
        assertFalse(complete(head+bytes(1,0xff,0,0xd9,0xff,0xd0,2)))
        assertTrue(complete(head+bytes(1,0xff,0,0xd9,0xff,0xd0,2,0xff,0xd9)))
    }
    @Test fun progressiveScansAndTruncatedSegmentsAreHandled() {
        val scans=head+bytes(5,0xff,0xc4,0,4,0xff,0xd9,0xff,0xda,0,2,6,0xff,0xd9)
        assertTrue(complete(scans))
        assertFalse(complete(bytes(0xff,0xd8,0xff,0xe1,0,10,1,2)))
        assertFalse(complete(bytes(0xff,0xd8,0xff,0xe1,0,1)))
    }
    @Test fun markerPrefixStuffingAndSegmentLengthCanSplitAcrossReadBoundaries() {
        val scanToBoundary = head + ByteArray(64 * 1024 - head.size - 1)
        assertTrue(complete(scanToBoundary + bytes(0xff,0xd9)))
        assertFalse(complete(scanToBoundary + bytes(0xff,0,0xd9)))
        assertFalse(complete(scanToBoundary + bytes(0xff,0xff)))
        val segments = head + bytes(0xff,0xc4,0,4,0xff,0xd9,0xff,0xda,0,2,0xff,0xd1,0xff,0xd9)
        val shortReads = object : java.io.ByteArrayInputStream(segments) {
            override fun read(target: ByteArray, offset: Int, length: Int) = super.read(target, offset, minOf(length, 1))
        }
        assertTrue(JpegCompletion.complete(shortReads))
    }
}
