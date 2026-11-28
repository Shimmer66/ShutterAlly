package dev.aicamera.jvm

import dev.aicamera.core.*
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.channels.FileChannel
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class FileAssets(directory: Path): PayloadSource {
    internal val root: Path
    private val leases=ReentrantReadWriteLock()
    init { Files.createDirectories(directory);root=directory.toRealPath() }
    private fun safeId(id: String): String { require(id.matches(Regex("[A-Za-z0-9_-]{1,96}")));return id }
    private fun path(key: String): Path {
        val p=root.resolve(key).normalize();require(p.startsWith(root) && p!=root) { "Asset path escapes storage" }
        var cursor: Path?=p
        while(cursor!=null && cursor!=root) { require(!Files.isSymbolicLink(cursor)) { "Symlink assets are not supported" };cursor=cursor.parent }
        return p
    }
    fun putOriginal(project: String, asset: String, bytes: ByteArray): PayloadRef = put("${safeId(project)}/${safeId(asset)}/original.jpg",bytes)
    fun putRendered(project: String, asset: String, recipe: String, bytes: ByteArray): PayloadRef = put("${safeId(project)}/${safeId(asset)}/renders/${safeId(recipe)}.jpg",bytes)
    /** Encode directly to a private temporary file; a failed encoder never replaces an asset. */
    internal fun putRenderedFile(project: String, asset: String, recipe: String, encode: (Path)->Unit): PayloadRef {
        val key="${safeId(project)}/${safeId(asset)}/renders/${safeId(recipe)}.jpg"
        // A reserved staging directory keeps slow encoding outside the asset write lock.
        // Project deletion cannot address this directory because safeId rejects dots.
        return AtomicFiles.withTemporaryFile(path(".render-staging/encoded.jpg")) { temp ->
            encode(temp)
            val size=Files.size(temp)
            require(size<=64L*1024*1024) { "Prototype compressed payload limit: 64 MiB" }
            val ref=PayloadRef(key,sha256(temp),size)
            FileChannel.open(temp,StandardOpenOption.WRITE).use { it.force(true) }
            leases.write {
                val target=path(key)
                if(Files.exists(target)) {
                    check(Files.size(target)==size && sha256(target)==ref.sha256) { "Immutable asset collision: $key" }
                } else {
                    Files.createDirectories(target.parent)
                    Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE)
                }
            }
            ref
        }
    }
    private fun put(key: String, bytes: ByteArray): PayloadRef = leases.write {
        require(bytes.size<=64*1024*1024) { "Prototype compressed payload limit: 64 MiB" }
        val ref=PayloadRef(key,sha256(bytes),bytes.size.toLong());val p=path(key)
        if (Files.exists(p)) check(Files.size(p)==ref.size && sha256(p)==ref.sha256) { "Immutable asset collision: $key" }
        else AtomicFiles.write(p,bytes)
        ref
    }
    override fun available(payload: PayloadRef): Boolean = leases.read {
        val p=path(payload.key)
        Files.isRegularFile(p) && Files.size(p)==payload.size && sha256(p)==payload.sha256
    }
    override fun <T> withReadLease(payload: PayloadRef, action: (InputStream)->T): T = leases.read {
        check(available(payload)) { "Asset unavailable or changed: ${payload.key}" }
        Files.newInputStream(path(payload.key)).use(action)
    }
    /** For seekable decoders: one integrity check and one file handle, still protected from cleanup. */
    internal fun <T> withVerifiedFile(payload: PayloadRef, action: (Path)->T): T = leases.read {
        check(available(payload)) { "Asset unavailable or changed: ${payload.key}" }
        action(path(payload.key))
    }
    fun remove(payload: PayloadRef) = leases.write { Files.deleteIfExists(path(payload.key)) }
    override fun deleteProject(projectId: String) = leases.write {
        val p=path(safeId(projectId))
        if(Files.exists(p)) Files.walk(p).use { stream -> stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        Unit
    }
    internal fun journalPath(projectId: String, captureId: String): Path = path("${safeId(projectId)}/_captures/${safeId(captureId)}.json")
    internal fun existingOriginal(projectId: String, assetId: String): PayloadRef? = leases.read {
        val key="${safeId(projectId)}/${safeId(assetId)}/original.jpg";val p=path(key)
        if(!Files.isRegularFile(p)) null else PayloadRef(key,sha256(p),Files.size(p))
    }
    fun absolute(payload: PayloadRef): Path = path(payload.key)
}
