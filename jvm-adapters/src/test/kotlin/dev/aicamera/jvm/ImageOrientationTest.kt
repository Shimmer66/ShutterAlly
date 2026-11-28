package dev.aicamera.jvm

import dev.aicamera.core.Recipe
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*

class ImageOrientationTest {
    @TempDir lateinit var dir: Path
    @Test fun `JPEG EXIF clockwise orientation changes output dimensions`() {
        val bytes=testJpeg();val tiff=ByteBuffer.allocate(26).order(ByteOrder.LITTLE_ENDIAN)
        tiff.put(0x49.toByte()).put(0x49.toByte()).putShort(42).putInt(8).putShort(1)
        tiff.putShort(0x112).putShort(3).putInt(1).putShort(6).putShort(0).putInt(0)
        val app1=byteArrayOf(69,120,105,102,0,0)+tiff.array();val length=app1.size+2
        val jpeg=bytes.copyOfRange(0,2)+byteArrayOf(0xff.toByte(),0xe1.toByte(),(length ushr 8).toByte(),length.toByte())+app1+bytes.copyOfRange(2,bytes.size)
        val assets=FileAssets(dir);val original=assets.putOriginal("p","a",jpeg)
        val result=JvmImageProcessor(assets).render("p","a",original,Recipe("neutral",style="neutral"))
        assertEquals(32,result.width);assertEquals(24,result.height)
    }
    @Test fun `warm reference style changes pixels while retaining original bytes`() {
        val assets=FileAssets(dir);val original=assets.putOriginal("p","a",testJpeg())
        val before=assets.withReadLease(original) { javax.imageio.ImageIO.read(it) }.getRGB(1,1)
        val rendered=JvmImageProcessor(assets).render("p","a",original,Recipe("warm-full",strength=1.0))
        val after=assets.withReadLease(rendered.payload) { javax.imageio.ImageIO.read(it) }.getRGB(1,1)
        assertTrue((after ushr 16 and 255) > (before ushr 16 and 255)+10)
        assertTrue((after and 255) < (before and 255)-8)
        assertTrue(assets.available(original));assertNotEquals(original.sha256,rendered.payload.sha256)
    }
    @Test fun `all mirrored and rotated variants preserve each source pixel exactly once`() {
        val image=BufferedImage(2,3,BufferedImage.TYPE_INT_RGB)
        for(y in 0..2) for(x in 0..1) image.setRGB(x,y,(y*2+x+1)*10000)
        val expected=listOf(
            listOf(listOf(1,2),listOf(3,4),listOf(5,6)),listOf(listOf(2,1),listOf(4,3),listOf(6,5)),
            listOf(listOf(6,5),listOf(4,3),listOf(2,1)),listOf(listOf(5,6),listOf(3,4),listOf(1,2)),
            listOf(listOf(1,3,5),listOf(2,4,6)),listOf(listOf(5,3,1),listOf(6,4,2)),
            listOf(listOf(6,4,2),listOf(5,3,1)),listOf(listOf(2,4,6),listOf(1,3,5)))
        for(o in 1..8) {
            val result=ExifOrientation.apply(image,o)
            val actual=(0 until result.height).map { y -> (0 until result.width).map { x -> (result.getRGB(x,y) and 0xffffff)/10000 } }
            assertEquals(expected[o-1],actual,"orientation $o")
        }
    }
}
