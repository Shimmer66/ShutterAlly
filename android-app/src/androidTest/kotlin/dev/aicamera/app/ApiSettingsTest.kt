package dev.aicamera.app

import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.UserPhotoApi
import dev.aicamera.core.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ApiSettingsTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val store get() = ApiSettingsStore(app)
    private fun isolated(block: () -> Unit) {
        val before = store.readProfiles()
        try { store.clear(); block() }
        finally { if (before.analysis==null && before.imageApi==null) store.clear() else store.saveProfiles(before) }
    }

    @Test fun strictPhotoContractIsPackagedAndReadableOnAndroid() {
        val request = PhotoAnalysisInput(PhotoContext("test"), 1, "frame", 100, 16, 16,
            PhotoCapabilities(1.0, 4.0, -3, 3, 1.0, true, "back"), PhotoCameraState(), PhotoIntent())
        val api = UserPhotoApi("https://configured-by-user.example/v1", "test-placeholder", "chosen")
        val body = OpenAiPhotography.request(api, request, "cGhvdG8=")
        assertTrue(body.contains("json_schema")); assertTrue(body.contains("additionalProperties"))
        assertFalse(body.contains(api.key))
    }

    @Test fun newInstallRequiresUserSuppliedAddressKeyAndModel() = isolated {
        ActivityScenario.launch(ApiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertEquals("", it.findViewById<EditText>(R.id.api_url).text.toString())
                assertEquals("", it.findViewById<EditText>(R.id.api_key).text.toString())
                assertEquals("", it.findViewById<EditText>(R.id.api_model).text.toString())
                assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                it.findViewById<Button>(R.id.api_save).performClick()
            }
            assertNull(store.read())
        }
    }

    @Test fun userSettingsRoundTripEncryptedAndBlankKeyPreservesSavedValue() = isolated {
        val credential = "instrumentation-placeholder-not-a-provider-key"
        val endpoint = "https://configured-by-user.example/v1"
        ActivityScenario.launch(ApiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity {
                it.findViewById<EditText>(R.id.api_url).setText(endpoint)
                it.findViewById<EditText>(R.id.api_key).setText(credential)
                it.findViewById<EditText>(R.id.api_model).setText("user-selected-model")
                it.findViewById<Button>(R.id.api_save).performClick()
            }
        }
        val saved = checkNotNull(store.read())
        assertEquals(endpoint, saved.baseUrl); assertEquals(credential, saved.key)
        val disk = app.getSharedPreferences("private_api", 0).all.toString()
        assertFalse(disk.contains(credential)); assertFalse(disk.contains(endpoint)); assertFalse(disk.contains(saved.model))
        ActivityScenario.launch(ApiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity {
                assertEquals("", it.findViewById<EditText>(R.id.api_key).text.toString())
                it.findViewById<EditText>(R.id.api_model).setText("replacement-model")
                it.findViewById<Button>(R.id.api_save).performClick()
            }
        }
        assertEquals(credential, store.read()!!.key)
        assertEquals("replacement-model", store.read()!!.model)
    }

    @Test fun clearConfigurationRemovesCredential() = isolated {
        store.save(UserPhotoApi("https://configured-by-user.example/v1", "test-placeholder", "chosen"))
        ActivityScenario.launch(ApiSettingsActivity::class.java).use { scenario ->
            scenario.onActivity { it.findViewById<Button>(R.id.api_clear).performClick() }
        }
        assertNull(store.read())
        assertTrue(app.getSharedPreferences("private_api", 0).all.isEmpty())
    }
    @Test fun legacyCiphertextMigratesWithoutLosingKeyAndProfilesStayEncrypted() = isolated {
        val legacy=PrivateJsonStore(app,"private_api","aicamera.user-api.v1")
        legacy.save(org.json.JSONObject().put("url","http://legacy.example:8000/v1").put("key","legacy-placeholder").put("model","legacy-vision"))
        assertEquals("legacy-placeholder",store.read()!!.key)
        store.saveProfiles(PhotoModelProfiles(store.read(),imageModel="image-role"))
        store.save(UserPhotoApi("http://new.example:9000/v1","new-placeholder","new-vision"))
        assertEquals("new-placeholder",store.readProfiles().imageApi!!.key)
        assertEquals("image-role",store.readProfiles().imageApi!!.model)
        val disk=app.getSharedPreferences("private_api",0).all.toString()
        for (value in listOf("legacy-placeholder","new-placeholder","image-role","new.example")) assertFalse(disk.contains(value))
    }
    @Test fun settingsCanSaveASeparateImageConnection() = isolated {
        store.save(UserPhotoApi("http://analysis.example:8000/v1","analysis-placeholder","vision"))
        ActivityScenario.launch(ApiSettingsActivity::class.java).use { s ->
            s.onActivity {
                it.findViewById<android.widget.Switch>(R.id.image_enabled).isChecked=true
                it.findViewById<android.widget.Switch>(R.id.image_share).isChecked=false
                it.findViewById<EditText>(R.id.image_model).setText("image-user")
                it.findViewById<EditText>(R.id.image_url).setText("http://images.example:9000/v1")
                it.findViewById<EditText>(R.id.image_key).setText("image-placeholder")
                it.findViewById<Button>(R.id.api_save).performClick()
            }
        }
        val profile=store.readProfiles()
        assertEquals("analysis-placeholder",profile.analysis!!.key)
        assertEquals("image-placeholder",profile.imageApi!!.key)
        assertEquals("http://images.example:9000/v1",profile.imageApi!!.baseUrl)
    }
}
