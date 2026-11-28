package dev.aicamera.demo

import dev.aicamera.core.*
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class CoachingDemoTest {
    @TempDir lateinit var directory: Path

    @Test fun `removed unknown and repeated options fail before creating a workspace`() {
        val bad = listOf(
            arrayOf("--voice"), arrayOf("--unknown"), arrayOf("--auto","--capture"),
            arrayOf("--pose","natural-turn","--pose","simple-front"), arrayOf("--pose")
        )
        for ((index,args) in bad.withIndex()) {
            val workspace=directory.resolve("invalid-$index")
            assertThrows(Exception::class.java) { runCoachingDemo(arrayOf("--workspace",workspace.toString(),*args)) }
            assertFalse(Files.exists(workspace))
        }
    }

    @Test fun `malformed and backward replays fail before claiming a workspace`() {
        val replays=listOf(
            """{"type":"unknown","atMs":0}""",
            """{"type":"tick","atMs":2}
                {"type":"tick","atMs":1}""",
            """{"type":"skip","atMs":0,"stepId":"missing"}"""
        )
        for((index,text) in replays.withIndex()) {
            val replay=directory.resolve("invalid-$index.jsonl");Files.writeString(replay,text.trimIndent())
            val workspace=directory.resolve("workspace-$index")
            assertThrows(Exception::class.java) { runCoachingDemo(arrayOf("--workspace",workspace.toString(),"--replay",replay.toString())) }
            assertFalse(Files.exists(workspace))
        }
    }

    @Test fun `refused automatic capture leaves no prepared photo or media state`() {
        val workspace=directory.resolve("canceled")
        runCoachingDemo(arrayOf("--auto","--scenario","cancel","--workspace",workspace.toString()))
        val report=Json.parseToJsonElement(Files.readString(workspace.resolve("coach-report.json"))).jsonObject
        assertEquals("NOT_ARMED",report.getValue("captureResult").jsonPrimitive.content)
        assertEquals(0,report.getValue("deviceCalls").jsonPrimitive.int)
        assertFalse(Files.exists(workspace.resolve("private")))
        assertFalse(Files.exists(workspace.resolve("state")))
    }

    @Test fun `preview safely round trips script-like text and copies packaged assets`() {
        val text="</script><b>example</b>"
        val state=CoachSnapshot(ContextVersion("cam",1,1),"natural-turn",ExpressionGoal.NEUTRAL,
            CoachPhase.BODY,"BODY",CoachCue("key",CoachActor.SUBJECT,CueReference.SUBJECT_BODY,text))
        val report=buildJsonObject {
            put("events",buildJsonArray { add(buildJsonObject {
                put("atNs",0);put("state",Json.encodeToJsonElement(state))
            }) })
        }
        writeCoachingPreview(directory,report)
        val html=Files.readString(directory.resolve("coach-preview.html"))
        assertFalse(html.contains(text))
        val data=html.substringAfter("type=\"application/json\">").substringBefore("</script>")
        val event=Json.parseToJsonElement(data).jsonObject.getValue("events").jsonArray.single().jsonObject
        assertEquals(text,event.getValue("screen").jsonObject.getValue("text").jsonPrimitive.content)
        assertTrue(Files.exists(directory.resolve("coach-preview.css")))
        assertTrue(Files.exists(directory.resolve("coach-preview.js")))
        for(pose in PoseCatalog.templates) assertTrue(Files.exists(directory.resolve(pose.illustration)))
    }
}
