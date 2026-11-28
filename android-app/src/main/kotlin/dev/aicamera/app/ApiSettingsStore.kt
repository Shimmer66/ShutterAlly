package dev.aicamera.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dev.aicamera.core.UserPhotoApi
import dev.aicamera.core.PhotoModelProfiles
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

/** The user owns this credential. No server copy, backup, plaintext preference, or logging. */
internal class PrivateJsonStore(context: Context,name: String,private val alias: String) {
    private val preferences=context.getSharedPreferences(name,Context.MODE_PRIVATE)
    private fun secret(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun read(): JSONObject? {
        val encoded = preferences.getString("ciphertext", null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = Base64.decode(preferences.getString("iv", null), Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, iv))
            JSONObject(String(cipher.doFinal(Base64.decode(encoded, Base64.NO_WRAP)),Charsets.UTF_8))
        }.getOrNull()
    }
    fun save(value: JSONObject) {
        val plain=value.toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, secret()) }
        val data = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString("ciphertext", Base64.encodeToString(data, Base64.NO_WRAP))
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP)).commit())
    }
    fun clear() { check(preferences.edit().clear().commit()) }
}

data class ConfiguredModelProfile(val id: String, val name: String,
    val analysis: UserPhotoApi? = null, val imageModel: String? = null,
    val separateImageApi: UserPhotoApi? = null,
    val analysisEnabled: Boolean = true, val imageEnabled: Boolean = true)

data class ModelProfileState(val profiles: List<ConfiguredModelProfile>, val activeId: String?)

class ApiSettingsStore(context: Context) {
    private val store=PrivateJsonStore(context,"private_api","aicamera.user-api.v1")
    fun read(): UserPhotoApi?=readProfiles().analysis
    fun readModelState(): ModelProfileState {
        val value=store.read() ?: return ModelProfileState(emptyList(),null)
        return runCatching {
            fun parse(api: JSONObject)=UserPhotoApi(api.getString("url"),api.getString("key"),api.getString("model"))
            if (!value.has("schemaVersion")) {
                ModelProfileState(listOf(ConfiguredModelProfile("default", "默认配置", analysis=parse(value))), "default")
            } else if (value.getInt("schemaVersion")==2) {
                val profile=ConfiguredModelProfile("default", "默认配置",
                    value.optJSONObject("analysis")?.let(::parse),value.optString("imageModel").takeIf { it.isNotBlank() },
                    value.optJSONObject("separateImageApi")?.let(::parse))
                ModelProfileState(listOf(profile), "default")
            } else {
                require(value.getInt("schemaVersion")==3)
                val list=mutableListOf<ConfiguredModelProfile>();val array=value.optJSONArray("profiles") ?: JSONArray()
                for(index in 0 until array.length()) {
                    val item=array.getJSONObject(index)
                    list+=ConfiguredModelProfile(item.getString("id"),item.optString("name").ifBlank { "配置 ${index+1}" },
                        item.optJSONObject("analysis")?.let(::parse),item.optString("imageModel").takeIf { it.isNotBlank() },
                        item.optJSONObject("separateImageApi")?.let(::parse),item.optBoolean("analysisEnabled",true),item.optBoolean("imageEnabled",true))
                }
                ModelProfileState(list,value.optString("activeId").takeIf { it.isNotBlank() })
            }
        }.getOrDefault(ModelProfileState(emptyList(),null))
    }
    fun readProfiles(): PhotoModelProfiles {
        val state=readModelState();val active=state.profiles.firstOrNull { it.id==state.activeId } ?: state.profiles.firstOrNull()
        return PhotoModelProfiles(active?.analysis?.takeIf { active.analysisEnabled },active?.imageModel?.takeIf { active.imageEnabled },
            active?.separateImageApi?.takeIf { active.imageEnabled })
    }
    fun save(value: UserPhotoApi) {
        val previous=readProfiles()
        saveProfiles(PhotoModelProfiles(value,previous.imageModel,previous.separateImageApi))
    }
    fun saveProfiles(profiles: PhotoModelProfiles) {
        fun encode(api: UserPhotoApi)=JSONObject().put("url",api.baseUrl).put("key",api.key).put("model",api.model)
        val current=readModelState();val id=current.activeId ?: "default"
        val old=current.profiles.firstOrNull { it.id==id }
        val next=ConfiguredModelProfile(id,old?.name ?: "默认配置",profiles.analysis,profiles.imageModel,profiles.separateImageApi,
            profiles.analysis!=null,profiles.imageApi!=null)
        saveModelState(ModelProfileState((current.profiles.filterNot { it.id==id }+next),id))
    }
    fun saveModelState(state: ModelProfileState) {
        fun encode(api: UserPhotoApi)=JSONObject().put("url",api.baseUrl).put("key",api.key).put("model",api.model)
        store.save(JSONObject().put("schemaVersion",3).put("activeId",state.activeId).put("profiles",JSONArray().apply {
            state.profiles.forEach { profile -> put(JSONObject().put("id",profile.id).put("name",profile.name)
                .put("analysisEnabled",profile.analysisEnabled).put("imageEnabled",profile.imageEnabled).apply {
                    profile.analysis?.let { put("analysis",encode(it)) };profile.imageModel?.let { put("imageModel",it) }
                    profile.separateImageApi?.let { put("separateImageApi",encode(it)) }
                }) }
        }))
    }
    fun selectProfile(id: String) { val state=readModelState();if(state.profiles.any { it.id==id }) saveModelState(state.copy(activeId=id)) }
    fun newProfile(name: String="新配置"): ConfiguredModelProfile = ConfiguredModelProfile(UUID.randomUUID().toString(),name)
    fun clear()=store.clear()
}

class PhotographyIntentStore(context: Context) {
    private val store=PrivateJsonStore(context,"photo_intent","aicamera.photo-intent.v1")
    fun read(): String=store.read()?.optString("request")?.takeIf { it.length<=500 } ?: ""
    fun save(value: String) {
        dev.aicamera.core.PhotoIntent(request=value)
        if (value.isEmpty()) store.clear() else store.save(JSONObject().put("request",value))
    }
}
