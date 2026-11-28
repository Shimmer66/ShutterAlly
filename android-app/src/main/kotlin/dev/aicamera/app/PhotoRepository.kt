package dev.aicamera.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import androidx.lifecycle.MutableLiveData
import dev.aicamera.core.PhotoEdit
import dev.aicamera.core.JpegCompletion
import java.io.File
import java.io.FileOutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import kotlinx.serialization.encodeToString
import dev.aicamera.core.OpenAiPhotography

/** Private originals and a crash-recoverable outbox. No activity, API credential or cloud image is retained. */
class PhotoRepository private constructor(private val app: Context) {
    data class Ticket(val id: String, val file: File)
    data class Status(val busy: Boolean, val id: String? = null, val uri: Uri? = null, val failed: Boolean = false)
    data class Entry(val id: String, val original: File, val edit: PhotoEdit, val uri: Uri?, val createdMs: Long,
        val kind: String="CAPTURE",val parentId: String?=null)
    private val records = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val metrics=CameraMetrics.get(app)
    private val root = File(app.filesDir, "photos").apply { mkdirs() }
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val occupied = AtomicBoolean(true)
    val status = MutableLiveData(Status(true))
    val busy: Boolean get() = occupied.get()
    private val resolver get() = app.contentResolver
    private val preferences get() = app.getSharedPreferences("camera", Context.MODE_PRIVATE)
    private data class Job(val id: String, val createdMs: Long, val edit: PhotoEdit, var phase: String = "PREPARED",
        var uri: String? = null, var digest: String? = null,
        val kind: String="CAPTURE",val parentId: String?=null)

    init { executor.execute {
        var failedId: String? = null
        try {
            for (directory in root.listFiles().orEmpty().sortedBy { it.name }) {
                if (!directory.isDirectory) continue
                val job = runCatching { read(directory) }.getOrNull() ?: continue
                if (job.phase == "PUBLISHED") {
                    remember(job)
                } else if (job.phase != "CAPTURE_FAILED") {
                    runCatching { resume(job) }.onFailure {
                        failedId=job.id
                        if (!File(directory(job.id), "original.jpg").isFile) {
                            job.phase="CAPTURE_FAILED"; runCatching { save(job) }
                        }
                    }
                }
            }
        } finally { occupied.set(false); status.postValue(Status(false, failedId, uri = lastUri(), failed=failedId!=null)) }
    } }

    fun prepare(edit: PhotoEdit, captureId: String=UUID.randomUUID().toString(), callback: (Result<Ticket>) -> Unit): Boolean {
        if (!occupied.compareAndSet(false, true)) return false
        metrics.event("capture_prepare",mapOf("captureId" to captureId))
        status.value = Status(true)
        executor.execute {
            val result = runCatching {
                val job = Job(captureId, System.currentTimeMillis(), edit)
                directory(job.id).mkdirs(); syncDirectory(root)
                save(job)
                Ticket(job.id, File(directory(job.id), "capture.jpg"))
            }
            if (result.isFailure) release(Status(false, failed = true))
            main.post { callback(result) }
        }
        return true
    }
    fun captured(ticket: Ticket) { executor.execute {
        try {
            val job = read(directory(ticket.id))
            resume(job)
            release(Status(false, job.id, job.uri?.let(Uri::parse)))
        } catch (_: Exception) { release(Status(false, ticket.id, failed = true)) }
        catch (_: OutOfMemoryError) { release(Status(false, ticket.id, failed = true)) }
    } }
    fun captureFailed(ticket: Ticket) { executor.execute {
        val recovered = runCatching {
            val job=read(directory(ticket.id))
            resume(job); job
        }.getOrNull()
        if (recovered != null) release(Status(false,ticket.id,recovered.uri?.let(Uri::parse)))
        else {
            runCatching {
                val job = read(directory(ticket.id))
                if (!File(directory(ticket.id), "original.jpg").isFile) { job.phase="CAPTURE_FAILED"; save(job) }
            }
            release(Status(false, ticket.id, failed = true))
        }
    } }
    fun retry(id: String): Boolean {
        if (!occupied.compareAndSet(false, true)) return false
        status.value = Status(true, id)
        executor.execute {
            try { val job = read(directory(id)); resume(job); release(Status(false, id, job.uri?.let(Uri::parse))) }
            catch (_: Exception) { release(Status(false, id, failed = true)) }
            catch (_: OutOfMemoryError) { release(Status(false, id, failed = true)) }
        }
        return true
    }
    private fun release(value: Status) { occupied.set(false); status.postValue(value) }
    fun lastUri(): Uri? = preferences.getString("lastPhoto", null)?.let(Uri::parse)
    fun latest(): Entry? {
        val id = preferences.getString("lastPhotoId", null) ?: return null
        return entry(id)
    }
    fun entry(id: String): Entry? = records[id]
    fun entries(): List<Entry> = records.values.filter { it.original.isFile }.sortedByDescending { it.createdMs }
    fun isFavorite(id: String): Boolean = preferences.getStringSet("favoritePhotoIds",emptySet()).orEmpty().contains(id)
    fun setFavorite(id: String,value: Boolean) {
        val ids=preferences.getStringSet("favoritePhotoIds",emptySet()).orEmpty().toMutableSet()
        if(value) ids.add(id) else ids.remove(id)
        preferences.edit().putStringSet("favoritePhotoIds",ids).apply()
    }
    fun delete(id: String, done: (Boolean) -> Unit): Boolean {
        if (!occupied.compareAndSet(false, true)) return false
        status.value=Status(true,id)
        executor.execute {
            val success=runCatching {
                val rootEntry=checkNotNull(entry(id))
                val doomed=records.values.filter { candidate ->
                    candidate.id==id || originalAncestor(candidate).id==rootEntry.id
                }
                for (item in doomed) item.uri?.let { resolver.delete(it,null,null) }
                for (item in doomed) directory(item.id).deleteRecursively()
                doomed.forEach { records.remove(it.id) }
                val remaining=entries().firstOrNull()
                preferences.edit().apply {
                    if (preferences.getString("lastPhotoId",null) in doomed.map { it.id }) {
                        if (remaining==null) remove("lastPhotoId").remove("lastPhoto").remove("lastPhotoTime")
                        else putString("lastPhotoId",remaining.id).putString("lastPhoto",remaining.uri?.toString()).putLong("lastPhotoTime",remaining.createdMs)
                    }
                }.commit()
                true
            }.getOrDefault(false)
            release(Status(false,id,failed=!success))
            main.post { done(success) }
        }
        return true
    }
    fun deleteMany(ids: Set<String>, done: (Boolean) -> Unit): Boolean {
        if (ids.isEmpty() || !occupied.compareAndSet(false, true)) return false
        status.value=Status(true,ids.first())
        executor.execute {
            val success=runCatching {
                val roots=ids.mapNotNull(records::get)
                val doomed=records.values.filter { candidate -> roots.any { rootEntry -> candidate.id==rootEntry.id || originalAncestor(candidate).id==rootEntry.id } }
                for (item in doomed) item.uri?.let { resolver.delete(it,null,null) }
                for (item in doomed) directory(item.id).deleteRecursively()
                doomed.forEach { records.remove(it.id) }
                val remaining=entries().firstOrNull()
                preferences.edit().apply {
                    if (preferences.getString("lastPhotoId",null) in doomed.map { it.id }) {
                        if (remaining==null) remove("lastPhotoId").remove("lastPhoto").remove("lastPhotoTime")
                        else putString("lastPhotoId",remaining.id).putString("lastPhoto",remaining.uri?.toString()).putLong("lastPhotoTime",remaining.createdMs)
                    }
                }.commit()
                true
            }.getOrDefault(false)
            release(Status(false,ids.first(),failed=!success));main.post { done(success) }
        }
        return true
    }
    fun createCopy(sourceId: String, edit: PhotoEdit, done: (Entry?) -> Unit): Boolean {
        if (!occupied.compareAndSet(false, true)) return false
        status.value = Status(true)
        executor.execute {
            var result: Entry? = null
            var failedId: String? = null
            try {
                val sourceEntry=checkNotNull(entry(sourceId))
                val source=sourceEntry.original
                val job=Job(UUID.randomUUID().toString(),System.currentTimeMillis(),edit,kind=sourceEntry.kind,parentId=sourceId)
                failedId=job.id
                val dir = directory(job.id); dir.mkdirs(); syncDirectory(root); save(job)
                val capture = File(dir, "capture.jpg")
                FileOutputStream(capture).use { out -> source.inputStream().use { it.copyTo(out, 64*1024) }; out.fd.sync() }
                resume(job); result = entry(job.id)
                release(Status(false, job.id, job.uri?.let(Uri::parse)))
            } catch (_: Exception) { release(Status(false, failedId, failed = true)) }
            catch (_: OutOfMemoryError) { release(Status(false, failedId, failed = true)) }
            main.post { done(result) }
        }
        return true
    }
    fun originalAncestor(source: Entry): Entry {
        var current=source;val visited=mutableSetOf<String>()
        while(visited.add(current.id)) {
            val parent=current.parentId?.let(::entry) ?: return current
            current=parent
        }
        return source
    }
    /** Publishes only after explicit confirmation; the capture original is never modified. */
    fun createAiCopy(sourceId: String,resultFile: File,done: (Entry?) -> Unit): Boolean {
        if(!occupied.compareAndSet(false,true)) return false
        status.value=Status(true)
        executor.execute {
            var result: Entry?=null;var id: String?=null
            try {
                checkNotNull(entry(sourceId))
                PhotoImagePipeline.decode(resultFile,64).recycle()
                val versionId=UUID.fromString(resultFile.nameWithoutExtension).toString()
                id=versionId
                val dir=directory(versionId)
                val job=if(dir.exists()) read(dir).also {
                    require(it.kind=="AI_EDIT" && it.parentId==sourceId)
                    if(!File(dir,"original.jpg").exists() && it.phase in setOf("PREPARED","CAPTURE_FAILED")) {
                        FileOutputStream(File(dir,"capture.jpg")).use { out -> resultFile.inputStream().use { input -> input.copyTo(out,64*1024) };out.fd.sync() }
                    }
                }
                    else Job(versionId,System.currentTimeMillis(),PhotoEdit(),kind="AI_EDIT",parentId=sourceId).also {
                        dir.mkdirs();syncDirectory(root);save(it)
                        FileOutputStream(File(dir,"capture.jpg")).use { out -> resultFile.inputStream().use { input -> input.copyTo(out,64*1024) };out.fd.sync() }
                    }
                resume(job);result=entry(job.id)
                release(Status(false,job.id,job.uri?.let(Uri::parse)))
            } catch(_: Exception) { release(Status(false,id,failed=true)) }
              catch(_: OutOfMemoryError) { release(Status(false,id,failed=true)) }
            main.post { done(result) }
        }
        return true
    }
    private fun directory(id: String): File { require(UUID.fromString(id).toString() == id); return File(root, id) }
    private fun journal(job: Job) = AtomicFile(File(directory(job.id), "journal.json"))
    private fun save(job: Job) {
        val value = JSONObject().put("id", job.id).put("createdMs", job.createdMs).put("phase", job.phase)
            .put("edit", OpenAiPhotography.json.encodeToString(job.edit)).put("uri", job.uri).put("digest", job.digest)
            .put("kind",job.kind).put("parentId",job.parentId)
        val file = journal(job); val stream = file.startWrite()
        try {
            stream.write(value.toString().toByteArray()); stream.fd.sync(); file.finishWrite(stream); syncDirectory(directory(job.id))
            records[job.id] = Entry(job.id, File(directory(job.id), "original.jpg"), job.edit, job.uri?.let(Uri::parse), job.createdMs,job.kind,job.parentId)
        }
        catch (failure: Exception) { file.failWrite(stream); throw failure }
    }
    private fun read(directory: File): Job {
        val value = AtomicFile(File(directory, "journal.json")).openRead().bufferedReader().use { JSONObject(it.readText()) }
        val id = value.getString("id"); require(this.directory(id) == directory)
        return Job(id, value.getLong("createdMs"), OpenAiPhotography.json.decodeFromString(value.getString("edit")),
            value.getString("phase"), value.optString("uri").takeIf { it.isNotEmpty() && it != "null" },
            value.optString("digest").takeIf { it.isNotEmpty() && it != "null" },
            value.optString("kind","CAPTURE"),value.optString("parentId").takeIf { it.isNotEmpty() && it!="null" }).also {
                records[id] = Entry(id, File(directory, "original.jpg"), it.edit, it.uri?.let(Uri::parse), it.createdMs,it.kind,it.parentId)
            }
    }
    private fun adoptOriginal(job: Job) {
        val original = File(directory(job.id), "original.jpg")
        if (!original.isFile) {
            val captured = File(directory(job.id), "capture.jpg")
            require(captured.isFile && captured.length() > 4)
            captured.inputStream().use { require(JpegCompletion.complete(it)) }
            // Fully decode at a small size: partial/truncated captures are never promoted as successful originals.
            PhotoImagePipeline.decode(captured, 64).recycle()
            FileOutputStream(captured, true).use { it.fd.sync() }
            check(captured.renameTo(original)); syncDirectory(directory(job.id))
            if (job.kind == "CAPTURE" && job.parentId == null) metrics.recordStillExposure(job.id, original)
        }
        if (job.phase == "PREPARED" || job.phase == "CAPTURE_FAILED") {
            job.phase = "ORIGINAL_READY"; save(job)
        }
        metrics.event("original_ready",mapOf("captureId" to job.id))
    }
    private fun resume(job: Job) {
        val began=android.os.SystemClock.elapsedRealtimeNanos()
        val cpuBegan=android.os.Debug.threadCpuTimeNanos()
        adoptOriginal(job)
        val dir = directory(job.id)
        val candidate = publicationSource(job, dir)
        // A neutral capture publishes directly from the journaled original, without a render checkpoint.
        if (!job.edit.original) { job.phase = "RENDERED"; save(job) }
        metrics.event("rendered",mapOf("captureId" to job.id,"durationNs" to android.os.SystemClock.elapsedRealtimeNanos()-began,
            "cpuDurationNs" to android.os.Debug.threadCpuTimeNanos()-cpuBegan,"bytes" to candidate.length()))
        var row = findPublishedRow(job)
        if (row == null) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName(job))
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
            row = uri to true
        }
        job.uri = row.first.toString(); job.phase = "PUBLISHING"; save(job)
        if (row.second) {
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(resolver.openFileDescriptor(row.first, "rwt"))).use { out ->
                candidate.inputStream().use { input ->
                    if (job.edit.original) {
                        // The protected original is already durable. Hash it as the public copy is written.
                        val hash = MessageDigest.getInstance("SHA-256")
                        DigestInputStream(input, hash).copyTo(out, 64 * 1024)
                        val copiedDigest = hexDigest(hash)
                        check(job.digest == null || job.digest == copiedDigest) { "Capture original changed" }
                        job.digest = copiedDigest
                    } else input.copyTo(out, 64 * 1024)
                }
                out.fd.sync()
            }
            check(resolver.update(row.first, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
        } else {
            // A visible photo may have been edited externally. Never overwrite it during recovery.
            val stored = resolver.openInputStream(row.first)!!.use { digest(it) }
            // A crash after clearing IS_PENDING may precede the journal commit containing the hash.
            val expected = job.digest ?: digest(candidate)
            check(stored == expected) { "Published photo changed" }
            job.digest = expected
        }
        job.phase = "PUBLISHED"; save(job); remember(job)
        metrics.event("published",mapOf("captureId" to job.id,"durationNs" to android.os.SystemClock.elapsedRealtimeNanos()-began))
    }
    private fun publicationSource(job: Job, dir: File): File {
        val original = File(dir, "original.jpg")
        if (job.edit.original) return original
        val rendered = File(dir, "rendered.jpg")
        if (job.digest != null && rendered.isFile && digest(rendered) == job.digest) return rendered
        val temp = File(dir, "rendering.jpg")
        PhotoImagePipeline.write(original, temp, job.edit)
        check(temp.renameTo(rendered)); syncDirectory(dir)
        job.digest = digest(rendered)
        return rendered
    }
    private fun findPublishedRow(job: Job): Pair<Uri, Boolean>? {
        return resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.OWNER_PACKAGE_NAME),
            "${MediaStore.Images.Media.DISPLAY_NAME}=? AND ${MediaStore.Images.Media.RELATIVE_PATH}=?",
            arrayOf(displayName(job), relativePath), null)?.use { cursor ->
            var row: Pair<Uri, Boolean>? = null
            while (cursor.moveToNext()) {
                check(cursor.getString(2) == app.packageName) { "Photo ownership mismatch" }
                check(row == null) { "Duplicate publication" }
                row = android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)) to (cursor.getInt(1) == 1)
            }
            row
        }
    }
    private fun displayName(job: Job) = if(job.kind=="AI_EDIT") "AICamera_AI_${job.id}.jpg" else "AICamera_${job.id}.jpg"
    private val relativePath = Environment.DIRECTORY_PICTURES + "/AICamera/"
    private fun remember(job: Job) {
        if (job.createdMs < preferences.getLong("lastPhotoTime", 0)) return
        check(preferences.edit().putString("lastPhoto", job.uri).putString("lastPhotoId", job.id)
            .putLong("lastPhotoTime", job.createdMs).commit())
    }
    private fun digest(file: File): String = file.inputStream().use(::digest)
    private fun digest(stream: java.io.InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256"); val block = ByteArray(64 * 1024)
        while (true) { val count = stream.read(block); if (count < 0) break; hash.update(block, 0, count) }
        return hexDigest(hash)
    }
    private fun hexDigest(hash: MessageDigest): String = hash.digest().toHexString()
    private fun syncDirectory(directory: File) {
        val descriptor = Os.open(directory.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(descriptor) } finally { Os.close(descriptor) }
    }
    companion object {
        @Volatile private var instance: PhotoRepository? = null
        fun get(context: Context): PhotoRepository = instance ?: synchronized(this) {
            instance ?: PhotoRepository(context.applicationContext).also { instance = it }
        }
    }
}
