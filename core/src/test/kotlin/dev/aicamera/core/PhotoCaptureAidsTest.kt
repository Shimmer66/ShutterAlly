package dev.aicamera.core

import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PhotoCaptureAidsTest {
    @Test fun histogramCountsLuminanceBinsAndClippedChannelsWithoutChangingPixels() {
        val bytes=byteArrayOf(0,0,0,-1,-1,-1,-1,-1,-1,0,0,-1)
        val before=bytes.copyOf()
        val result=PreviewHistogram.fromRgba(ByteBuffer.wrap(bytes),3)
        assertEquals(3,result.bins.sum());assertEquals(1,result.bins[0]);assertEquals(1,result.bins[63]);assertEquals(1,result.bins[19])
        assertEquals(2,result.clippedChannels);assertEquals(1,result.shadows);assertArrayEquals(before,bytes)
        assertThrows(IllegalArgumentException::class.java) { PreviewHistogram.fromRgba(ByteBuffer.allocate(3),1) }
    }
    @Test fun horizonRemainsLevelAcrossAllDisplayRotations() {
        for((rotation,vector) in listOf(0 to floatArrayOf(0f,9.8f,0f),90 to floatArrayOf(9.8f,0f,0f),
            180 to floatArrayOf(0f,-9.8f,0f),270 to floatArrayOf(-9.8f,0f,0f))) {
            assertEquals(0f,PhotoLevel.degrees(vector[0],vector[1],vector[2],rotation)!!,.001f)
        }
        assertEquals(-45f,PhotoLevel.degrees(5f,5f,0f,0)!!,.001f)
        assertNull(PhotoLevel.degrees(0f,0f,9.8f,0));assertNull(PhotoLevel.degrees(Float.NaN,1f,0f,0))
    }
}
