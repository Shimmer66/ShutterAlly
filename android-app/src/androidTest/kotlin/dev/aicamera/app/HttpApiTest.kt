package dev.aicamera.app

import android.graphics.Bitmap
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.aicamera.core.*
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Local protocol fixture, not an actual model. Verifies Android really permits user-selected HTTP. */
@RunWith(AndroidJUnit4::class)
class HttpApiTest {
    @Test fun userSelectedHttpEndpointReceivesTheRealClientRequest() {
        assertTrue(NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted("127.0.0.1"))
        val server=ServerSocket(0,1,java.net.InetAddress.getByName("127.0.0.1")).apply { soTimeout=10000 }
        val worker=Executors.newSingleThreadExecutor()
        val advice=PhotoAdvice(PhotoAssessment.REVISE,CoachActor.PHOTOGRAPHER,PhotoGoal.COMPOSITION,"镜头稍微向左","HTTP test fixture",false,null)
        val response=JSONObject().put("id","http-fixture").put("model","configured-test").put("status","completed")
            .put("output",org.json.JSONArray().put(JSONObject().put("content",org.json.JSONArray().put(JSONObject()
                .put("type","output_text").put("text",OpenAiPhotography.json.encodeToString(advice)))))).toString().toByteArray()
        val received=worker.submit<JSONObject> {
            server.accept().use { socket ->
                socket.soTimeout=10000
                val input=socket.getInputStream().buffered()
                fun line(): String {
                    val buffer=java.io.ByteArrayOutputStream()
                    while (true) { val b=input.read();check(b>=0);if (b==10) break;check(buffer.size()<8192);buffer.write(b) }
                    return buffer.toString("UTF-8").trimEnd('\r')
                }
                check(line()=="POST /v1/responses HTTP/1.1")
                val headers=mutableMapOf<String,String>()
                while (true) { val value=line();if(value.isEmpty()) break;headers[value.substringBefore(':').lowercase()]=value.substringAfter(':').trim() }
                check(headers["authorization"]=="Bearer local-placeholder")
                val size=headers.getValue("content-length").toInt();check(size in 1..1000000)
                val body=ByteArray(size);var offset=0
                while (offset<size) { val n=input.read(body,offset,size-offset);check(n>0);offset+=n }
                socket.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(response);flush()
                }
                JSONObject(body.toString(Charsets.UTF_8))
            }
        }
        try {
            val bitmap=Bitmap.createBitmap(32,24,Bitmap.Config.ARGB_8888)
            val jpeg=java.io.ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,90,it);it.toByteArray() };bitmap.recycle()
            val request=PhotoAnalysisInput(PhotoContext("http-test"),1,"frame",SystemClock.elapsedRealtimeNanos(),32,24,
                PhotoCapabilities(1.0,4.0,-3,3,1.0,true,"back"),PhotoCameraState(),PhotoIntent())
            val result=CloudPhotoClient().analyze(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1","local-placeholder","configured-test"),request,jpeg,null)
            assertEquals(advice,result.advice)
            val body=received.get(10,TimeUnit.SECONDS)
            assertEquals("configured-test",body.getString("model"));assertFalse(body.toString().contains("local-placeholder"))
            assertTrue(body.toString().contains("input_image"));assertFalse(body.toString().contains("image_generation"))
        } finally { server.close();worker.shutdownNow() }
    }
}
