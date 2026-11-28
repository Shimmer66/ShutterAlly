package dev.aicamera.demo

import dev.aicamera.core.*
import dev.aicamera.jvm.*
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID
import javax.imageio.ImageIO
import kotlinx.serialization.json.*

private class EventLog(private val path: Path, private val task: String) {
    private val contract=EventContract.bundled()
    @Synchronized fun record(name: String,time: Long=System.nanoTime(),data: JsonObjectBuilder.()->Unit = {}) {
        val event=buildJsonObject {
            put("eventVersion",1);put("eventName",name);put("monotonicNs",time);put("taskId",task);data()
        }
        contract.validate(event)
        Files.createDirectories(path.parent)
        FileChannel.open(path,StandardOpenOption.CREATE,StandardOpenOption.WRITE,StandardOpenOption.APPEND).use { ch ->
            val buffer=ByteBuffer.wrap((event.toString()+"\n").toByteArray());while(buffer.hasRemaining()) ch.write(buffer);ch.force(true)
        }
    }
}
internal fun syntheticJpeg(): ByteArray {
    val image=BufferedImage(720,960,BufferedImage.TYPE_INT_RGB);val g=image.createGraphics()
    try {
        g.color=Color(50,90,130);g.fillRect(0,0,720,960)
        g.color=Color(180,145,105);g.fillOval(250,150,220,250)
        g.color=Color(220,205,175);g.fillRoundRect(180,390,360,480,60,60)
        g.color=Color.WHITE;g.drawString("SYNTHETIC JVM CAMERA INPUT",30,930)
    } finally {g.dispose()}
    return ByteArrayOutputStream().use { out -> check(ImageIO.write(image,"jpeg",out));out.toByteArray() }
}
fun main(args: Array<String>) {
    if(args.firstOrNull()=="coach") { runCoachingDemo(args.drop(1).toTypedArray());return }
    val command=args.firstOrNull()?.takeUnless { it.startsWith("--") } ?: "simulate"
    if(command !in setOf("simulate","recover")) error("Usage: simulate|recover --workspace PATH [--input JPEG] [--crash-after-bytes|--crash-after-publish]")
    fun option(key: String): String? { val index=args.indexOf(key);return if(index<0) null else args.getOrNull(index+1)?.takeUnless { it.startsWith("--") } ?: error("Value missing: $key") }
    val workspace=Path.of(option("--workspace") ?: "work/sdkless-${UUID.randomUUID()}").toAbsolutePath().normalize()
    val crashBytes="--crash-after-bytes" in args;val crashPublish="--crash-after-publish" in args
    require(!(crashBytes && crashPublish));if(command=="recover") require(!crashBytes && !crashPublish)
    if(command=="simulate") check(!Files.exists(workspace.resolve("state/initialized"))) { "Workspace already initialized; use recover or choose a new workspace" }
    else check(Files.exists(workspace.resolve("state/state.json"))) { "No initialized workspace to recover" }
    Files.createDirectories(workspace)
    val task="task-${UUID.randomUUID()}";val attempt="attempt-${UUID.randomUUID()}"
    val events=EventLog(workspace.resolve("events.jsonl"),task)
    events.record("task_started")
    val assets=FileAssets(workspace.resolve("private"))
    val journal=FileCaptureJournal(assets) { if(crashBytes) {
        System.err.println("Intentional demo process termination after original bytes. Recover: --workspace $workspace")
        Runtime.getRuntime().halt(72)
    } }
    val library=FilePhotoLibrary(workspace.resolve("library"),LibraryFault { point,id -> if(crashPublish && point==LibraryFaultPoint.AFTER_PUBLISH_MOVE) {
        System.err.println("Intentional demo process termination after published file, before local commit: $id")
        Runtime.getRuntime().halt(73)
    } })
    library.beforePublish={ id -> events.record("export_publishing") { put("exportId",id);put("publishDecisionId","publish-$id") } }
    var needsAttention=false
    val recoveryStates=mutableMapOf<String,Int>()
    val fingerprintConflicts=mutableListOf<String>()
    try { FileStateStore(workspace.resolve("state")).use { state ->
        val media=MediaCoordinator(state,library,assets,IdSource { UUID.randomUUID().toString() })
        if(command=="simulate") {
            media.createProject("demo")
            val recipe=Recipe("warm-v1");val version=ContextVersion("simulated-camera",1,1)
            val request=CaptureRequest("request-1","capture-1",version,recipe)
            val ledger=CapacityLedger();check(ledger.reserve(listOf("single-1")))
            val coordinator=CaptureCoordinator(NanoClock { System.nanoTime() },CaptureDevice { /* No actual camera on the JVM. */ },version)
            media.acquireProjectLease("demo").use {
                journal.prepare(CaptureManifest(projectId="demo",assetId="asset-1",captureId=request.captureId,recipe=recipe,context=version))
                events.record("attempt_started") { put("attemptId",attempt) }
                val result=coordinator.submit(request) as Submission.Accepted
                ledger.submitted("single-1")
                events.record("capture_accepted",result.capture.decision.validatedAtNs) {
                    put("attemptId",attempt);put("requestId",request.requestId);put("captureId",request.captureId);put("assetId","asset-1");put("mode","MANUAL");put("captureMode","SINGLE")
                }
                events.record("capture_submitted",result.capture.decision.submittedAtNs) {
                    put("attemptId",attempt);put("requestId",request.requestId);put("captureId",request.captureId);put("assetId","asset-1");put("mode","MANUAL");put("captureMode","SINGLE")
                    put("validatedAtNs",result.capture.decision.validatedAtNs);put("submittedAtNs",result.capture.decision.submittedAtNs);put("decisionReason","VALID_AT_SUBMIT")
                }
                events.record("capture_exposure_unknown") {put("captureId",request.captureId);put("assetId","asset-1");put("reason","SIMULATED_DEVICE_NO_SENSOR")}
                val input=option("--input")?.let { path -> val file=Path.of(path);require(Files.size(file)<=64L*1024*1024);Files.readAllBytes(file) } ?: syntheticJpeg()
                val saved=journal.recordBytes("demo",request.captureId,input)
                check(saved.state==CaptureFileState.BYTES_DURABLE) { "Input did not pass the basic image/container check; bytes quarantined" }
                coordinator.settle(request.captureId);ledger.durable("single-1")
                events.record("original_bytes_durable") {put("attemptId",attempt);put("captureId",request.captureId);put("assetId","asset-1")}
                media.registerAsset(AssetRecord("asset-1","demo",saved.original,DecodeState.UNCHECKED,executableRecipes=setOf(recipe.revision)))
                check(ledger.beginPixels("single-1"))
                try { renderAndSave(media,assets,library,saved,events,task) } finally { ledger.finishPixels("single-1") }
                check(ledger.snapshot().free==3)
                events.record("attempt_ended") {put("attemptId",attempt);put("outcome","success")}
            }
        } else {
            val scan=journal.recover()
            scan.records.groupingBy { it.state.name }.eachCount().forEach { (key,count) -> recoveryStates[key]=count }
            needsAttention=scan.records.any { it.state!=CaptureFileState.BYTES_DURABLE || it.captureMode=="GROUP" }
            check(scan.issues.isEmpty()) { "Capture recovery requires attention: ${scan.issues}" }
            state.read().projects.values.forEach { project ->
                if(project.deleteRequested) media.deleteProject(project.id)
                else media.reconcile(project.id)
            }
            scan.records.filter { it.state==CaptureFileState.BYTES_DURABLE && it.captureMode=="SINGLE" }.forEach { saved ->
                val project=state.read().projects[saved.projectId]
                if(project!=null && !project.deleteRequested && !project.deleted) media.acquireProjectLease(saved.projectId).use {
                    val old=state.read().assets[saved.assetId]
                    if(old?.original!=null && old.original!=saved.original) {
                        // Older recovery versions may already have overwritten the manifest fingerprint.
                        needsAttention=true;fingerprintConflicts+=saved.captureId
                    } else {
                        if(old==null) media.registerAsset(AssetRecord(saved.assetId,saved.projectId,saved.original,DecodeState.UNCHECKED,executableRecipes=setOf(saved.recipe.revision)))
                        renderAndSave(media,assets,library,saved,events,task)
                    }
                }
            }
            check(scan.unclaimedOriginals.isEmpty()) { "Unclaimed originals preserved for manual review: ${scan.unclaimedOriginals.size}" }
        }
        events.record("task_ended") {put("outcome",if(needsAttention) "failure" else "success")}
        val snapshot=state.read()
        val report=buildJsonObject {
            put("implementation","SDK-free Kotlin/JVM reference prototype")
            put("usesAndroidSdk",false);put("usesRealCamera",false)
            put("status",if(needsAttention) "NEEDS_ATTENTION" else "COMPLETED")
            put("recoveryStates",buildJsonObject { recoveryStates.forEach { (key,count) -> put(key,count) } })
            put("fingerprintConflicts",JsonArray(fingerprintConflicts.map { JsonPrimitive(it) }))
            put("inputType",if(command=="simulate" && option("--input")==null) "synthetic JPEG" else "provided/recovered JPEG")
            put("workspace",workspace.toString());put("visiblePhotoCount",library.visibleCount())
            put("exports",JsonArray(snapshot.exports.values.map { job -> buildJsonObject {put("id",job.id);put("status",job.status.name);put("generation",job.generation)} }))
            put("privateOriginals",snapshot.assets.size);put("sensorPerformanceMeasured",false)
        }
        Files.writeString(workspace.resolve("report.json"),Json {prettyPrint=true}.encodeToString(JsonObject.serializer(),report))
        println(Json {prettyPrint=true}.encodeToString(JsonObject.serializer(),report))
    } } catch(e: Exception) {
        runCatching { events.record("task_ended") { put("outcome","failure") } }
        throw e
    }
    if(needsAttention) kotlin.system.exitProcess(2)
}
private fun renderAndSave(media: MediaCoordinator,assets: FileAssets,library: FilePhotoLibrary,saved: CaptureManifest,events: EventLog,task: String) {
    var asset=media.snapshot().assets.getValue(saved.assetId)
    if(saved.recipe.revision !in asset.results || !assets.available(asset.results.getValue(saved.recipe.revision))) {
        events.record("render_started") {put("assetId",asset.id);put("recipeRevision",saved.recipe.revision);put("renderJobId","render-${saved.captureId}")}
        try {
            val result=JvmImageProcessor(assets).render(saved.projectId,saved.assetId,saved.original!!,saved.recipe)
            asset=asset.copy(decode=DecodeState.VERIFIED,results=asset.results+(saved.recipe.revision to result.payload))
            media.registerAsset(asset)
            events.record("image_decode_verified") {put("assetId",asset.id);put("decoderVersion","JDK-ImageIO-reference")}
            events.record("render_completed") {put("assetId",asset.id);put("recipeRevision",saved.recipe.revision);put("renderJobId","render-${saved.captureId}")}
        } catch(e: Exception) {
            if(e is ImageDecodeException) {
                media.registerAsset(asset.copy(decode=DecodeState.FAILED))
                events.record("image_decode_failed") {put("assetId",asset.id);put("reason",e.message ?: "DECODE_FAILED")}
            } else events.record("render_failed") {put("assetId",asset.id);put("recipeRevision",saved.recipe.revision);put("renderJobId","render-${saved.captureId}");put("reason",e.message ?: "RENDER_FAILED")}
            throw e
        }
    }
    val op="save-${saved.captureId}-${saved.recipe.revision}"
    val accepted=media.requestExport(saved.projectId,saved.assetId,saved.recipe.revision,"public-images:reference",op) as? ExportAcceptance.Accepted
        ?: error("Export source needs preparation or explicit restoration")
    val job=accepted.job
    events.record("export_intent_accepted") {
        put("assetId",asset.id);put("recipeRevision",saved.recipe.revision);put("exportId",job.id);put("operationId",op);put("destinationKey",job.family.destinationKey);put("copyGeneration",job.generation)
    }
    check(media.execute(job.id) is ExportExecution.Saved)
    events.record("export_committed") {
        put("assetId",asset.id);put("recipeRevision",saved.recipe.revision);put("exportId",job.id);put("destinationKey",job.family.destinationKey);put("copyGeneration",job.generation);put("uriPublishedVerified",true)
    }
    val duplicate=media.requestExport(saved.projectId,saved.assetId,saved.recipe.revision,"public-images:reference","repeat-$task-${saved.captureId}") as ExportAcceptance.Accepted
    check(duplicate.job.id==job.id) { "Logical deduplication failed" }
    check(library.inspect(job.handle ?: media.snapshot().exports.getValue(job.id).handle!!).visibility==ItemVisibility.PUBLISHED)
}
