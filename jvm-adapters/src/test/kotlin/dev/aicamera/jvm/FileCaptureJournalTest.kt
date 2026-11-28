package dev.aicamera.jvm

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import java.awt.Color
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*

class FileCaptureJournalTest {
    @TempDir lateinit var dir: Path
    private fun manifest()=CaptureManifest(projectId="p",assetId="a",captureId="c",recipe=Recipe("r1"),context=ContextVersion("cam",1,1))
    @Test fun `prepared request with no bytes never becomes another camera call`() {
        val journal=FileCaptureJournal(FileAssets(dir));journal.prepare(manifest())
        assertEquals(CaptureFileState.MISSING_BYTES,journal.recover().records.single().state)
    }
    @Test fun `crash between bytes and manifest update adopts existing original`() {
        class Crash: Error()
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets) { throw Crash() };journal.prepare(manifest())
        assertThrows(Crash::class.java) { journal.recordBytes("p","c",testJpeg()) }
        val recovered=FileCaptureJournal(assets).recover()
        assertTrue(recovered.issues.isEmpty());assertEquals(CaptureFileState.BYTES_DURABLE,recovered.records.single().state)
        assertTrue(assets.available(recovered.records.single().original!!))
    }
    @Test fun `unclaimed original is listed and never garbage collected`() {
        val assets=FileAssets(dir);val original=assets.putOriginal("p","a",testJpeg())
        val scan=FileCaptureJournal(assets).recover();assertEquals(listOf(assets.absolute(original)),scan.unclaimedOriginals);assertTrue(assets.available(original))
    }
    @Test fun `corrupt original is quarantined but byte source survives`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest())
        val record=journal.recordBytes("p","c","invalid JPEG".toByteArray())
        assertEquals(CaptureFileState.QUARANTINED,record.state);assertTrue(assets.available(record.original!!))
        assertThrows(Exception::class.java) { JvmImageProcessor(assets).render("p","a",record.original,Recipe("r1")) }
    }
    @Test fun `manifest corruption leaves original recoverable as unclaimed`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest());val saved=journal.recordBytes("p","c",testJpeg())
        Files.writeString(assets.journalPath("p","c"),"broken")
        val scan=journal.recover();assertEquals(1,scan.issues.size);assertEquals(1,scan.unclaimedOriginals.size);assertTrue(assets.available(saved.original!!))
    }
    @Test fun `immutable photo identity cannot overwrite the first original`() {
        val assets=FileAssets(dir);val first=assets.putOriginal("p","a",testJpeg())
        assertThrows(IllegalStateException::class.java) { assets.putOriginal("p","a","other".toByteArray()) }
        assertTrue(assets.available(first))
    }
    @Test fun `changed valid jpeg is quarantined without replacing the known fingerprint`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest())
        val saved=journal.recordBytes("p","c",testJpeg());val original=saved.original!!
        val changed=testJpeg(Color.RED);Files.write(assets.absolute(original),changed)
        repeat(2) {
            val recovered=FileCaptureJournal(assets).recover()
            assertTrue(recovered.issues.isEmpty());assertTrue(recovered.unclaimedOriginals.isEmpty())
            assertEquals(CaptureFileState.QUARANTINED,recovered.records.single().state)
            assertEquals(original,recovered.records.single().original)
            assertArrayEquals(changed,Files.readAllBytes(assets.absolute(original)))
        }
    }
    @Test fun `missing bytes retain their fingerprint and reject a different returning jpeg`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest())
        val saved=journal.recordBytes("p","c",testJpeg());val original=saved.original!!
        Files.delete(assets.absolute(original))
        val missing=FileCaptureJournal(assets).recover().records.single()
        assertEquals(CaptureFileState.MISSING_BYTES,missing.state);assertEquals(original,missing.original)
        Files.write(assets.absolute(original),testJpeg(Color.RED))
        val changed=FileCaptureJournal(assets).recover().records.single()
        assertEquals(CaptureFileState.QUARANTINED,changed.state);assertEquals(original,changed.original)
        Files.write(assets.absolute(original),testJpeg())
        val restored=FileCaptureJournal(assets).recover().records.single()
        assertEquals(CaptureFileState.BYTES_DURABLE,restored.state);assertEquals(original,restored.original)
    }
    @Test fun `record bytes cannot adopt a changed file under a committed capture identity`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest())
        val saved=journal.recordBytes("p","c",testJpeg());val original=saved.original!!
        val changed=testJpeg(Color.RED);Files.write(assets.absolute(original),changed)
        assertThrows(IllegalStateException::class.java) { journal.recordBytes("p","c",changed) }
        assertEquals(original,FileCaptureJournal(assets).recover().records.single().original)
    }
    @Test fun `original recipe revision has its own derived namespace and is not an orphan`() {
        val assets=FileAssets(dir);val journal=FileCaptureJournal(assets);journal.prepare(manifest())
        val saved=journal.recordBytes("p","c",testJpeg());val original=saved.original!!
        val result=JvmImageProcessor(assets).render("p","a",original,Recipe("original"))
        assertNotEquals(original.key,result.payload.key)
        assertTrue(assets.available(original));assertTrue(assets.available(result.payload))
        val recovered=journal.recover()
        assertTrue(recovered.unclaimedOriginals.isEmpty());assertEquals(original,recovered.records.single().original)
    }
    @Test fun `path traversal is rejected before filesystem access`() {
        val assets=FileAssets(dir)
        assertThrows(IllegalArgumentException::class.java) { assets.putOriginal("../escape","a",testJpeg()) }
        val bad=PayloadRef("../escape", "a".repeat(64), 0)
        assertThrows(IllegalArgumentException::class.java) { assets.available(bad) }
    }
}
