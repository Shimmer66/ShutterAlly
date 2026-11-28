package dev.aicamera.jvm

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable enum class CaptureFileState { PREPARED, MISSING_BYTES, BYTES_DURABLE, QUARANTINED }
@Serializable data class CaptureManifest(val version: Int=1, val projectId: String, val assetId: String, val captureId: String,
    val recipe: Recipe, val context: ContextVersion, val captureMode: String="SINGLE", val groupId: String?=null,
    val state: CaptureFileState=CaptureFileState.PREPARED, val original: PayloadRef?=null) {
    init { require((captureMode=="GROUP")==!groupId.isNullOrBlank()) { "Group identity must match capture mode" } }
}
@Serializable private data class ManifestEnvelope(val checksum: String,val payload: String)
data class CaptureRecovery(val records: List<CaptureManifest>,val issues: List<String>,val unclaimedOriginals: List<Path>)
/** JPEG bytes are retained before full decode. A crash never triggers another camera request. */
class FileCaptureJournal(private val assets: FileAssets, private val afterBytes: ()->Unit = {}) {
    private val json=Json { encodeDefaults=true;prettyPrint=true }
    private val lock=Any()
    private fun read(path: Path): CaptureManifest {
        val envelope=json.decodeFromString<ManifestEnvelope>(Files.readString(path))
        check(sha256(envelope.payload.toByteArray())==envelope.checksum) { "Capture manifest checksum mismatch" }
        return json.decodeFromString<CaptureManifest>(envelope.payload).also { require(it.version==1) }
    }
    private fun save(record: CaptureManifest): CaptureManifest {
        val text=json.encodeToString(record)
        AtomicFiles.write(assets.journalPath(record.projectId,record.captureId),json.encodeToString(ManifestEnvelope(sha256(text.toByteArray()),text)).toByteArray())
        return record
    }
    fun prepare(record: CaptureManifest): CaptureManifest = synchronized(lock) {
        require(record.state==CaptureFileState.PREPARED && record.original==null)
        require(record.captureMode in setOf("SINGLE","GROUP"))
        val p=assets.journalPath(record.projectId,record.captureId)
        if(Files.exists(p)) {
            val prior=read(p)
            require(prior.copy(state=CaptureFileState.PREPARED,original=null)==record) { "Capture identity collision" };prior
        } else save(record)
    }
    fun recordBytes(projectId: String,captureId: String,bytes: ByteArray): CaptureManifest = synchronized(lock) {
        val prior=read(assets.journalPath(projectId,captureId))
        prior.original?.let { expected ->
            check(expected.size==bytes.size.toLong() && expected.sha256==sha256(bytes)) { "Original bytes do not match capture fingerprint" }
        }
        val ref=assets.putOriginal(prior.projectId,prior.assetId,bytes)
        afterBytes() // Fault-injection point: the file exists, but the manifest still says PREPARED.
        save(prior.copy(original=ref,state=if(basicCheck(ref)) CaptureFileState.BYTES_DURABLE else CaptureFileState.QUARANTINED))
    }
    private fun basicCheck(ref: PayloadRef): Boolean = try {
        assets.withReadLease(ref) { input -> ImageIO.createImageInputStream(input).use { stream ->
            val readers=ImageIO.getImageReaders(stream)
            if(!readers.hasNext()) false else {
                val reader=readers.next()
                try { reader.input=stream;val w=reader.getWidth(0);val h=reader.getHeight(0);reader.formatName.equals("JPEG",ignoreCase=true) && w>0 && h>0 && w.toLong()*h<=20_000_000L }
                finally { reader.dispose() }
            }
        } }
    } catch(_: Exception) { false }
    fun recover(): CaptureRecovery = synchronized(lock) {
        val records=mutableListOf<CaptureManifest>();val issues=mutableListOf<String>()
        val manifests=Files.walk(assets.root).use { s -> s.filter { Files.isRegularFile(it) && it.parent.fileName.toString()=="_captures" && it.fileName.toString().endsWith(".json") }.toList() }
        for(path in manifests) try {
            val prior=read(path)
            check(assets.journalPath(prior.projectId,prior.captureId)==path.normalize()) { "Manifest identity/path mismatch" }
            val ref=assets.existingOriginal(prior.projectId,prior.assetId)
            val changed=prior.original!=null && ref!=null && prior.original!=ref
            val state=when {
                ref==null -> CaptureFileState.MISSING_BYTES
                changed -> CaptureFileState.QUARANTINED
                basicCheck(ref) -> CaptureFileState.BYTES_DURABLE
                else -> CaptureFileState.QUARANTINED
            }
            // A known fingerprint survives missing/changed bytes. Only an uncommitted file is adopted.
            records+=save(prior.copy(original=prior.original ?: ref,state=state))
        } catch(e: Exception) { issues+="${path.fileName}: ${e.message}" }
        val claimed=records.mapNotNull { it.original?.key }.toSet()
        val orphaned=Files.walk(assets.root).use { stream -> stream.filter { Files.isRegularFile(it) && it.fileName.toString()=="original.jpg" && assets.root.relativize(it).nameCount==3 }
            .filter { assets.root.relativize(it).toString().replace('\\','/') !in claimed }.toList() }
        CaptureRecovery(records,issues,orphaned)
    }
}
