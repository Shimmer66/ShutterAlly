package dev.aicamera.app

import android.Manifest
import android.os.SystemClock
import android.view.View
import android.widget.ImageButton
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import org.hamcrest.Matchers.not
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import kotlinx.serialization.encodeToString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Local HTTP fixture, never a real model: verifies frames flow while the assistant window is open. */
@RunWith(AndroidJUnit4::class)
class AssistantIntegrationTest {
    private fun await(condition: () -> Boolean) {
        val end=SystemClock.elapsedRealtime()+30000
        while(SystemClock.elapsedRealtime()<end) { if(condition()) return;SystemClock.sleep(100) }
        fail("Assistant integration timed out")
    }
    @Test fun missingConfigurationOnlyShowsADotAndConnectionNavigationPreservesTheDraft() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val store=ApiSettingsStore(app);val prior=store.readProfiles()
        val intents=PhotographyIntentStore(app);val oldIntent=intents.read()
        try {
            store.clear();intents.save("")
            ActivityScenario.launch(CameraActivity::class.java).use {
                onView(withId(R.id.ai_toggle)).perform(click())
                onView(withId(R.id.assistant_config_dot)).check(matches(isDisplayed()))
                onView(withId(R.id.assistant_status)).check(matches(not(isDisplayed())))
                onView(withText(R.string.ai_unconfigured)).check(doesNotExist())
                onView(withText(R.string.intent_backlit)).check(doesNotExist())
                onView(withText(R.string.ai_continuous)).check(doesNotExist())
                onView(withId(R.id.assistant_more)).perform(click())
                onView(withText(R.string.assistant_shortcuts)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
                onView(withText(R.string.intent_backlit)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
                val draft="逆光人像，人物亮一点，背景不要过曝"
                onView(withId(R.id.assistant_input)).check(matches(withText(draft)))
                onView(withId(R.id.assistant_more)).perform(click())
                onView(withText(R.string.assistant_connection)).inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
                onView(withId(R.id.api_url)).check(matches(isDisplayed()))
                store.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:1/v1","fixture-only","fixture")))
                androidx.test.espresso.Espresso.pressBack()
                onView(withId(R.id.assistant_input)).check(matches(withText(draft)))
                onView(withId(R.id.assistant_config_dot)).check(matches(not(isDisplayed())))
                onView(withId(R.id.assistant_status)).check(matches(not(isDisplayed())))
                onView(withId(R.id.assistant_close)).perform(click())
                onView(withId(R.id.ai_toggle)).perform(longClick())
                onView(withId(R.id.assistant_input)).check(matches(withText(draft)))
            }
        } finally { store.saveProfiles(prior);intents.save(oldIntent) }
    }
    @Test fun pausingAnExplicitRequestDoesNotTurnItIntoContinuousGuidanceOnResume() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val store=ApiSettingsStore(app);val prior=store.readProfiles()
        val intents=PhotographyIntentStore(app);val oldIntent=intents.read()
        val server=ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout=15000 }
        val pool=Executors.newSingleThreadExecutor()
        val accepted=pool.submit<java.net.Socket> { server.accept() }
        try {
            store.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1","fixture-only","fixture")))
            ActivityScenario.launch(CameraActivity::class.java).use { s ->
                await { var ready=false;s.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
                    it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready }
                onView(withId(R.id.ai_toggle)).perform(longClick())
                onView(withId(R.id.assistant_input)).perform(replaceText("自然人像"))
                onView(withId(R.id.assistant_send)).perform(click())
                accepted.get(15,TimeUnit.SECONDS).use {
                    assertTrue(i.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
                    await { s.state!=androidx.lifecycle.Lifecycle.State.RESUMED }
                    app.startActivity(android.content.Intent(app,CameraActivity::class.java).addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                    await { s.state==androidx.lifecycle.Lifecycle.State.RESUMED }
                    onView(withId(R.id.assistant_more)).check(matches(not(isSelected())))
                    onView(withId(R.id.assistant_close)).perform(click())
                }
            }
        } finally { server.close();pool.shutdownNow();store.saveProfiles(prior);intents.save(oldIntent) }
    }
    @Test fun dialogSendsCurrentFramesAndBoundedHistoryWithoutStartingContinuousAnalysis() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val store=ApiSettingsStore(app);val profiles=store.readProfiles()
        val intentStore=PhotographyIntentStore(app);val priorIntent=intentStore.read()
        val server=ServerSocket(0,2,java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout=20000 }
        val pool=Executors.newSingleThreadExecutor();val count=AtomicInteger()
        val requests=pool.submit<List<JSONObject>> {
            (1..4).map { round -> server.accept().use { socket ->
                socket.soTimeout=10000
                val input=socket.getInputStream().buffered()
                fun line(): String {
                    val b=java.io.ByteArrayOutputStream()
                    while(true) { val n=input.read();check(n>=0);if(n==10) break;check(b.size()<8192);b.write(n) }
                    return b.toString("UTF-8").trimEnd('\r')
                }
                check(line()=="POST /v1/responses HTTP/1.1")
                val headers=mutableMapOf<String,String>()
                while(true) { val v=line();if(v.isEmpty()) break;headers[v.substringBefore(':').lowercase()]=v.substringAfter(':').trim() }
                val size=headers.getValue("content-length").toInt();check(size in 1..4_000_000)
                val body=ByteArray(size);var pos=0
                while(pos<size) { val n=input.read(body,pos,size-pos);check(n>0);pos+=n }
                count.incrementAndGet()
                val advice=PhotoAdvice(PhotoAssessment.REVISE,CoachActor.PHOTOGRAPHER,PhotoGoal.LIGHT,
                    "测试建议第${round}轮","local HTTP fixture",false,null)
                val response=JSONObject().put("id","assistant-fixture-$round").put("model","fixture").put("status","completed")
                    .put("output",JSONArray().put(JSONObject().put("content",JSONArray().put(JSONObject().put("type","output_text")
                        .put("text",OpenAiPhotography.json.encodeToString(advice)))))).toString().toByteArray()
                socket.getOutputStream().apply { write("HTTP/1.1 ${if(round==1) "503 Service Unavailable" else "200 OK"}\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray());write(response);flush() }
                JSONObject(body.toString(Charsets.UTF_8))
            } }
        }
        try {
            store.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1","fixture-only","fixture")))
            intentStore.save("")
            ActivityScenario.launch(CameraActivity::class.java).use { s ->
                await { var ready=false;s.onActivity { ready=it.findViewById<ImageButton>(R.id.shutter).isEnabled &&
                    it.findViewById<PreviewView>(R.id.preview).previewStreamState.value==PreviewView.StreamState.STREAMING };ready }
                onView(withId(R.id.ai_toggle)).perform(longClick())
                onView(withId(R.id.assistant_input)).perform(replaceText("自然逆光人像"))
                onView(withId(R.id.assistant_send)).perform(click())
                await { runCatching { onView(withId(R.id.assistant_status)).check(matches(withText(R.string.ai_service_error))) }.isSuccess }
                onView(withId(R.id.assistant_input)).check(matches(withText("自然逆光人像")))
                onView(withId(R.id.assistant_send)).perform(click())
                await { runCatching { onView(withText("测试建议第2轮")).check(matches(isDisplayed())) }.isSuccess }
                SystemClock.sleep(2300);assertEquals(2,count.get())
                onView(withId(R.id.assistant_more)).check(matches(not(isSelected())))
                onView(withId(R.id.assistant_input)).perform(replaceText("人物再亮一点"))
                onView(withId(R.id.assistant_send)).perform(click())
                await { runCatching { onView(withId(R.id.assistant_status)).check(matches(withText(app.getString(R.string.parameter_unchanged) + " · 测试建议第3轮"))) }.isSuccess }
                onView(withId(R.id.assistant_input)).check(matches(withText("")))
                onView(withId(R.id.assistant_send)).perform(click())
                await { runCatching { onView(withText("测试建议第4轮")).check(matches(isDisplayed())) }.isSuccess }
                onView(withId(R.id.assistant_close)).perform(click())
                s.onActivity { assertNull(it.findViewById<View>(R.id.assistant_input));assertNull(it.findViewById<View>(R.id.apply_advice)) }
                val received=requests.get(15,TimeUnit.SECONDS)
                assertTrue(received[0].toString().contains("input_image"));assertTrue(received[1].toString().contains("input_image"))
                assertTrue(received[2].toString().contains("自然逆光人像"));assertTrue(received[2].toString().contains("测试建议第2轮"))
                fun intent(body: JSONObject): JSONObject {
                    val text=body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text")
                    return JSONObject(text.substringAfter("当前拍摄条件：")).getJSONObject("intent")
                }
                assertEquals("自然逆光人像",intent(received[1]).getString("request"))
                assertEquals(0,intent(received[1]).getJSONArray("history").length())
                assertEquals("人物再亮一点",intent(received[2]).getString("request"))
                assertEquals(app.getString(R.string.assistant_analyze_frame),intent(received[3]).getString("request"))
                assertTrue(received[3].toString().contains("input_image"));assertEquals(4,count.get())
            }
        } finally {
            server.close();pool.shutdownNow();store.saveProfiles(profiles);intentStore.save(priorIntent)
        }
    }
}
