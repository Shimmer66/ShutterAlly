package dev.aicamera.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.ColorSpace
import android.graphics.Canvas
import android.graphics.Color
import android.util.Base64
import dev.aicamera.core.UserPhotoApi
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A user-triggered image edit, independent from the short viewfinder-analysis timeout. */
internal class CloudImageEditClient(private val timeoutMs: Long=180_000) {
    @Volatile private var connection: HttpURLConnection?=null
    @Volatile private var canceled=false
    fun cancel() { canceled=true;connection?.disconnect() }
    private fun checkActive() { if(canceled || Thread.currentThread().isInterrupted) throw CancellationException() }

    fun edit(api: UserPhotoApi,input: File,prompt: String,output: File) {
        require(prompt.isNotBlank() && prompt.length<=2000)
        require(input.length() in 1..8L*1024*1024)
        checkActive()
        val boundary="PhotoEdit${UUID.randomUUID()}"
        val request=URL("${api.baseUrl}/images/edits").openConnection() as HttpURLConnection
        connection=request
        val deadline=deadlines.schedule({ request.disconnect() },timeoutMs,TimeUnit.MILLISECONDS)
        var complete=false
        try {
            checkActive()
            request.connectTimeout=10_000;request.readTimeout=timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            request.requestMethod="POST";request.doOutput=true;request.instanceFollowRedirects=false
            val prefix=buildString {
                fun field(name: String,value: String) { append("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n") }
                field("model",api.model);field("prompt",prompt);field("n","1");field("output_format","jpeg")
                append("--$boundary\r\nContent-Disposition: form-data; name=\"image\"; filename=\"photo.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            val suffix="\r\n--$boundary--\r\n".toByteArray()
            request.setFixedLengthStreamingMode(prefix.size.toLong()+input.length()+suffix.size)
            request.setRequestProperty("Authorization","Bearer ${api.key}")
            request.setRequestProperty("Content-Type","multipart/form-data; boundary=$boundary")
            request.outputStream.use { stream ->
                stream.write(prefix)
                input.inputStream().use { source ->
                    val buffer=ByteArray(64*1024)
                    while(true) { checkActive();val n=source.read(buffer);if(n<0) break;stream.write(buffer,0,n) }
                }
                stream.write(suffix)
            }
            checkActive()
            when(request.responseCode) {
                in 200..299 -> Unit
                401,403 -> throw CloudPhotoFailure(R.string.ai_auth_error)
                429 -> throw CloudPhotoFailure(R.string.ai_rate_limit)
                400,404,422 -> throw CloudPhotoFailure(R.string.image_edit_config_error)
                else -> throw CloudPhotoFailure(R.string.ai_service_error)
            }
            val body=request.inputStream.use { source ->
                val buffer=java.io.ByteArrayOutputStream();val block=ByteArray(64*1024)
                while(true) { checkActive();val n=source.read(block);if(n<0) break
                    if(buffer.size()+n>24*1024*1024) throw CloudPhotoFailure(R.string.image_edit_invalid)
                    buffer.write(block,0,n)
                };buffer.toString("UTF-8")
            }
            val results=JSONObject(body).optJSONArray("data") ?: throw CloudPhotoFailure(R.string.image_edit_invalid)
            if(results.length()!=1) throw CloudPhotoFailure(R.string.image_edit_invalid)
            val encoded=results.getJSONObject(0).optString("b64_json")
            if(encoded.isBlank()) throw CloudPhotoFailure(R.string.image_edit_invalid)
            val bytes=Base64.decode(encoded,Base64.DEFAULT)
            if(bytes.size>16*1024*1024) throw CloudPhotoFailure(R.string.image_edit_invalid)
            val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true }
            BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
            if(bounds.outWidth<=0 || bounds.outHeight<=0 || bounds.outWidth.toLong()*bounds.outHeight>16_000_000)
                throw CloudPhotoFailure(R.string.image_edit_invalid)
            checkActive()
            val image=ImageDecoder.decodeBitmap(ImageDecoder.createSource(java.nio.ByteBuffer.wrap(bytes))) { decoder,_,_ ->
                decoder.allocator=ImageDecoder.ALLOCATOR_SOFTWARE;decoder.setOnPartialImageListener { false }
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            }
            try {
                if(image.hasAlpha()) {
                    val opaque=Bitmap.createBitmap(image.width,image.height,Bitmap.Config.ARGB_8888)
                    try { Canvas(opaque).apply { drawColor(Color.WHITE);drawBitmap(image,0f,0f,null) };writeJpeg(opaque,output) }
                    finally { opaque.recycle() }
                } else if(bounds.outMimeType=="image/jpeg" && androidx.exifinterface.media.ExifInterface(bytes.inputStream())
                    .getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,1)==1) {
                    FileOutputStream(output).use { it.write(bytes);it.fd.sync() }
                } else writeJpeg(image,output)
            } finally { image.recycle() }
            checkActive();complete=true
        } catch(failure: Exception) {
            checkActive()
            if(failure is CloudPhotoFailure) throw failure
            if(failure is java.io.IOException) throw CloudPhotoFailure(R.string.image_edit_network_error)
            throw CloudPhotoFailure(R.string.image_edit_invalid)
        } finally {
            deadline.cancel(false);request.disconnect();connection=null
            if(!complete) output.delete()
        }
    }
    private fun writeJpeg(bitmap: Bitmap,file: File) {
        FileOutputStream(file).use { check(bitmap.compress(Bitmap.CompressFormat.JPEG,95,it));it.fd.sync() }
    }
    private companion object {
        val deadlines=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"image-edit-deadline").apply { isDaemon=true } }
    }
}
