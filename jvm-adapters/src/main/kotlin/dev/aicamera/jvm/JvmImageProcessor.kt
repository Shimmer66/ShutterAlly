package dev.aicamera.jvm

import dev.aicamera.core.*
import java.io.InputStream
import java.util.concurrent.Semaphore
import javax.imageio.ImageIO
import javax.imageio.ImageTypeSpecifier
import javax.imageio.stream.FileImageInputStream
import javax.imageio.stream.FileImageOutputStream

class ImageDecodeException(message: String,cause: Exception): IllegalArgumentException(message,cause)
data class RenderedPhoto(val payload: PayloadRef, val width: Int, val height: Int)

/** CPU reference adapter, isolated from the Android-compatible domain module. */
class JvmImageProcessor(private val assets: FileAssets) {
    companion object { private val pixels=Semaphore(1,true) }
    private fun <T> decodeStage(block: ()->T): T = try { block() }
        catch(e: Exception) { throw ImageDecodeException("Image decode/metadata validation failed",e) }

    fun render(projectId: String, assetId: String, original: PayloadRef, recipe: Recipe): RenderedPhoto {
        require(recipe.style in setOf("warm","neutral"))
        pixels.acquire()
        try {
            val (decoded,orientation)=assets.withVerifiedFile(original) { file ->
                FileImageInputStream(file.toFile()).use { stream ->
                    decodeStage {
                        // Parse metadata and pixels through one seekable descriptor after one integrity check.
                        val input=object: InputStream() {
                            override fun read()=stream.read()
                            override fun read(bytes: ByteArray,offset: Int,length: Int)=stream.read(bytes,offset,length)
                        }
                        val orientation=ExifOrientation.read(input)
                        stream.seek(0)
                        val readers=ImageIO.getImageReaders(stream)
                        check(readers.hasNext()) { "Unsupported or corrupt image" }
                        val reader=readers.next()
                        try {
                            reader.input=stream
                            val width=reader.getWidth(0);val height=reader.getHeight(0)
                            require(width>0 && height>0 && width.toLong()*height<=20_000_000L) { "Prototype image limit: 20 megapixels" }
                            val image=reader.read(0) ?: error("Image decoding failed")
                            image to orientation
                        } finally { reader.dispose() }
                    }
                }
            }
            val strength=if(recipe.style=="warm") recipe.strength else null
            val image=PixelTransform.apply(decoded,orientation,strength)
            val payload=assets.putRenderedFile(projectId,assetId,recipe.revision) { file ->
                val writers=ImageIO.getImageWriters(ImageTypeSpecifier.createFromRenderedImage(image),"jpeg")
                check(writers.hasNext()) { "No JPEG encoder for this image type" }
                val writer=writers.next()
                try {
                    FileImageOutputStream(file.toFile()).use { output ->
                        writer.output=output
                        writer.write(image)
                    }
                } finally { writer.dispose() }
            }
            return RenderedPhoto(payload,image.width,image.height)
        } finally { pixels.release() }
    }
}
