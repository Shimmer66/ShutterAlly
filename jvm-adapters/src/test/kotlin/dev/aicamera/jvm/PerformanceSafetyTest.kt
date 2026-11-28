package dev.aicamera.jvm

import dev.aicamera.core.*
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.awt.image.Raster
import java.awt.Point
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PerformanceSafetyTest {
    @TempDir lateinit var directory: Path

    private fun source(type: Int,child: Boolean): BufferedImage {
        val image=BufferedImage(19,17,type)
        for(y in 0 until 17) for(x in 0 until 19) {
            image.setRGB(x,y,(((x*47+y*31) and 255) shl 24) or
                (((x*17+y*37) and 255) shl 16) or (((x*83+y*7) and 255) shl 8) or ((x*59+y*23) and 255))
        }
        return if(child) image.getSubimage(2,3,13,11) else image
    }

    /** Deliberately retain the old slow formula as a golden reference, independent of the LUT path. */
    private fun reference(source: BufferedImage,orientation: Int,strength: Double?): BufferedImage {
        val w=source.width;val h=source.height
        val image=if(orientation==1) source else BufferedImage(if(orientation>=5) h else w,if(orientation>=5) w else h,BufferedImage.TYPE_INT_RGB)
        if(orientation!=1) for(y in 0 until h) for(x in 0 until w) {
            val (dx,dy)=when(orientation) {
                2->w-1-x to y;3->w-1-x to h-1-y;4->x to h-1-y;5->y to x
                6->h-1-y to x;7->h-1-y to w-1-x;else->y to w-1-x
            }
            image.setRGB(dx,dy,source.getRGB(x,y))
        }
        if(strength!=null) for(y in 0 until image.height) for(x in 0 until image.width) {
            val c=image.getRGB(x,y);val r=c ushr 16 and 255;val g=c ushr 8 and 255;val b=c and 255
            image.setRGB(x,y,(255 shl 24) or ((r+(255-r)*.15*strength).roundToInt().coerceIn(0,255) shl 16) or
                ((g+(255-g)*.03*strength).roundToInt().coerceIn(0,255) shl 8) or (b*(1-.12*strength)).roundToInt().coerceIn(0,255))
        }
        return image
    }

    @Test fun `bulk and fused transforms preserve reference pixels for every orientation and common raster layout`() {
        for(type in listOf(BufferedImage.TYPE_INT_RGB,BufferedImage.TYPE_3BYTE_BGR,BufferedImage.TYPE_BYTE_GRAY,BufferedImage.TYPE_INT_ARGB)) {
            for(child in listOf(false,true)) for(orientation in 1..8) for(strength in listOf(null,0.0,.1,.35,.5,1.0)) {
                val expected=reference(source(type,child),orientation,strength)
                val actual=PixelTransform.apply(source(type,child),orientation,strength)
                assertEquals(expected.width,actual.width);assertEquals(expected.height,actual.height)
                val expectedPixels=expected.getRGB(0,0,expected.width,expected.height,null,0,expected.width)
                val actualPixels=actual.getRGB(0,0,actual.width,actual.height,null,0,actual.width)
                assertArrayEquals(expectedPixels,actualPixels,"type=$type child=$child orientation=$orientation strength=$strength")
            }
        }
    }

    @Test fun `tiled BGR transforms handle partial tiles buffer offsets and parent bounds`() {
        fun parent(offset: Int): BufferedImage {
            val width=69;val height=67;val stride=width*3+7
            val data=ByteArray(offset+height*stride)
            val buffer=DataBufferByte(data,data.size-offset,offset)
            val raster=Raster.createInterleavedRaster(buffer,width,height,stride,3,intArrayOf(2,1,0),Point(0,0))
            val color=BufferedImage(1,1,BufferedImage.TYPE_3BYTE_BGR).colorModel
            return BufferedImage(color,raster,false,null).also { image ->
                assertEquals(BufferedImage.TYPE_3BYTE_BGR,image.type)
                for(y in 0 until height) for(x in 0 until width) image.setRGB(x,y,(x*73811+y*53173) and 0xffffff)
            }
        }
        for(offset in listOf(0,13)) for(orientation in 1..8) for(strength in listOf(null,.35,1.0)) {
            val original=parent(offset);val before=original.getRGB(0,0,69,67,null,0,69)
            val expected=reference(parent(offset).getSubimage(3,2,61,59),orientation,strength)
            val actual=PixelTransform.apply(original.getSubimage(3,2,61,59),orientation,strength)
            assertArrayEquals(expected.getRGB(0,0,expected.width,expected.height,null,0,expected.width),
                actual.getRGB(0,0,actual.width,actual.height,null,0,actual.width),"offset=$offset orientation=$orientation strength=$strength")
            for(y in 0 until 67) for(x in 0 until 69) {
                if(orientation!=1 || x !in 3 until 64 || y !in 2 until 61)
                    assertEquals(before[y*69+x],original.getRGB(x,y),"parent $x,$y orientation=$orientation")
            }
        }
    }

    @Test fun `file encoded JPEG matches the former memory encoder for all orientations`() {
        val jpeg=testJpeg()
        val assets=FileAssets(directory.resolve("encoded"))
        for(orientation in 1..8) for(strength in listOf(null,.35,1.0)) {
            val exif=byteArrayOf(-1,-31,0,34,69,120,105,102,0,0,73,73,42,0,8,0,0,0,1,0,18,1,3,0,1,0,0,0,orientation.toByte(),0,0,0,0,0,0,0)
            val bytes=jpeg.copyOfRange(0,2)+exif+jpeg.copyOfRange(2,jpeg.size)
            val ref=assets.putOriginal("p","a$orientation",bytes)
            val expectedImage=reference(ImageIO.read(ByteArrayInputStream(bytes)),orientation,strength)
            val expected=ByteArrayOutputStream().use { out -> assertTrue(ImageIO.write(expectedImage,"jpeg",out));out.toByteArray() }
            val recipe=Recipe("r${strength?:"neutral"}".replace('.','_'),if(strength==null) "neutral" else "warm",strength?:0.0)
            val rendered=JvmImageProcessor(assets).render("p","a$orientation",ref,recipe)
            assertArrayEquals(expected,Files.readAllBytes(assets.absolute(rendered.payload)),"orientation=$orientation strength=$strength")
        }
    }

    @Test fun `generated render failure and collisions preserve immutable data and clean temporary files`() {
        val assets=FileAssets(directory.resolve("generated"))
        assertThrows(IOException::class.java) {
            assets.putRenderedFile("p","a","first") { Files.writeString(it,"partial");throw IOException("encoder failed") }
        }
        assertFalse(Files.exists(directory.resolve("generated/p/a/renders/first.jpg")))
        val expected=assets.putRenderedFile("p","a","r") { Files.writeString(it,"complete") }
        assertEquals(expected,assets.putRenderedFile("p","a","r") { Files.writeString(it,"complete") })
        assertThrows(IllegalStateException::class.java) {
            assets.putRenderedFile("p","a","r") { Files.writeString(it,"different") }
        }
        assertTrue(assets.available(expected))
        assertEquals("complete",Files.readString(assets.absolute(expected)))
        assertEquals(0,Files.walk(assets.root).use { files -> files.filter { it.fileName.toString().startsWith(".write-") }.count() })
    }

    @Test fun `oversized generated render is rejected before replacing the existing asset`() {
        val assets=FileAssets(directory.resolve("limited"))
        val expected=assets.putRenderedFile("p","a","r") { Files.writeString(it,"complete") }
        assertThrows(IllegalArgumentException::class.java) {
            assets.putRenderedFile("p","a","r") { path ->
                RandomAccessFile(path.toFile(),"rw").use { it.setLength(64L*1024*1024+1) }
            }
        }
        assertTrue(assets.available(expected))
        assertEquals(0,Files.walk(assets.root).use { files -> files.filter { it.fileName.toString().startsWith(".write-") }.count() })
    }

    @Test fun `slow encoding does not block verified reads of an existing asset`() {
        val assets=FileAssets(directory.resolve("concurrent"))
        val original=assets.putOriginal("p","a",byteArrayOf(1,2,3))
        val entered=CountDownLatch(1);val finish=CountDownLatch(1)
        val threads=Executors.newFixedThreadPool(2)
        try {
            val encoding=threads.submit<PayloadRef> {
                assets.putRenderedFile("p","a","r") { path ->
                    entered.countDown()
                    check(finish.await(20,TimeUnit.SECONDS))
                    Files.writeString(path,"encoded")
                }
            }
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertTrue(threads.submit<Boolean> { assets.available(original) }.get(5,TimeUnit.SECONDS))
            finish.countDown()
            assertTrue(assets.available(encoding.get(5,TimeUnit.SECONDS)))
        } finally { finish.countDown();threads.shutdownNow() }
    }

    @Test fun `streamed and byte array fingerprints agree with standard SHA256`() {
        for(size in listOf(0,1,65535,65536,65537,200001)) {
            val bytes=ByteArray(size) { (it*31).toByte() };val path=directory.resolve("payload-$size")
            Files.write(path,bytes)
            val expected=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            assertEquals(expected,sha256(bytes));assertEquals(expected,sha256(path))
        }
    }

    @Test fun `same sized corruption with restored modification time is still rejected`() {
        val assets=FileAssets(directory.resolve("private"));val bytes=ByteArray(200000) { it.toByte() }
        val ref=assets.putOriginal("p","a",bytes);val path=assets.absolute(ref);val time=Files.getLastModifiedTime(path)
        bytes[10000]=(bytes[10000].toInt() xor 1).toByte();Files.write(path,bytes);Files.setLastModifiedTime(path,time)
        assertFalse(assets.available(ref))
        assertThrows(IllegalStateException::class.java) { assets.withVerifiedFile(ref) { fail<Unit>("Changed file reached decoder") } }
    }

    @Test fun `failed streamed writes retain the previous target and remove temporary data`() {
        val target=directory.resolve("pending.jpg");Files.writeString(target,"previous")
        assertThrows(IOException::class.java) {
            AtomicFiles.write(target) { output -> output.write("partial".toByteArray());throw IOException("disk failure") }
        }
        assertEquals("previous",Files.readString(target))
        assertEquals(listOf("pending.jpg"),Files.list(directory).use { it.map { p->p.fileName.toString() }.toList() })
    }

    @Test fun `bad export source never replaces an already valid pending file`() {
        val expected=ByteArray(140000) { (it*7).toByte() }
        val ref=PayloadRef("payload",sha256(expected),expected.size.toLong())
        val job=ExportJob("export","p",ExportFamily("a","r","public"),0,ref)
        val library=FilePhotoLibrary(directory.resolve("library"));val handle=library.createPending(job)
        fun source(bytes: ByteArray)=object: PayloadSource {
            override fun available(payload: PayloadRef)=true
            override fun <T> withReadLease(payload: PayloadRef,action: (java.io.InputStream)->T): T = ByteArrayInputStream(bytes).use(action)
            override fun deleteProject(projectId: String)=Unit
        }
        library.write(handle,ref,source(expected))
        for(bad in listOf(expected.copyOf(100),expected+1.toByte(),expected.copyOf().also { it[3000]=9 })) {
            assertThrows(IllegalStateException::class.java) { library.write(handle,ref,source(bad)) }
            assertArrayEquals(expected,Files.readAllBytes(directory.resolve("library/pending/export.jpg")))
        }
        assertEquals(PublishResult.CONFIRMED,library.publish(handle))
        assertEquals(ref.sha256,library.inspect(handle).sha256)
    }

    @Test fun `no op transaction does not replace the durable state file`() {
        val root=directory.resolve("state")
        FileStateStore(root).use { store ->
            val path=root.resolve("state.json");val marker=FileTime.fromMillis(10000)
            Files.setLastModifiedTime(path,marker)
            val result=store.transaction { it to "unchanged" }
            assertEquals("unchanged",result);assertEquals(marker,Files.getLastModifiedTime(path))
        }
    }

    @Test fun `transaction persists an in place collection mutation rather than mistaking it for no op`() {
        FileStateStore(directory.resolve("state")).use { store ->
            store.transaction { it.copy(projects=mapOf("p" to ProjectRecord("p"))) to Unit }
            store.transaction { state ->
                @Suppress("UNCHECKED_CAST")
                (state.projects as MutableMap<String,ProjectRecord>)["q"]=ProjectRecord("q")
                state to Unit
            }
            assertEquals(setOf("p","q"),store.read().projects.keys)
        }
    }

    @Test fun `legacy pretty printed state remains readable and is compacted without losing records`() {
        val root=directory.resolve("legacy")
        FileStateStore(root).close()
        val state=MediaSnapshot(projects=mapOf("p" to ProjectRecord("p")))
        val pretty=Json { encodeDefaults=true;prettyPrint=true }
        val payload=pretty.encodeToString(state)
        val legacy=pretty.encodeToString(buildJsonObject {
            put("checksum",sha256(payload.toByteArray()));put("payload",payload)
        })
        val file=root.resolve("state.json");Files.writeString(file,legacy)
        FileStateStore(root).use { store ->
            assertEquals(state,store.read())
            store.transaction { it to Unit }
        }
        assertTrue(Files.size(file)<legacy.toByteArray().size)
        FileStateStore(root).use { assertEquals(state,it.read()) }
    }
}
