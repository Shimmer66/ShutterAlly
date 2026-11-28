package dev.aicamera.app

import android.Manifest
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotographyIntentTest {
    @Test fun customIntentPersistsEncryptedAndCanBeClearedThroughTheCamera() {
        val i=InstrumentationRegistry.getInstrumentation();val app=i.targetContext
        i.uiAutomation.grantRuntimePermission(app.packageName,Manifest.permission.CAMERA)
        val store=PhotographyIntentStore(app);val before=store.read()
        val request="逆光人像，人物亮一点，保留背景细节"
        try {
            store.save("")
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                openAssistantPreferences()
                onView(withId(R.id.photography_intent)).perform(click())
                onView(withId(R.id.intent_text)).perform(replaceText(request))
                onView(withId(R.id.intent_apply)).perform(click())
                assertEquals(request,store.read())
                assertFalse(app.getSharedPreferences("photo_intent",0).all.toString().contains(request))
                scenario.recreate()
                openAssistantPreferences()
                onView(withId(R.id.photography_intent)).perform(click())
                onView(withId(R.id.intent_text)).check { view,_ -> assertEquals(request,(view as EditText).text.toString()) }
                onView(withId(R.id.intent_clear)).perform(click())
                assertEquals("",store.read())
            }
        } finally { store.save(before) }
    }
}
