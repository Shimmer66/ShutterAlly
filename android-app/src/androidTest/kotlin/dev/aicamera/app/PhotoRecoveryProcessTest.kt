package dev.aicamera.app

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Only invoked by verify-android-recovery.py. Fixtures model abrupt exits between durable writes. */
@RunWith(AndroidJUnit4::class)
class PhotoRecoveryProcessTest {
    @Test fun processRestartPreservesOriginalsAndPublishesEachOutboxJobOnce() {
        val step=InstrumentationRegistry.getArguments().getString("recoveryStep")
        assumeTrue("Run with the external process-restart harness",step!=null)
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val manifest=File(app.filesDir,"recovery-fixtures.json")
        val resolver=app.contentResolver
        fun hash(bytes: ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        if (step=="stage") {
            // No production repository instance is created in this process before fixtures are durable.
            val fixtures=JSONArray()
            val source=File(app.cacheDir,"recovery-source.jpg")
            val bitmap=Bitmap.createBitmap(160,120,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(90,140,180)) }
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,95,it) }; bitmap.recycle()
            val bytes=source.readBytes()
            val cases = listOf("CAPTURE_COMPLETE","CAPTURE_WITH_FOOTER","ORIGINAL_READY","RENDERED","INSERTED_PENDING","PARTIAL_PENDING","VISIBLE_BEFORE_JOURNAL","PUBLISHED","TRUNCATED_CAPTURE","STALE_RENDER_TEMP",
                "NEUTRAL_CAPTURE_WITH_FOOTER","NEUTRAL_PARTIAL_PENDING","NEUTRAL_VISIBLE_BEFORE_JOURNAL","NEUTRAL_LEGACY_RENDERED","NEUTRAL_LEGACY_PUBLISHED")
            for ((index,caseName) in cases.withIndex()) {
                val neutral = caseName.startsWith("NEUTRAL_")
                val legacyCopy = caseName.startsWith("NEUTRAL_LEGACY_")
                val phase = caseName.removePrefix("NEUTRAL_").removePrefix("LEGACY_")
                val id=UUID.randomUUID().toString(); val dir=File(app.filesDir,"photos/$id").apply { mkdirs() }
                val edit=if (neutral) PhotoEdit() else PhotoEdit(color=PhotoColor(temperature=.2, highlights=-.1))
                val capture=File(dir,"capture.jpg")
                var journalPhase="PREPARED"
                var digest: String?=null; var uri: String?=null
                val original=if (phase=="CAPTURE_WITH_FOOTER") bytes+ByteArray(64) else bytes
                if (phase in listOf("CAPTURE_COMPLETE","CAPTURE_WITH_FOOTER","TRUNCATED_CAPTURE")) capture.writeBytes(if (phase=="TRUNCATED_CAPTURE") bytes.copyOf(bytes.size/2) else original)
                else {
                    File(dir,"original.jpg").writeBytes(bytes); journalPhase="ORIGINAL_READY"
                    if (phase=="STALE_RENDER_TEMP") File(dir,"rendering.jpg").writeBytes(byteArrayOf(1,2,3))
                    if (phase in listOf("RENDERED","INSERTED_PENDING","PARTIAL_PENDING","VISIBLE_BEFORE_JOURNAL","PUBLISHED")) {
                        val rendered = if (neutral && !legacyCopy) File(dir,"original.jpg") else
                            File(dir,"rendered.jpg").also { PhotoImagePipeline.write(source,it,edit) }
                        if (!neutral || legacyCopy) digest=hash(rendered.readBytes())
                        journalPhase="RENDERED"
                        if (phase!="RENDERED") {
                            val row=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,ContentValues().apply {
                                put(MediaStore.Images.Media.DISPLAY_NAME,"AICamera_$id.jpg")
                                put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg")
                                put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/AICamera/")
                                put(MediaStore.Images.Media.IS_PENDING,1)
                            })!!
                            if (phase!="INSERTED_PENDING") {
                                uri=row.toString(); journalPhase="PUBLISHING"
                                resolver.openOutputStream(row,"w")!!.use { it.write(if (phase=="PARTIAL_PENDING") byteArrayOf(0xff.toByte(),0xd8.toByte()) else rendered.readBytes()) }
                                if (phase!="PARTIAL_PENDING") resolver.update(row,ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING,0) },null,null)
                                if (phase=="PUBLISHED") journalPhase="PUBLISHED"
                            }
                        }
                    }
                }
                val journal=JSONObject().put("id",id).put("createdMs",System.currentTimeMillis()+index).put("phase",journalPhase)
                    .put("edit",OpenAiPhotography.json.encodeToString(PhotoEdit.serializer(),edit)).put("uri",uri).put("digest",digest)
                FileOutputStream(File(dir,"journal.json")).use { it.write(journal.toString().toByteArray()); it.fd.sync() }
                fixtures.put(JSONObject().put("id",id).put("case",caseName).put("originalSha256",hash(original)))
            }
            FileOutputStream(manifest).use { it.write(fixtures.toString().toByteArray()); it.fd.sync() }
            source.delete()
        } else {
            val repository=PhotoRepository.get(app)
            val deadline=SystemClock.elapsedRealtime()+60000
            while (repository.busy && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(50)
            assertFalse("Recovery worker did not finish",repository.busy)
            val fixtures=JSONArray(manifest.readText())
            val results=JSONArray()
            for (i in 0 until fixtures.length()) {
                val fixture=fixtures.getJSONObject(i); val id=fixture.getString("id")
                val dir=File(app.filesDir,"photos/$id")
                val journal=JSONObject(File(dir,"journal.json").readText())
                val truncated=fixture.getString("case")=="TRUNCATED_CAPTURE"
                assertEquals(if (truncated) "CAPTURE_FAILED" else "PUBLISHED",journal.getString("phase"))
                var count=0
                resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,arrayOf(MediaStore.Images.Media._ID,MediaStore.Images.Media.IS_PENDING),
                    "${MediaStore.Images.Media.DISPLAY_NAME}=?",arrayOf("AICamera_$id.jpg"),null)!!.use { cursor ->
                    count=cursor.count
                    if (!truncated) {
                        assertTrue(cursor.moveToFirst()); assertEquals(0,cursor.getInt(1))
                        val uri=android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,cursor.getLong(0))
                        val actual=resolver.openInputStream(uri)!!.use { hash(it.readBytes()) }
                        assertEquals(journal.getString("digest"),actual)
                        val caseName = fixture.getString("case")
                        if (caseName.startsWith("NEUTRAL_")) {
                            assertEquals(fixture.getString("originalSha256"), actual)
                            if (!caseName.startsWith("NEUTRAL_LEGACY_")) assertFalse(File(dir,"rendered.jpg").exists())
                        }
                    }
                }
                assertEquals(fixture.getString("case"),if (truncated) 0 else 1,count)
                if (!truncated) assertEquals(fixture.getString("originalSha256"),hash(File(dir,"original.jpg").readBytes()))
                results.put(JSONObject().put("case",fixture.getString("case")).put("phase",journal.getString("phase")).put("publishedRows",count))
            }
            File(app.filesDir,"recovery-result.json").writeText(JSONObject().put("cases",results).put("verified",true).toString(2))
        }
    }
}
