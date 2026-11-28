package dev.aicamera.jvm

import java.awt.image.BufferedImage
import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Bounded JPEG APP1/TIFF orientation reader; no full-pixel allocation. */
internal object ExifOrientation {
    fun read(input: InputStream): Int {
        val data=DataInputStream(input)
        if(data.readUnsignedShort()!=0xffd8) return 1
        while(true) {
            if(data.readUnsignedByte()!=0xff) return 1
            var marker=data.readUnsignedByte();while(marker==0xff) marker=data.readUnsignedByte()
            if(marker==0xda || marker==0xd9) return 1
            if(marker in 0xd0..0xd7 || marker==0x01) continue
            val size=data.readUnsignedShort()-2;require(size>=0) { "Invalid JPEG segment" }
            val segment=ByteArray(size);data.readFully(segment)
            if(marker!=0xe1 || size<6 || !segment.copyOfRange(0,6).contentEquals(byteArrayOf(69,120,105,102,0,0))) continue
            val tiff=ByteBuffer.wrap(segment,6,size-6).slice()
            require(tiff.limit()>=8) { "Truncated EXIF" }
            val a=tiff.get(0).toInt() and 255;val b=tiff.get(1).toInt() and 255
            tiff.order(when { a==0x49 && b==0x49 -> ByteOrder.LITTLE_ENDIAN;a==0x4d && b==0x4d -> ByteOrder.BIG_ENDIAN;else -> error("Invalid EXIF byte order") })
            require(tiff.getShort(2).toInt()==42)
            val offset=tiff.getInt(4);require(offset>=8 && offset<=tiff.limit()-2)
            val entries=tiff.getShort(offset).toInt() and 65535
            repeat(entries) { index ->
                val pos=offset.toLong()+2+index*12L;require(pos<=tiff.limit()-12L) { "Truncated EXIF directory" }
                val p=pos.toInt()
                if((tiff.getShort(p).toInt() and 65535)==0x112) {
                    require((tiff.getShort(p+2).toInt() and 65535)==3 && tiff.getInt(p+4)==1)
                    val result=tiff.getShort(p+8).toInt() and 65535;require(result in 1..8);return result
                }
            }
            return 1
        }
    }
    fun apply(image: BufferedImage,orientation: Int): BufferedImage = PixelTransform.apply(image,orientation)
}
