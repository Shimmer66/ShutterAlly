package dev.aicamera.core

import java.io.InputStream
import kotlinx.serialization.Serializable

@Serializable enum class DecodeState { UNCHECKED, VERIFIED, FAILED }
@Serializable data class PayloadRef(val key: String, val sha256: String, val size: Long) {
    init {
        require(key.isNotBlank() && sha256.length == 64 &&
            sha256.all { it in 'a'..'f' || it in '0'..'9' } && size >= 0)
    }
}
@Serializable data class AssetRecord(val id: String, val projectId: String, val original: PayloadRef? = null,
    val decode: DecodeState = DecodeState.UNCHECKED, val results: Map<String,PayloadRef> = emptyMap(), val executableRecipes: Set<String> = emptySet())
@Serializable data class ProjectRecord(val id: String, val deleteRequested: Boolean = false, val deleteDecided: Boolean = false, val deleted: Boolean = false)
@Serializable enum class ExportStatus { PLANNED, PENDING, PUBLISHING, COMMITTED, UNKNOWN, CANCELED, EXTERNALLY_MISSING, MISSING_UNCERTAIN }
@Serializable data class ExportFamily(val assetId: String, val recipeRevision: String, val destinationKey: String)
@Serializable data class ExportJob(val id: String, val projectId: String, val family: ExportFamily, val generation: Int,
    val payload: PayloadRef, val status: ExportStatus = ExportStatus.PLANNED, val handle: String? = null)
@Serializable data class OperationBinding(val family: ExportFamily, val exportId: String)
@Serializable data class MediaSnapshot(val version: Int = 1, val projects: Map<String,ProjectRecord> = emptyMap(),
    val assets: Map<String,AssetRecord> = emptyMap(), val exports: Map<String,ExportJob> = emptyMap(),
    val operations: Map<String,OperationBinding> = emptyMap()) {
    fun validate() {
        require(version == 1) { "Unsupported media schema version" }
        require(projects.all { (id,p) -> id==p.id }) { "Project identity mismatch" }
        require(exports.values.all { it.family.assetId.isNotBlank() && it.family.recipeRevision.isNotBlank() && it.family.destinationKey.isNotBlank() })
        require(exports.values.all { it.status !in setOf(ExportStatus.PENDING,ExportStatus.PUBLISHING,ExportStatus.COMMITTED,ExportStatus.UNKNOWN,ExportStatus.EXTERNALLY_MISSING,ExportStatus.MISSING_UNCERTAIN) || it.handle!=null })
        require(exports.values.map { it.family to it.generation }.toSet().size == exports.size) { "Duplicate logical export key" }
        require(exports.all { (id,j) -> id == j.id && j.projectId in projects && j.generation >= 0 })
        require(assets.all { (id,a) -> id == a.id && a.projectId in projects })
        require(operations.values.all { binding -> exports[binding.exportId]?.family == binding.family })
    }
}
interface StateStore { fun read(): MediaSnapshot; fun <T> transaction(change: (MediaSnapshot) -> Pair<MediaSnapshot,T>): T }
interface PayloadSource {
    fun available(payload: PayloadRef): Boolean
    fun <T> withReadLease(payload: PayloadRef, action: (InputStream) -> T): T
    fun deleteProject(projectId: String)
}
enum class ItemVisibility { PENDING, PUBLISHED, MISSING, UNKNOWN }
data class LibraryItem(val visibility: ItemVisibility, val sha256: String? = null)
enum class PublishResult { CONFIRMED, UNKNOWN }
enum class ConditionalDelete { DELETED, ALREADY_PUBLISHED, UNKNOWN }
interface PhotoLibrary {
    fun find(exportId: String): List<String>
    fun createPending(job: ExportJob): String
    fun write(handle: String, payload: PayloadRef, source: PayloadSource)
    /** PENDING/MISSING must be quiescent observations; possible in-flight effects require UNKNOWN. */
    fun inspect(handle: String): LibraryItem
    fun publish(handle: String): PublishResult
    fun deleteIfPending(handle: String): ConditionalDelete
}
enum class RestoreCapability { COPY_SAME_RESULT, REGENERATE_SAME_RECIPE, CHOOSE_NEW_STYLE, RECORD_ONLY }
object RestoreResolver {
    fun resolve(asset: AssetRecord, recipe: String, source: PayloadSource): RestoreCapability = when {
        asset.results[recipe]?.let(source::available) == true -> RestoreCapability.COPY_SAME_RESULT
        asset.original == null || !source.available(asset.original) || asset.decode == DecodeState.FAILED -> RestoreCapability.RECORD_ONLY
        recipe in asset.executableRecipes -> RestoreCapability.REGENERATE_SAME_RECIPE
        else -> RestoreCapability.CHOOSE_NEW_STYLE
    }
}
enum class ExportKind { SAVE, RESTORE }
sealed interface ExportAcceptance {
    data class Accepted(val job: ExportJob): ExportAcceptance
    data class NeedsPreparation(val capability: RestoreCapability): ExportAcceptance
    data class NeedsRestore(val exportId: String): ExportAcceptance
    data class Rejected(val reason: String): ExportAcceptance
}
sealed interface ExportExecution {
    data class Saved(val job: ExportJob): ExportExecution
    data class Pending(val job: ExportJob): ExportExecution
    data class Canceled(val job: ExportJob): ExportExecution
}
enum class DeleteResult { DELETED, PENDING_RECONCILE }
