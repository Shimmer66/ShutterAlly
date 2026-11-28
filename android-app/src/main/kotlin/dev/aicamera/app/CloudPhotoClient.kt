package dev.aicamera.app

import android.util.Base64
import dev.aicamera.core.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CloudPhotoFailure(val label: Int) : Exception()

/** One cancellable request. The response and errors are never logged, as either can contain user data. */
internal interface PhotoAnalyzer {
    fun cancel()
    fun analyze(api: UserPhotoApi, request: PhotoAnalysisInput, jpeg: ByteArray,
        previous: Pair<PhotoAdvice, ByteArray>?): PhotoAdviceEnvelope
}

internal class CloudPhotoClient : PhotoAnalyzer {
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var canceled = false
    @Volatile private var timedOut = false
    override fun cancel() { canceled = true; connection?.disconnect() }
    override fun analyze(api: UserPhotoApi, request: PhotoAnalysisInput, jpeg: ByteArray,
        previous: Pair<PhotoAdvice, ByteArray>?): PhotoAdviceEnvelope {
        check(jpeg.size <= 1024 * 1024)
        val encoded = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val prior = previous?.let { it.first to Base64.encodeToString(it.second, Base64.NO_WRAP) }
        val bytes = OpenAiPhotography.request(api, request, encoded, prior).toByteArray(Charsets.UTF_8)
        if (canceled) throw CancellationException()
        val active = URL(api.responsesUrl).openConnection() as HttpURLConnection
        connection = active
        val deadline = deadlines.schedule({ timedOut = true; active.disconnect() }, 12, TimeUnit.SECONDS)
        try {
            if (canceled) throw CancellationException()
            active.connectTimeout = 8000; active.readTimeout = 12000
            active.requestMethod = "POST"; active.doOutput = true
            active.instanceFollowRedirects = false
            active.setRequestProperty("Authorization", "Bearer ${api.key}")
            active.setRequestProperty("Content-Type", "application/json")
            active.setFixedLengthStreamingMode(bytes.size)
            val start = android.os.SystemClock.elapsedRealtime()
            active.outputStream.use { it.write(bytes) }
            when (active.responseCode) {
                in 200..299 -> Unit
                401, 403 -> throw CloudPhotoFailure(R.string.ai_auth_error)
                429 -> throw CloudPhotoFailure(R.string.ai_rate_limit)
                400, 404, 422 -> throw CloudPhotoFailure(R.string.ai_config_error)
                else -> throw CloudPhotoFailure(R.string.ai_service_error)
            }
            val body = active.inputStream.use { stream ->
                val buffer = java.io.ByteArrayOutputStream()
                val block = ByteArray(8192)
                while (true) {
                    if (canceled) throw CancellationException()
                    val read = stream.read(block); if (read < 0) break
                    if (buffer.size() + read > 512 * 1024) throw CloudPhotoFailure(R.string.ai_response_error)
                    buffer.write(block, 0, read)
                }
                buffer.toString("UTF-8")
            }
            return try { OpenAiPhotography.response(body, request, android.os.SystemClock.elapsedRealtime() - start) }
            catch (_: Exception) { throw CloudPhotoFailure(R.string.ai_response_error) }
        } catch (failure: Exception) {
            if (canceled) throw CancellationException()
            if (timedOut || failure is java.net.SocketTimeoutException) throw CloudPhotoFailure(R.string.ai_timeout)
            throw failure
        } finally { deadline.cancel(false); active.disconnect(); connection = null }
    }
    private companion object {
        val deadlines = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "photo-api-deadline").apply { isDaemon = true } }
    }
}
