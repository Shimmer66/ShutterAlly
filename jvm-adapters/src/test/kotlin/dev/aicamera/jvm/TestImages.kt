package dev.aicamera.jvm

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

fun testJpeg(background: Color = Color(70,110,160)): ByteArray {
    val image=BufferedImage(24,32,BufferedImage.TYPE_INT_RGB)
    val graphics=image.createGraphics()
    try { graphics.color=background;graphics.fillRect(0,0,24,32);graphics.color=Color(180,140,100);graphics.fillRect(8,6,9,18) }
    finally { graphics.dispose() }
    return ByteArrayOutputStream().use { check(ImageIO.write(image,"jpeg",it));it.toByteArray() }
}
