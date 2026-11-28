package dev.aicamera.jvm

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assertions.*

class FileMediaIntegrationTest {
    @TempDir lateinit var dir: Path
    private class Fixture(root: Path, val library: FilePhotoLibrary=FilePhotoLibrary(root.resolve("library")),
        storeWrapper: (StateStore)->StateStore = { it }): AutoCloseable {
        val assets=FileAssets(root.resolve("private"))
        val store=FileStateStore(root.resolve("state"))
        private val seq=AtomicInteger()
        val media=MediaCoordinator(storeWrapper(store),library,assets,IdSource { "export-${seq.incrementAndGet()}" })
        init { media.createProject("p") }
        fun asset(id: String="a", revision: String="r1"): AssetRecord {
            val original=assets.putOriginal("p",id,testJpeg())
            val rendered=JvmImageProcessor(assets).render("p",id,original,Recipe(revision))
            return AssetRecord(id,"p",original,DecodeState.VERIFIED,mapOf(revision to rendered.payload),setOf(revision)).also(media::registerAsset)
        }
        fun request(operation: String="op1", kind: ExportKind=ExportKind.SAVE, revision: String="r1"): ExportJob =
            (media.requestExport("p","a",revision,"public-images:test",operation,kind) as ExportAcceptance.Accepted).job
        override fun close()=store.close()
    }
    private class NotifyingStore(private val actual: StateStore,private val deletion: CountDownLatch): StateStore {
        override fun read()=actual.read()
        override fun <T> transaction(change: (MediaSnapshot)->Pair<MediaSnapshot,T>): T {
            val result=actual.transaction(change)
            if(actual.read().projects["p"]?.deleteRequested==true) deletion.countDown()
            return result
        }
    }
    @Test fun `real original renders and publishes then repeated batches reuse one logical item`() {
        Fixture(dir).use { f ->
            f.asset();val first=f.request();assertTrue(f.media.execute(first.id) is ExportExecution.Saved)
            val second=f.request("op2");assertEquals(first.id,second.id)
            assertTrue(f.media.execute(second.id) is ExportExecution.Saved)
            assertEquals(1,f.library.visibleCount());assertEquals(1,f.store.read().exports.size)
        }
    }
    @Test fun `different recipe produces a separate export without overwriting original`() {
        Fixture(dir).use { f ->
            val original=f.asset().original!!;val first=f.request();f.media.execute(first.id)
            val old=f.store.read().assets.getValue("a")
            val newPayload=JvmImageProcessor(f.assets).render("p","a",original,Recipe("r2",strength=.8)).payload
            f.media.registerAsset(old.copy(results=old.results+("r2" to newPayload),executableRecipes=old.executableRecipes+"r2"))
            val next=f.request("edit-confirm",revision="r2");f.media.execute(next.id)
            assertNotEquals(first.id,next.id);assertEquals(2,f.library.visibleCount());assertTrue(f.assets.available(original))
        }
    }
    @Test fun `explicit external restore increments generation once across repeated operations`() {
        Fixture(dir).use { f ->
            f.asset();val first=f.request();f.media.execute(first.id);f.library.externallyDelete(first.id)
            assertTrue(f.media.requestExport("p","a","r1","public-images:test","ordinary") is ExportAcceptance.NeedsRestore)
            val restored=f.request("restore1",ExportKind.RESTORE);assertEquals(1,restored.generation)
            f.media.execute(restored.id)
            assertEquals(restored.id,f.request("restore2",ExportKind.RESTORE).id)
            assertEquals(1,f.library.visibleCount())
        }
    }
    @Test fun `one command ID cannot be reused for another recipe`() {
        Fixture(dir).use { f ->
            f.asset();f.request()
            assertThrows(IllegalArgumentException::class.java) { f.media.requestExport("p","a","r2","public-images:test","op1") }
        }
    }
    @Test fun `delete wins while bytes are being written so no publication occurs`() {
        val written=CountDownLatch(1);val allow=CountDownLatch(1);val deletedIntent=CountDownLatch(1)
        val library=FilePhotoLibrary(dir.resolve("library"),LibraryFault { point,_ -> if(point==LibraryFaultPoint.AFTER_WRITE) { written.countDown();check(allow.await(5,TimeUnit.SECONDS)) } })
        Fixture(dir,library) { NotifyingStore(it,deletedIntent) }.use { f ->
            f.asset();val job=f.request();val pool=Executors.newFixedThreadPool(2)
            try {
                val export=pool.submit<ExportExecution> { f.media.execute(job.id) }
                assertTrue(written.await(5,TimeUnit.SECONDS))
                val deletion=pool.submit<DeleteResult> { f.media.deleteProject("p") }
                assertTrue(deletedIntent.await(5,TimeUnit.SECONDS));assertFalse(deletion.isDone)
                allow.countDown()
                assertTrue(export.get(5,TimeUnit.SECONDS) is ExportExecution.Canceled)
                assertEquals(DeleteResult.DELETED,deletion.get(5,TimeUnit.SECONDS));assertEquals(0,library.visibleCount())
            } finally { allow.countDown();pool.shutdownNow() }
        }
    }
    @Test fun `publication wins then deletion retains the published item`() {
        val publishing=CountDownLatch(1);val allow=CountDownLatch(1);val deleteIntent=CountDownLatch(1)
        val library=FilePhotoLibrary(dir.resolve("library"))
        library.beforePublish={publishing.countDown();check(allow.await(5,TimeUnit.SECONDS))}
        Fixture(dir,library) { NotifyingStore(it,deleteIntent) }.use { f ->
            val original=f.asset().original!!;val job=f.request();val pool=Executors.newFixedThreadPool(2)
            try {
                val export=pool.submit<ExportExecution> { f.media.execute(job.id) }
                assertTrue(publishing.await(5,TimeUnit.SECONDS))
                val deletion=pool.submit<DeleteResult> { f.media.deleteProject("p") }
                assertTrue(deleteIntent.await(5,TimeUnit.SECONDS));assertFalse(deletion.isDone)
                allow.countDown()
                assertTrue(export.get(5,TimeUnit.SECONDS) is ExportExecution.Saved)
                assertEquals(DeleteResult.DELETED,deletion.get(5,TimeUnit.SECONDS));assertEquals(1,library.visibleCount());assertFalse(f.assets.available(original))
            } finally { allow.countDown();pool.shutdownNow() }
        }
    }
    @Test fun `photo library cannot call an active publication a quiescent pending item`() {
        val entered=CountDownLatch(1);val allow=CountDownLatch(1)
        Fixture(dir).use { f ->
            f.asset();val job=f.request();f.library.beforePublish={ entered.countDown();check(allow.await(5,TimeUnit.SECONDS)) }
            val pool=Executors.newSingleThreadExecutor()
            try {
                val export=pool.submit<ExportExecution> { f.media.execute(job.id) }
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                assertEquals(ItemVisibility.UNKNOWN,f.library.inspect(job.id).visibility)
                assertEquals(ConditionalDelete.UNKNOWN,f.library.deleteIfPending(job.id))
                allow.countDown();assertTrue(export.get(5,TimeUnit.SECONDS) is ExportExecution.Saved)
            } finally { allow.countDown();pool.shutdownNow() }
        }
    }
    @Test fun `unknown provider result prevents false deletion success`() {
        Fixture(dir).use { f ->
            val original=f.asset().original!!;val job=f.request()
            f.library.returnUnknownAfterPublish=true;f.library.unobservable=true
            assertTrue(f.media.execute(job.id) is ExportExecution.Pending)
            assertEquals(DeleteResult.PENDING_RECONCILE,f.media.deleteProject("p"));assertTrue(f.assets.available(original))
            assertFalse(f.store.read().projects.getValue("p").deleted)
            f.library.unobservable=false
            assertEquals(DeleteResult.DELETED,f.media.deleteProject("p"));assertEquals(1,f.library.visibleCount())
        }
    }
    @Test fun `crash after publish before local commit recovers without another copy`() {
        class Crash: Error()
        val assets=FileAssets(dir.resolve("private"));val crashing=FilePhotoLibrary(dir.resolve("library"),LibraryFault { point,_ -> if(point==LibraryFaultPoint.AFTER_PUBLISH_MOVE) throw Crash() })
        val first=FileStateStore(dir.resolve("state"));val media=MediaCoordinator(first,crashing,assets,IdSource { "one" })
        media.createProject("p");val original=assets.putOriginal("p","a",testJpeg());val result=JvmImageProcessor(assets).render("p","a",original,Recipe("r1"))
        media.registerAsset(AssetRecord("a","p",original,DecodeState.VERIFIED,mapOf("r1" to result.payload),setOf("r1")))
        val job=(media.requestExport("p","a","r1","test","op") as ExportAcceptance.Accepted).job
        assertThrows(Crash::class.java) { media.execute(job.id) };assertEquals(ExportStatus.PUBLISHING,first.read().exports.getValue(job.id).status);first.close()
        FileStateStore(dir.resolve("state")).use { reopened ->
            val library=FilePhotoLibrary(dir.resolve("library"));val recovery=MediaCoordinator(reopened,library,assets,IdSource { "two" })
            assertEquals(ExportStatus.COMMITTED,recovery.reconcile("p").single().status)
            val repeated=(recovery.requestExport("p","a","r1","test","new-op") as ExportAcceptance.Accepted).job
            assertEquals(job.id,repeated.id);assertEquals(1,library.visibleCount())
        }
    }
    @Test fun `crash after pending insert adopts the stable item`() {
        class Crash: Error()
        val library=FilePhotoLibrary(dir.resolve("library"),LibraryFault { point,_ -> if(point==LibraryFaultPoint.AFTER_CREATE) throw Crash() })
        val f=Fixture(dir,library);f.asset();val job=f.request();assertThrows(Crash::class.java) { f.media.execute(job.id) };f.close()
        FileStateStore(dir.resolve("state")).use { store ->
            val recovery=MediaCoordinator(store,FilePhotoLibrary(dir.resolve("library")),FileAssets(dir.resolve("private")),IdSource { "unused" })
            assertTrue(recovery.execute(job.id) is ExportExecution.Saved);assertEquals(1,FilePhotoLibrary(dir.resolve("library")).visibleCount())
        }
    }
    @Test fun `activity lease delays deletion and duplicate close is harmless`() {
        Fixture(dir).use { f ->
            val lease=f.media.acquireProjectLease("p");val pool=Executors.newSingleThreadExecutor()
            val deletion=pool.submit<DeleteResult> { f.media.deleteProject("p") }
            try { lease.close();lease.close();assertEquals(DeleteResult.DELETED,deletion.get(5,TimeUnit.SECONDS)) }
            finally { lease.close();pool.shutdownNow() }
        }
    }
    @Test fun `state corruption is reported instead of reset`() {
        Fixture(dir).use { f ->
            f.asset();Files.writeString(dir.resolve("state/state.json"),"broken")
            assertThrows(IllegalStateException::class.java) { f.store.read() }
        }
        assertThrows(IllegalStateException::class.java) { FileStateStore(dir.resolve("state")) }
    }
    @Test fun `second writer cannot acquire the same media store`() {
        FileStateStore(dir.resolve("state")).use {
            assertThrows(IllegalStateException::class.java) { FileStateStore(dir.resolve("state")) }
        }
    }
    @Test fun `uncertain missing publication requires explicit restore and no automatic copy`() {
        Fixture(dir).use { f ->
            f.asset();val job=f.request()
            f.store.transaction { state -> state.copy(exports=state.exports+(job.id to job.copy(status=ExportStatus.PUBLISHING,handle="lost-row"))) to Unit }
            assertEquals(ExportStatus.MISSING_UNCERTAIN,f.media.reconcile("p").single().status)
            assertTrue(f.media.requestExport("p","a","r1","public-images:test","ordinary") is ExportAcceptance.NeedsRestore)
            assertEquals(0,f.library.visibleCount())
            val restored=f.request("confirmed",ExportKind.RESTORE);assertEquals(1,restored.generation)
            assertTrue(f.media.execute(restored.id) is ExportExecution.Saved)
        }
    }
    @Test fun `restore capability distinguishes all remaining private sources`() {
        Fixture(dir).use { f ->
            val asset=f.asset();assertEquals(RestoreCapability.COPY_SAME_RESULT,f.media.restoreCapability("a","r1"))
            f.assets.remove(asset.results.getValue("r1"))
            assertEquals(RestoreCapability.REGENERATE_SAME_RECIPE,f.media.restoreCapability("a","r1"))
            f.media.registerAsset(asset.copy(executableRecipes=emptySet()))
            assertEquals(RestoreCapability.CHOOSE_NEW_STYLE,f.media.restoreCapability("a","r1"))
            f.media.registerAsset(asset.copy(decode=DecodeState.FAILED,executableRecipes=emptySet()))
            assertEquals(RestoreCapability.RECORD_ONLY,f.media.restoreCapability("a","r1"))
        }
    }
    @Test fun `missing all private sources creates no doomed export task`() {
        Fixture(dir).use { f ->
            val asset=f.asset();f.assets.remove(asset.original!!);f.assets.remove(asset.results.getValue("r1"))
            assertEquals(RestoreCapability.RECORD_ONLY,f.media.restoreCapability("a","r1"))
            val result=f.media.requestExport("p","a","r1","test","op")
            assertEquals(ExportAcceptance.NeedsPreparation(RestoreCapability.RECORD_ONLY),result);assertTrue(f.store.read().exports.isEmpty())
        }
    }
}
