package dev.aicamera.app

import dev.aicamera.core.UserPhotoApi
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.max

internal object ModelConnectionTester {
    data class Result(val ok: Boolean, val label: String, val elapsedMs: Long)

    fun test(api: UserPhotoApi): Result {
        val started=System.currentTimeMillis()
        val connection=(URL("${api.baseUrl}/models").openConnection() as HttpURLConnection).apply {
            connectTimeout=5000;readTimeout=8000;requestMethod="GET";instanceFollowRedirects=false
            setRequestProperty("Authorization","Bearer ${api.key}")
            setRequestProperty("Accept","application/json")
        }
        return try {
            val code=connection.responseCode
            val elapsed=max(0,System.currentTimeMillis()-started)
            when {
                code in 200..299 -> Result(true,"连接成功",elapsed)
                code==401 || code==403 -> Result(false,"Key 无效或无权限",elapsed)
                code==404 -> Result(false,"接口不支持模型探测",elapsed)
                else -> Result(false,"服务返回 HTTP $code",elapsed)
            }
        } catch (_: java.net.SocketTimeoutException) {
            Result(false,"连接超时",max(0,System.currentTimeMillis()-started))
        } catch (_: Exception) {
            Result(false,"无法连接",max(0,System.currentTimeMillis()-started))
        } finally { connection.disconnect() }
    }
}
