package dev.aicamera.core

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One coordinator instance owns a store. File adapters also enforce one writer process. */
class MediaCoordinator(private val store: StateStore, private val library: PhotoLibrary, private val source: PayloadSource,
    private val ids: IdSource) {
    private class Gate { val lock=ReentrantLock(); val settled=lock.newCondition(); var active=0; val runningExports=mutableSetOf<String>() }
    private val gates=ConcurrentHashMap<String,Gate>()
    private fun gate(project: String) = gates.computeIfAbsent(project) { Gate() }
    private fun updateJob(id: String, change: (ExportJob)->ExportJob): ExportJob = store.transaction { s ->
        val next=change(s.exports.getValue(id)); s.copy(exports=s.exports+(id to next)) to next
    }
    fun createProject(id: String) = store.transaction { s ->
        require(id.isNotBlank()); check(id !in s.projects)
        s.copy(projects=s.projects+(id to ProjectRecord(id))) to Unit
    }
    fun registerAsset(asset: AssetRecord) = gate(asset.projectId).lock.withLock {
        store.transaction { s ->
            val p=s.projects.getValue(asset.projectId);check(!p.deleteRequested && !p.deleted)
            val old=s.assets[asset.id];check(old==null || old.projectId==asset.projectId)
            if(old!=null) {
                require(old.original==null || old.original==asset.original) { "Original assets are immutable" }
                require(old.results.all { (revision,payload) -> asset.results[revision]==payload }) { "Recipe outputs are immutable; use a new revision" }
            }
            s.copy(assets=s.assets+(asset.id to asset)) to Unit
        }
    }
    class ProjectLease internal constructor(private val release: ()->Unit): AutoCloseable {
        private val closed=java.util.concurrent.atomic.AtomicBoolean(false)
        override fun close() { if(closed.compareAndSet(false,true)) release() }
    }
    /** Camera/journal/render adapters hold this until their private-file activity is quiescent. */
    fun acquireProjectLease(projectId: String): ProjectLease {
        val g=gate(projectId)
        g.lock.withLock {
            val p=store.read().projects.getValue(projectId);check(!p.deleteRequested && !p.deleted) { "Project deleting" }
            g.active++
        }
        return ProjectLease { g.lock.withLock { g.active--;g.settled.signalAll() } }
    }
    fun snapshot(): MediaSnapshot = store.read()
    fun restoreCapability(assetId: String, recipe: String): RestoreCapability = RestoreResolver.resolve(store.read().assets.getValue(assetId),recipe,source)

    fun requestExport(projectId: String, assetId: String, recipe: String, destination: String, operationId: String,
        kind: ExportKind = ExportKind.SAVE): ExportAcceptance = gate(projectId).lock.withLock {
        require(recipe.isNotBlank() && destination.isNotBlank() && operationId.isNotBlank())
        val before=store.read();val asset=before.assets[assetId] ?: return@withLock ExportAcceptance.Rejected("ASSET_MISSING")
        if (asset.projectId!=projectId) return@withLock ExportAcceptance.Rejected("ASSET_PROJECT_MISMATCH")
        val family=ExportFamily(assetId,recipe,destination)
        val latest=before.exports.values.filter { it.family==family }.maxByOrNull { it.generation }
        if (latest?.status==ExportStatus.COMMITTED) reconcileJob(latest)
        // Lookup, unique logical key, command binding and deletion check share one durable transaction.
        store.transaction { s ->
            val project=s.projects.getValue(projectId)
            if (project.deleteRequested || project.deleted) return@transaction s to ExportAcceptance.Rejected("PROJECT_DELETING")
            val oldOperation=s.operations[operationId]
            if (oldOperation!=null) {
                require(oldOperation.family==family) { "Operation ID reused with different input" }
                return@transaction s to ExportAcceptance.Accepted(s.exports.getValue(oldOperation.exportId))
            }
            val current=s.exports.values.filter { it.family==family }.maxByOrNull { it.generation }
            if (current!=null && current.status !in setOf(ExportStatus.EXTERNALLY_MISSING,ExportStatus.MISSING_UNCERTAIN,ExportStatus.CANCELED)) {
                val next=s.copy(operations=s.operations+(operationId to OperationBinding(family,current.id)))
                return@transaction next to ExportAcceptance.Accepted(current)
            }
            if (current!=null && current.status in setOf(ExportStatus.EXTERNALLY_MISSING,ExportStatus.MISSING_UNCERTAIN) && kind!=ExportKind.RESTORE)
                return@transaction s to ExportAcceptance.NeedsRestore(current.id)
            if (current?.status==ExportStatus.CANCELED) return@transaction s to ExportAcceptance.Rejected("EXPORT_CANCELED")
            val capability=RestoreResolver.resolve(asset,recipe,source)
            if (capability!=RestoreCapability.COPY_SAME_RESULT) return@transaction s to ExportAcceptance.NeedsPreparation(capability)
            val generation=if (current==null) 0 else current.generation+1
            val id=ids.next();check(id !in s.exports)
            val job=ExportJob(id,projectId,family,generation,asset.results.getValue(recipe))
            val next=s.copy(exports=s.exports+(id to job),operations=s.operations+(operationId to OperationBinding(family,id)))
            next to ExportAcceptance.Accepted(job)
        }
    }

    fun execute(exportId: String): ExportExecution {
        val initial=store.read().exports.getValue(exportId);val g=gate(initial.projectId)
        g.lock.withLock {
            val p=store.read().projects.getValue(initial.projectId)
            if (p.deleteRequested || p.deleted) return ExportExecution.Canceled(initial)
            if (!g.runningExports.add(exportId)) return ExportExecution.Pending(store.read().exports.getValue(exportId))
            g.active++
        }
        try {
            var job=g.lock.withLock { reconcileJob(store.read().exports.getValue(exportId)) }
            if (job.status==ExportStatus.COMMITTED) return ExportExecution.Saved(job)
            if (job.status in setOf(ExportStatus.UNKNOWN,ExportStatus.PUBLISHING,ExportStatus.EXTERNALLY_MISSING,ExportStatus.MISSING_UNCERTAIN)) return ExportExecution.Pending(job)
            if (job.status==ExportStatus.CANCELED) return ExportExecution.Canceled(job)
            var handle=job.handle
            if (handle==null) {
                val found=library.find(job.id)
                check(found.size<=1) { "Conflicting photo-library rows" }
                handle=found.singleOrNull() ?: library.createPending(job)
                // Durable handle precedes publication.
                job=updateJob(job.id) { it.copy(handle=handle,status=ExportStatus.PENDING) }
            }
            library.write(handle,job.payload,source)
            return g.lock.withLock {
                val mayPublish=store.transaction { s ->
                    val p=s.projects.getValue(job.projectId)
                    val latest=s.exports.getValue(job.id)
                    if (p.deleteRequested || p.deleteDecided || p.deleted) s to false
                    else s.copy(exports=s.exports+(job.id to latest.copy(status=ExportStatus.PUBLISHING))) to true
                }
                if (!mayPublish) {
                    val canceled=settleCanceled(job.id,handle)
                    if (canceled.status==ExportStatus.UNKNOWN) ExportExecution.Pending(canceled) else ExportExecution.Canceled(canceled)
                } else {
                    val outcome=try { library.publish(handle) } catch (_: Exception) { PublishResult.UNKNOWN }
                    if (outcome==PublishResult.CONFIRMED) {
                        val observed=library.inspect(handle)
                        if (observed.visibility==ItemVisibility.PUBLISHED && observed.sha256==job.payload.sha256)
                            ExportExecution.Saved(updateJob(job.id) { it.copy(status=ExportStatus.COMMITTED) })
                        else ExportExecution.Pending(updateJob(job.id) { it.copy(status=ExportStatus.UNKNOWN) })
                    } else ExportExecution.Pending(updateJob(job.id) { it.copy(status=ExportStatus.UNKNOWN) })
                }
            }
        } finally { g.lock.withLock { g.runningExports.remove(exportId);g.active--;g.settled.signalAll() } }
    }
    fun reconcile(projectId: String): List<ExportJob> = gate(projectId).lock.withLock {
        store.read().exports.values.filter { it.projectId==projectId }.map { reconcileJob(it) }
    }
    private fun reconcileJob(initial: ExportJob): ExportJob {
        var job=initial
        if (job.status==ExportStatus.CANCELED) return job
        if (job.handle==null) {
            val found=library.find(job.id)
            if (found.size!=1) return job
            job=updateJob(job.id) { it.copy(handle=found.single(),status=ExportStatus.PENDING) }
        }
        val item=library.inspect(job.handle!!)
        return when(item.visibility) {
            ItemVisibility.PUBLISHED -> if (item.sha256==job.payload.sha256) updateJob(job.id) { it.copy(status=ExportStatus.COMMITTED) }
                else updateJob(job.id) { it.copy(status=ExportStatus.UNKNOWN) }
            ItemVisibility.UNKNOWN -> updateJob(job.id) { it.copy(status=ExportStatus.UNKNOWN) }
            ItemVisibility.MISSING -> if (job.status==ExportStatus.COMMITTED) updateJob(job.id) { it.copy(status=ExportStatus.EXTERNALLY_MISSING) }
                else if (job.status in setOf(ExportStatus.PUBLISHING,ExportStatus.UNKNOWN)) updateJob(job.id) { it.copy(status=ExportStatus.MISSING_UNCERTAIN) } else job
            ItemVisibility.PENDING -> if (store.read().projects.getValue(job.projectId).deleteRequested) settleCanceled(job.id,job.handle!!)
                else if (job.status in setOf(ExportStatus.PUBLISHING,ExportStatus.UNKNOWN)) updateJob(job.id) { it.copy(status=ExportStatus.PENDING) } else job
        }
    }
    private fun settleCanceled(id: String, handle: String): ExportJob = when(library.deleteIfPending(handle)) {
        ConditionalDelete.DELETED -> updateJob(id) { it.copy(status=ExportStatus.CANCELED) }
        ConditionalDelete.UNKNOWN -> updateJob(id) { it.copy(status=ExportStatus.UNKNOWN) }
        ConditionalDelete.ALREADY_PUBLISHED -> {
            val item=library.inspect(handle);val job=store.read().exports.getValue(id)
            updateJob(id) { it.copy(status=if(item.sha256==job.payload.sha256) ExportStatus.COMMITTED else ExportStatus.UNKNOWN) }
        }
    }
    /** Intent is persisted before waiting for the same project's in-flight publication fence. */
    fun deleteProject(projectId: String): DeleteResult {
        store.transaction { s ->
            val p=s.projects.getValue(projectId)
            s.copy(projects=s.projects+(projectId to p.copy(deleteRequested=true))) to Unit
        }
        val g=gate(projectId)
        return g.lock.withLock {
            while(g.active>0) g.settled.await()
            store.read().exports.values.filter { it.projectId==projectId }.forEach { job ->
                val reconciled=reconcileJob(job)
                if (reconciled.status in setOf(ExportStatus.UNKNOWN,ExportStatus.PUBLISHING)) return@withLock DeleteResult.PENDING_RECONCILE
                if (reconciled.status in setOf(ExportStatus.PLANNED,ExportStatus.PENDING)) {
                    val canceled=if(reconciled.handle==null) updateJob(job.id) { it.copy(status=ExportStatus.CANCELED) }
                        else settleCanceled(job.id,reconciled.handle)
                    if (canceled.status==ExportStatus.UNKNOWN) return@withLock DeleteResult.PENDING_RECONCILE
                }
            }
            store.transaction { s -> s.copy(projects=s.projects+(projectId to s.projects.getValue(projectId).copy(deleteDecided=true))) to Unit }
            source.deleteProject(projectId)
            store.transaction { s -> s.copy(projects=s.projects+(projectId to s.projects.getValue(projectId).copy(deleted=true)),
                assets=s.assets.filterValues { it.projectId!=projectId }) to Unit }
            DeleteResult.DELETED
        }
    }
}
