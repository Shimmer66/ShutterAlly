package dev.aicamera.app

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.hamcrest.Matcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoEditorTest {
    @Test fun deletingCurrentPhotoRemovesPrivateOriginalAndPublishedMedia() {
        val instrumentation=InstrumentationRegistry.getInstrumentation();val app=instrumentation.targetContext
        val repository=PhotoRepository.get(app)
        fun await(condition: () -> Boolean) {
            val end=SystemClock.elapsedRealtime()+30000
            while(SystemClock.elapsedRealtime()<end) { if(condition()) return;SystemClock.sleep(50) }
            fail("Delete operation timed out")
        }
        await { !repository.busy }
        var ticket: PhotoRepository.Ticket?=null
        val prepared=CountDownLatch(1)
        instrumentation.runOnMainSync { assertTrue(repository.prepare(PhotoEdit()) {
            ticket=it.getOrThrow();prepared.countDown()
        }) }
        assertTrue(prepared.await(10,TimeUnit.SECONDS))
        val bitmap=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        ticket!!.file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,95,it) };bitmap.recycle()
        repository.captured(ticket!!);await { !repository.busy }
        val entry=checkNotNull(repository.entry(ticket!!.id));val original=entry.original
        ActivityScenario.launch<PhotoEditorActivity>(Intent(app,PhotoEditorActivity::class.java).putExtra("photoId",entry.id)).use {
            await { repository.entry(entry.id)!=null }
            onView(withId(R.id.photo_delete)).perform(click())
            onView(withText(R.string.photo_delete_question)).check(matches(isDisplayed()))
            onView(withId(android.R.id.button1)).perform(click())
            await { !repository.busy && repository.entry(entry.id)==null }
        }
        assertFalse(original.exists());assertNull(repository.entry(entry.id))
    }

    @Test fun cropRotateAndSaveCopyKeepOriginalAndPublishNewJpeg() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val repository=PhotoRepository.get(app)
        fun await(condition: () -> Boolean) {
            val end=SystemClock.elapsedRealtime()+30000
            while (SystemClock.elapsedRealtime()<end) { if (condition()) return; SystemClock.sleep(50) }
            fail("Photo operation timed out")
        }
        await { !repository.busy }
        var ticket: PhotoRepository.Ticket?=null
        val prepared=CountDownLatch(1)
        instrumentation.runOnMainSync { assertTrue(repository.prepare(PhotoEdit(color=PhotoColor(temperature=.3))) {
            ticket=it.getOrThrow(); prepared.countDown()
        }) }
        assertTrue(prepared.await(10,TimeUnit.SECONDS))
        val bitmap=Bitmap.createBitmap(80,60,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(100,130,160)) }
        ticket!!.file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,100,it) }; bitmap.recycle()
        repository.captured(ticket!!)
        await { !repository.busy }
        val originalEntry=checkNotNull(repository.entry(ticket!!.id))
        val originalBytes=originalEntry.original.readBytes()
        ActivityScenario.launch<PhotoEditorActivity>(Intent(app,PhotoEditorActivity::class.java).putExtra("photoId",originalEntry.id)).use { scenario ->
            await {
                var ready=false; scenario.onActivity { ready=it.findViewById<ImageView>(R.id.photo_image).drawable!=null }; ready
            }
            onView(withId(R.id.photo_rotate)).perform(click())
            onView(withId(R.id.photo_crop)).perform(click())
            onView(withId(R.id.crop_canvas)).perform(object : ViewAction {
                override fun getConstraints(): Matcher<View> = isDisplayed()
                override fun getDescription()="Drag bottom right crop corner to center"
                override fun perform(ui: UiController, view: View) {
                    val w=view.width.toFloat(); val h=view.height.toFloat()
                    val imageW=minOf(w,h*80/60); val imageH=imageW*60/80
                    val startX=(w+imageW)/2; val startY=(h+imageH)/2
                    val now=SystemClock.uptimeMillis()
                    fun send(action: Int,x: Float,y: Float,time: Long) { MotionEvent.obtain(now,time,action,x,y,0).let { view.dispatchTouchEvent(it); it.recycle() } }
                    send(MotionEvent.ACTION_DOWN,startX-1,startY-1,now)
                    send(MotionEvent.ACTION_MOVE,w/2,h/2,now+100)
                    send(MotionEvent.ACTION_UP,w/2,h/2,now+200)
                    ui.loopMainThreadUntilIdle()
                }
            })
            onView(withText(R.string.photo_apply)).perform(click())
            onView(withId(R.id.photo_save_copy)).perform(click())
            await { !repository.busy && repository.latest()?.id!=originalEntry.id }
            val edited=checkNotNull(repository.latest())
            assertArrayEquals(originalBytes,originalEntry.original.readBytes())
            assertArrayEquals(originalBytes,edited.original.readBytes())
            assertNotEquals(originalEntry.uri,edited.uri)
            assertEquals(1,edited.edit.quarterTurns)
            assertTrue(edited.edit.crop.right<.55 && edited.edit.crop.bottom<.55)
            val decoded=PhotoImagePipeline.decode(java.io.File(app.filesDir,"photos/${edited.id}/rendered.jpg"))
            try { assertTrue(decoded.width in 28..32); assertTrue(decoded.height in 38..42) } finally { decoded.recycle() }
        }
    }
}
