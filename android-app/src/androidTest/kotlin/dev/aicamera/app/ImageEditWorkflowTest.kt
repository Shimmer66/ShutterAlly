package dev.aicamera.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.util.Base64
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** All responses here are explicit colored-image HTTP fixtures, not model-quality evidence. */
@RunWith(AndroidJUnit4::class)
class ImageEditWorkflowTest {
    private val i get()=InstrumentationRegistry.getInstrumentation()
    private val app get()=i.targetContext
    private fun main(action: () -> Unit)=i.runOnMainSync(action)
    private fun await(condition: () -> Boolean) {
        val until=SystemClock.elapsedRealtime()+40000
        while(SystemClock.elapsedRealtime()<until) { if(condition()) return;SystemClock.sleep(100) }
        fail("Image edit workflow timed out")
    }
    private fun jpeg(color: Int): ByteArray {
        val image=Bitmap.createBitmap(64,48,Bitmap.Config.ARGB_8888);image.eraseColor(color)
        return try { java.io.ByteArrayOutputStream().use { image.compress(Bitmap.CompressFormat.JPEG,95,it);it.toByteArray() } } finally { image.recycle() }
    }
    private fun hash(file: File)=java.security.MessageDigest.getInstance("SHA-256").digest(file.readBytes()).toList()
    private fun source(): PhotoRepository.Entry {
        val repo=PhotoRepository.get(app);await { !repo.busy }
        val arrived=CountDownLatch(1);var id=""
        main { assertTrue(repo.prepare(PhotoEdit()) { result ->
            val ticket=result.getOrThrow();id=ticket.id;ticket.file.writeBytes(jpeg(Color.RED));repo.captured(ticket);arrived.countDown()
        }) }
        assertTrue(arrived.await(20,TimeUnit.SECONDS));await { !repo.busy && repo.entry(id)?.uri!=null }
        return repo.entry(id)!!
    }
    private fun colorIs(expected: Int,id: Int=R.id.image_edit_preview): Boolean = runCatching {
        onView(withId(id)).check { view,_ ->
            val bitmap=((view as ImageView).drawable as BitmapDrawable).bitmap
            val pixel=bitmap.getPixel(bitmap.width/2,bitmap.height/2)
            for(shift in listOf(0,8,16)) assertTrue(kotlin.math.abs((pixel shr shift and 255)-(expected shr shift and 255))<15)
        }
    }.isSuccess
    private data class Request(val bytes: ByteArray) {
        fun field(name: String)=Regex("name=\"$name\"\\r\\n\\r\\n(.*?)\\r\\n--",RegexOption.DOT_MATCHES_ALL)
            .find(bytes.toString(Charsets.UTF_8))?.groupValues?.get(1)
        fun image(): ByteArray {
            val header="Content-Type: image/jpeg\r\n\r\n".toByteArray()
            fun find(needle: ByteArray,from: Int)= (from..bytes.size-needle.size).first { index -> needle.indices.all { bytes[index+it]==needle[it] } }
            val start=find(header,0)+header.size
            val end=find("\r\n--PhotoEdit".toByteArray(),start)
            return bytes.copyOfRange(start,end)
        }
    }
    private class Fixture(private val colors: List<Int>,private val response: (Int)->ByteArray) : AutoCloseable {
        val server=ServerSocket(0,3,java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout=30000 }
        val count=AtomicInteger();val gate=CountDownLatch(1);val entered=CountDownLatch(1)
        @Volatile var block=false
        private val pool=Executors.newSingleThreadExecutor()
        val requests=pool.submit<List<Request>> {
            colors.mapIndexed { round,_ -> server.accept().use { socket ->
                socket.soTimeout=15000
                val input=socket.getInputStream().buffered()
                fun line(): String {
                    val out=java.io.ByteArrayOutputStream()
                    while(true) { val b=input.read();check(b>=0);if(b==10) break;check(out.size()<8192);out.write(b) }
                    return out.toString("UTF-8").trimEnd('\r')
                }
                check(line()=="POST /v1/images/edits HTTP/1.1")
                val headers=mutableMapOf<String,String>()
                while(true) { val value=line();if(value.isEmpty()) break;headers[value.substringBefore(':').lowercase()]=value.substringAfter(':').trim() }
                check(headers["authorization"]=="Bearer edit-fixture-key")
                val data=java.io.ByteArrayOutputStream()
                fun take(size: Int) { check(size>=0 && data.size()+size<12*1024*1024);repeat(size) { val b=input.read();check(b>=0);data.write(b) } }
                if(headers["transfer-encoding"]=="chunked") while(true) {
                    val n=line().substringBefore(';').toInt(16)
                    if(n==0) { line();break };take(n);check(line().isEmpty())
                } else take(headers.getValue("content-length").toInt())
                count.incrementAndGet();entered.countDown()
                if(block) check(gate.await(20,TimeUnit.SECONDS))
                val result=response(round)
                runCatching { socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${result.size}\r\nConnection: close\r\n\r\n".toByteArray());write(result);flush()
                } }
                Request(data.toByteArray())
            } }
        }
        val api get()=UserPhotoApi("http://127.0.0.1:${server.localPort}/v1","edit-fixture-key","image-fixture")
        override fun close() { gate.countDown();server.close();pool.shutdownNow() }
    }
    private fun response(color: Int)=JSONObject().put("data",JSONArray().put(JSONObject()
        .put("b64_json",Base64.encodeToString(jpeg(color),Base64.NO_WRAP)))).toString().toByteArray()

    @Test fun bokehStrengthOnlySendsAfterSubmitAndLeavesOriginalUntouched() {
        val repo = PhotoRepository.get(app)
        val original = source()
        val digest = hash(original.original)
        val size = repo.entries().size
        val store = ApiSettingsStore(app)
        val previous = store.readProfiles()
        Fixture(listOf(Color.BLUE)) { response(Color.BLUE) }.use { fixture ->
            try {
                store.saveProfiles(PhotoModelProfiles(separateImageApi = fixture.api))
                val intent = Intent(app, PhotoEditorActivity::class.java).putExtra("photoId", original.id)
                ActivityScenario.launch<PhotoEditorActivity>(intent).use {
                    await { runCatching { onView(withId(R.id.photo_ai_edit)).check(matches(isEnabled())) }.isSuccess }
                    onView(withId(R.id.photo_ai_edit)).perform(click())
                    await { colorIs(Color.RED) }
                    onView(withId(R.id.image_edit_bokeh)).perform(click())
                    onView(withText(R.string.bokeh_natural)).perform(click())
                    assertEquals(0, fixture.count.get())
                    onView(withId(R.id.image_edit_send)).perform(click())
                    await { colorIs(Color.BLUE) }
                    val prompt = fixture.requests.get(10, TimeUnit.SECONDS).single().field("prompt")!!
                    assertTrue(prompt.contains("“自然”强度"))
                    assertEquals(size, repo.entries().size)
                    onView(withId(R.id.image_edit_undo)).perform(click())
                    await { colorIs(Color.RED) }
                    assertEquals(digest, hash(original.original))
                    androidx.test.espresso.Espresso.pressBack()
                }
            } finally { store.saveProfiles(previous) }
        }
    }

    @Test fun selectedPhotoIsEditedInRoundsAndOnlyPublishedAfterExplicitSave() {
        val repo=PhotoRepository.get(app);val original=source();source();val digest=hash(original.original)
        val store=ApiSettingsStore(app);val before=store.readProfiles()
        Fixture(listOf(Color.BLUE,Color.GREEN)) { round -> response(if(round==0) Color.BLUE else Color.GREEN) }.use { fixture ->
            try {
                store.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://analysis.invalid/v1","analysis-key","vision"),separateImageApi=fixture.api))
                val size=repo.entries().size
                ActivityScenario.launch<PhotoEditorActivity>(Intent(app,PhotoEditorActivity::class.java).putExtra("photoId",original.id)).use {
                    await { runCatching { onView(withId(R.id.photo_ai_edit)).check(matches(isEnabled())) }.isSuccess }
                    onView(withId(R.id.photo_ai_edit)).perform(click())
                    await { colorIs(Color.RED) };assertEquals(0,fixture.count.get())
                    onView(withId(R.id.image_edit_prompt)).perform(replaceText("背景改成蓝色"))
                    onView(withId(R.id.image_edit_send)).perform(click());await { colorIs(Color.BLUE) }
                    assertEquals(size,repo.entries().size);assertEquals(digest,hash(original.original))
                    onView(withText(R.string.close)).perform(click())
                    onView(withText(R.string.image_edit_keep_working)).perform(click())
                    assertTrue(colorIs(Color.BLUE));assertEquals(size,repo.entries().size)
                    onView(withId(R.id.image_edit_prompt)).perform(replaceText("再改成绿色"))
                    onView(withId(R.id.image_edit_send)).perform(click());await { colorIs(Color.GREEN) }
                    onView(withId(R.id.image_edit_undo)).perform(click());await { colorIs(Color.BLUE) }
                    main {
                        androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry.getInstance()
                            .getActivitiesInStage(androidx.test.runner.lifecycle.Stage.RESUMED)
                            .filterIsInstance<AiPhotoEditActivity>().single().recreate()
                    }
                    await { colorIs(Color.BLUE) }
                    assertEquals(2,fixture.count.get())
                    onView(withId(R.id.image_edit_save)).perform(click())
                    await { !repo.busy && repo.entries().size==size+1 }
                    val saved=repo.entries().first { entry -> entry.kind=="AI_EDIT" && entry.parentId==original.id }
                    assertNotNull(saved.uri);assertEquals(digest,hash(original.original))
                    val result=PhotoImagePipeline.decode(saved.original,64)
                    try { assertTrue(Color.blue(result.getPixel(20,20))>240) } finally { result.recycle() }
                    await { colorIs(Color.BLUE,R.id.photo_image) }
                    onView(withId(R.id.photo_compare)).perform(object: androidx.test.espresso.ViewAction {
                        override fun getConstraints()=isDisplayed()
                        override fun getDescription()="Hold compare and verify the protected capture original"
                        override fun perform(controller: androidx.test.espresso.UiController,view: android.view.View) {
                            val now=SystemClock.uptimeMillis()
                            val down=android.view.MotionEvent.obtain(now,now,android.view.MotionEvent.ACTION_DOWN,10f,10f,0)
                            val up=android.view.MotionEvent.obtain(now,now+100,android.view.MotionEvent.ACTION_UP,10f,10f,0)
                            try {
                                view.dispatchTouchEvent(down)
                                val bit=((view.rootView.findViewById<ImageView>(R.id.photo_image).drawable) as BitmapDrawable).bitmap
                                assertTrue(Color.red(bit.getPixel(20,20))>240)
                            } finally { view.dispatchTouchEvent(up);down.recycle();up.recycle() }
                        }
                    })
                    val rows=fixture.requests.get(15,TimeUnit.SECONDS)
                    assertEquals("image-fixture",rows[0].field("model"));assertTrue(rows[1].field("prompt")!!.contains("再改成绿色"))
                    val second=android.graphics.BitmapFactory.decodeByteArray(rows[1].image(),0,rows[1].image().size)
                    try { assertTrue(Color.blue(second.getPixel(20,20))>240) } finally { second.recycle() }
                    val repeated=File(app.cacheDir,"${saved.id}.jpg").apply { writeBytes(saved.original.readBytes()) }
                    val done=CountDownLatch(1)
                    main { assertTrue(repo.createAiCopy(original.id,repeated) { entry -> assertEquals(saved.id,entry?.id);done.countDown() }) }
                    assertTrue(done.await(20,TimeUnit.SECONDS));assertEquals(size+1,repo.entries().size);repeated.delete()
                }
            } finally { store.saveProfiles(before) }
        }
    }
    @Test fun canceledEditCannotDisplayOrPublishTheLateImage() {
        val repo=PhotoRepository.get(app);val original=source();val size=repo.entries().size
        val store=ApiSettingsStore(app);val before=store.readProfiles()
        Fixture(listOf(Color.BLUE)) { response(Color.BLUE) }.use { fixture ->
            fixture.block=true
            try {
                store.saveProfiles(PhotoModelProfiles(separateImageApi=fixture.api))
                ActivityScenario.launch<AiPhotoEditActivity>(Intent(app,AiPhotoEditActivity::class.java).putExtra("photoId",original.id)).use {
                    await { colorIs(Color.RED) }
                    onView(withId(R.id.image_edit_prompt)).perform(replaceText("去掉杂物"));onView(withId(R.id.image_edit_send)).perform(click())
                    assertTrue(fixture.entered.await(15,TimeUnit.SECONDS))
                    onView(withId(R.id.image_edit_cancel)).perform(click());fixture.gate.countDown()
                    fixture.requests.get(15,TimeUnit.SECONDS);SystemClock.sleep(500)
                    assertTrue(colorIs(Color.RED));assertEquals(size,repo.entries().size)
                    onView(withId(R.id.image_edit_save)).check(matches(org.hamcrest.Matchers.not(isEnabled())))
                }
            } finally { store.saveProfiles(before) }
        }
    }
    @Test fun nonImageModelResponseIsRejectedWithoutCreatingAResultFile() {
        Fixture(listOf(0)) { "{\"data\":[{\"b64_json\":\"YWJj\"}]}".toByteArray() }.use { fixture ->
            val input=File(app.cacheDir,"${UUID.randomUUID()}.jpg").apply { writeBytes(jpeg(Color.RED)) }
            val output=File(app.cacheDir,"${UUID.randomUUID()}.jpg")
            try {
                val failure=assertThrows(CloudPhotoFailure::class.java) { CloudImageEditClient().edit(fixture.api,input,"自然增强",output) }
                assertEquals(R.string.image_edit_invalid,failure.label);assertFalse(output.exists())
            } finally { input.delete();output.delete() }
        }
    }
}
