package dev.aicamera.jvm

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.io.InputStream
import java.io.OutputStream

enum class LibraryFaultPoint { AFTER_CREATE, AFTER_WRITE, AFTER_PUBLISH_MOVE }
fun interface LibraryFault { fun hit(point: LibraryFaultPoint, id: String) }
@Serializable private data class Row(val id: String, val digest: String, val destination: String)
/** Filesystem stand-in for the photo-library port, NOT Android MediaStore or the macOS Photos library. */
class FilePhotoLibrary(val root: Path, private val fault: LibraryFault=LibraryFault { _,_-> }): PhotoLibrary {
    private val json=Json { encodeDefaults=true }
    private val lock=Any()
    private val activePublications=java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile var unobservable=false
    @Volatile var returnUnknownAfterPublish=false
    @Volatile var beforePublish: ((String)->Unit)?=null
    init { listOf("rows","pending","pictures").forEach { Files.createDirectories(root.resolve(it)) } }
    private fun id(value: String): String { require(value.matches(Regex("[A-Za-z0-9_-]{1,96}")));return value }
    private fun rowFile(handle: String)=root.resolve("rows/${id(handle)}.json")
    private fun pending(handle: String)=root.resolve("pending/${id(handle)}.jpg")
    fun published(handle: String): Path=root.resolve("pictures/${id(handle)}.jpg")
    private fun readRow(handle: String)=json.decodeFromString<Row>(Files.readString(rowFile(handle)))
    override fun find(exportId: String): List<String> = synchronized(lock) { if(Files.exists(rowFile(exportId))) listOf(exportId) else emptyList() }
    override fun createPending(job: ExportJob): String = synchronized(lock) {
        val handle=id(job.id)
        if(Files.exists(rowFile(handle))) {
            check(readRow(handle).digest==job.payload.sha256);return@synchronized handle
        }
        AtomicFiles.write(rowFile(handle),json.encodeToString(Row(handle,job.payload.sha256,job.family.destinationKey)).toByteArray())
        fault.hit(LibraryFaultPoint.AFTER_CREATE,handle);handle
    }
    override fun write(handle: String, payload: PayloadRef, source: PayloadSource) = synchronized(lock) {
        check(readRow(handle).digest==payload.sha256)
        if(Files.exists(published(handle))) { check(sha256(published(handle))==payload.sha256);return@synchronized }
        source.withReadLease(payload) { input ->
            AtomicFiles.write(pending(handle)) { output -> copyVerified(input,output,payload) }
        }
        fault.hit(LibraryFaultPoint.AFTER_WRITE,handle)
    }
    override fun inspect(handle: String): LibraryItem = synchronized(lock) {
        when {
            unobservable || handle in activePublications -> LibraryItem(ItemVisibility.UNKNOWN)
            Files.exists(published(handle)) -> LibraryItem(ItemVisibility.PUBLISHED,sha256(published(handle)))
            Files.exists(rowFile(handle)) -> LibraryItem(ItemVisibility.PENDING,readRow(handle).digest)
            else -> LibraryItem(ItemVisibility.MISSING)
        }
    }
    override fun publish(handle: String): PublishResult {
        check(activePublications.add(handle)) { "Publication already in flight" }
        try {
            beforePublish?.invoke(handle)
            return synchronized(lock) {
            if(!Files.exists(published(handle))) {
                val row=readRow(handle);check(Files.exists(pending(handle)))
                check(sha256(pending(handle))==row.digest)
                Files.move(pending(handle),published(handle),StandardCopyOption.ATOMIC_MOVE)
                fault.hit(LibraryFaultPoint.AFTER_PUBLISH_MOVE,handle)
            }
            if(returnUnknownAfterPublish) PublishResult.UNKNOWN else PublishResult.CONFIRMED
            }
        } finally { activePublications.remove(handle) }
    }
    override fun deleteIfPending(handle: String): ConditionalDelete = synchronized(lock) {
        if(unobservable || handle in activePublications) return@synchronized ConditionalDelete.UNKNOWN
        if(Files.exists(published(handle))) return@synchronized ConditionalDelete.ALREADY_PUBLISHED
        Files.deleteIfExists(pending(handle));Files.deleteIfExists(rowFile(handle));ConditionalDelete.DELETED
    }
    fun externallyDelete(handle: String) = synchronized(lock) { Files.deleteIfExists(published(handle));Files.deleteIfExists(rowFile(handle));Unit }
    fun visibleCount(): Long=Files.list(root.resolve("pictures")).use { it.count() }

    private fun copyVerified(input: InputStream,output: OutputStream,payload: PayloadRef) {
        val digest=MessageDigest.getInstance("SHA-256")
        val buffer=ByteArray(64*1024)
        var size=0L
        while(true) {
            var count=input.read(buffer)
            if(count<0) break
            if(count==0) {
                val value=input.read()
                if(value<0) break
                buffer[0]=value.toByte();count=1
            }
            size=Math.addExact(size,count.toLong())
            check(size<=payload.size) { "Export source exceeds expected size" }
            digest.update(buffer,0,count)
            output.write(buffer,0,count)
        }
        check(size==payload.size && digestHex(digest.digest())==payload.sha256) { "Export source fingerprint mismatch" }
    }
}
