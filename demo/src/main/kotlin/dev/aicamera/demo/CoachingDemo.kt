package dev.aicamera.demo

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

private class ReplayClock(var ns: Long=0): NanoClock { override fun now()=ns }
private val coachJson=Json { encodeDefaults=true;prettyPrint=false }
private fun event(type: String,atMs: Long,fields: JsonObjectBuilder.()->Unit = {}) = buildJsonObject { put("type",type);put("atMs",atMs);fields() }

private fun sampleReplay(scenario: String): List<JsonObject> {
    require(scenario in setOf("ready","cancel","stale","switch","skip")) { "Unknown scenario" }
    val context=ContextVersion("coaching-demo",1,1,1)
    val events=mutableListOf(event("confirm",0))
    for(i in 0..12) {
        val t=i*100L
        if(scenario=="skip" && i==5) events+=event("skip",t) { put("stepId","left-arm") }
        val signals=mapOf(CoachSignal.SHOULDER_TURN_DEG to SignalValue(if(i<4) 0.0 else 25.0,1.0),
            CoachSignal.HEAD_YAW_DEG to SignalValue(0.0,1.0),CoachSignal.LEFT_ELBOW_DEG to SignalValue(130.0,1.0),
            CoachSignal.SMILE to SignalValue(if(i<11) 0.0 else .6,1.0))+
            listOf(CoachSignal.FACE_RELIABLE,CoachSignal.EYES_OPEN,CoachSignal.IMAGE_CLEAR,CoachSignal.MOTION_STABLE,CoachSignal.FRAMING_READY).associateWith { SignalValue(1.0,1.0) }
        val obs=CoachingObservation(if(scenario=="skip" && i>=5) context.copy(coachRevision=2) else context,"sample-$i",t*1_000_000L,
            1,1.0,"sample-subject",if(scenario=="skip") signals-CoachSignal.LEFT_ELBOW_DEG else signals,"SYNTHETIC_REPLAY_NOT_A_MODEL",true,true)
        events+=event("frame",t) { put("observation",coachJson.encodeToJsonElement(obs)) }
    }
    when(scenario) {
        "cancel"->events+=event("cancel",1250)
        "stale"->events+=event("tick",1450)
        "switch"-> { events+=event("select",1250) { put("templateId","simple-front") };events+=events.last { it["type"]?.jsonPrimitive?.content=="frame" }.let { old -> buildJsonObject { old.forEach { (k,v)->put(k,v) };put("atMs",1300) } } }
    }
    return events
}

internal fun runCoachingDemo(args: Array<String>) {
    val options = CoachingOptions.parse(args)
    if (options.list) { println(coachJson.encodeToString(PoseCatalog.templates));return }
    val workspace = options.workspace
    val replay = options.replay?.let { path ->
        require(Files.size(path) <= 4L * 1024 * 1024) { "Replay limit: 4 MiB" }
        Files.readAllLines(path).filter(String::isNotBlank).also { require(it.size <= 10_000) }
            .map { coachJson.parseToJsonElement(it).jsonObject }
    } ?: sampleReplay(options.scenario)
    validateCoachingReplay(replay, options.pose)
    options.image?.let { require(Files.isRegularFile(it) && Files.size(it) <= 64L * 1024 * 1024) { "Invalid JPEG input" } }
    if(Files.exists(workspace)) check(Files.list(workspace).use { !it.findAny().isPresent }) { "Use a fresh, empty workspace" }
    Files.createDirectories(workspace)
    Files.createFile(workspace.resolve("coach-initialized"))
    Files.writeString(workspace.resolve("coach-input.jsonl"),replay.joinToString("\n")+"\n")
    val clock = ReplayClock()
    val timeline = mutableListOf<JsonObject>()
    val submissions = mutableListOf<SubmittedCapture>()
    val session = CoachingSession(clock, CaptureDevice { submissions += it }, ContextVersion("coaching-demo",1,1),
        templateId = options.pose, expression = options.expression)
    if (options.automatic) session.arm()
    val processing=mutableListOf<Long>()
    fun record(type: String,snapshot: CoachSnapshot) { timeline+=buildJsonObject { put("event",type);put("atNs",clock.ns);put("state",coachJson.encodeToJsonElement(snapshot)) } }
    record("start",session.snapshot())
    for(e in replay) {
        val ms=e.getValue("atMs").jsonPrimitive.long
        require(ms>=0);val ns=Math.multiplyExact(ms,1_000_000L);require(ns>=clock.ns) { "Replay time must be monotonic" };clock.ns=ns
        val begin=System.nanoTime()
        val state=when(val type=e.getValue("type").jsonPrimitive.content) {
            "confirm"->session.confirmDemonstration()
            "frame"->session.observe(coachJson.decodeFromJsonElement(CoachingObservation.serializer(),e.getValue("observation")))
            "tick"->session.snapshot()
            "cancel"->session.cancel()
            "select"->session.select(e.getValue("templateId").jsonPrimitive.content)
            "expression"->session.setExpression(ExpressionGoal.valueOf(e.getValue("goal").jsonPrimitive.content))
            "skip"->session.skipStep(e.getValue("stepId").jsonPrimitive.content)
            "skip-expression"->session.skipExpression()
            "subject-changed"->session.subjectChanged()
            "arm"->session.arm()
            else->error("Unknown replay event $type")
        }
        processing+=System.nanoTime()-begin;record(e.getValue("type").jsonPrimitive.content,state)
    }
    val outcome = if (options.automatic || options.manual) {
        saveCoachedCapture(workspace, session, options).also { record("capture-result", session.snapshot()) }
    } else CoachingCaptureOutcome("NOT_REQUESTED", 0)
    val report=buildJsonObject {
        put("implementation","SDK-free coaching prototype 0.2.3");put("usesAndroidSdk",false);put("usesRealCamera",false)
        put("observationSource",if(options.replay==null) "SYNTHETIC_REPLAY" else "EXTERNAL_REPLAY")
        put("modelsRunInJvm",false);put("humanPhotoQualityValidated",false);put("templateEvidence","DRAFT_NOT_USER_VALIDATED")
        put("captureResult",outcome.result);put("deviceCalls",submissions.size);put("visiblePhotoCount",outcome.visiblePhotos)
        put("finalState",coachJson.encodeToJsonElement(session.snapshot()));put("events",JsonArray(timeline))
        put("decisionTiming",buildJsonObject { put("samples",processing.size);put("p95Ns",processing.sorted()[((processing.size-1)*.95).toInt()]);put("includesInferenceOrSensorLatency",false) })
    }
    val pretty=Json { prettyPrint=true }.encodeToString(JsonObject.serializer(),report)
    Files.writeString(workspace.resolve("coach-report.json"),pretty)
    writeCoachingPreview(workspace,report)
    println(pretty)
}
