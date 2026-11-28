package dev.aicamera.app

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** At most five completed private versions. No prompt or credential is persisted. */
internal class ImageEditDraft(context: Context,val sourceId: String,sessionId: String?=null) {
    val id=sessionId?.takeIf { runCatching { UUID.fromString(it).toString()==it }.getOrDefault(false) } ?: UUID.randomUUID().toString()
    val directory=File(context.cacheDir,"image-edits/$id").apply { mkdirs() }
    private val manifest=AtomicFile(File(directory,"versions.json"))
    private val versions=mutableListOf<String>()
    init {
        runCatching {
            val value=manifest.openRead().bufferedReader().use { JSONObject(it.readText()) }
            require(value.getString("sourceId")==sourceId)
            val list=value.getJSONArray("versions");require(list.length()<=5)
            for(i in 0 until list.length()) {
                val name=list.getString(i);require(name.matches(Regex("[0-9a-f-]{36}\\.jpg")))
                require(File(directory,name).isFile);versions+=name
            }
        }.onFailure { versions.clear() }
    }
    val current: File? get()=versions.lastOrNull()?.let { File(directory,it) }
    val canUndo get()=versions.isNotEmpty()
    fun temporary(suffix: String)=File(directory,"${UUID.randomUUID()}.$suffix")
    fun accept(result: File) {
        require(result.parentFile==directory)
        val next=(versions+result.name).takeLast(5)
        persist(next)
        versions.filterNot { it in next }.forEach { File(directory,it).delete() }
        versions.clear();versions.addAll(next)
    }
    fun undo() {
        if(versions.isEmpty()) return
        val removed=versions.last();val next=versions.dropLast(1)
        persist(next);versions.removeAt(versions.lastIndex);File(directory,removed).delete()
    }
    private fun persist(next: List<String>) {
        val stream=manifest.startWrite()
        try {
            stream.write(JSONObject().put("sourceId",sourceId).put("versions",JSONArray(next)).toString().toByteArray())
            manifest.finishWrite(stream)
        } catch(error: Exception) { manifest.failWrite(stream);throw error }
    }
}
