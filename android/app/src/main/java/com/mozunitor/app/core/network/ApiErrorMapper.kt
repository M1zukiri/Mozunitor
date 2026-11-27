package com.mozunitor.app.core.network

import com.mozunitor.app.core.model.ApiError
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** HTTP/传输层错误到 [ApiError] 的唯一映射。 */
object ApiErrorMapper {

    /** 服务端把 CSRF 失败与权限不足都返回 403，只能靠响应体里的 `CSRF` 区分。 */
    fun fromStatus(code: Int, body: String?): ApiError = when (code) {
        401 -> ApiError.Unauthorized
        403 -> if (body?.contains("CSRF", ignoreCase = true) == true) {
            ApiError.Csrf
        } else {
            ApiError.Forbidden(serverReason(body))
        }
        409 -> ApiError.RestartLocked(serverReason(body))
        else -> ApiError.Server(code, body?.takeIf { it.isNotBlank() }?.take(200))
    }

    /** 403 响应体是 `{"error": "...", ...}`，取其中的原因；不是 JSON 时回退整段文本。 */
    private fun serverReason(body: String?): String? {
        val text = body?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val reason = runCatching {
            Json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return (reason ?: text).trim().take(200).takeIf { it.isNotEmpty() }
    }

    fun fromThrowable(error: Throwable): ApiError {
        var current: Throwable? = error
        var sawPinMismatch = false
        while (current != null) {
            if (current is CertificateException && current.message?.contains("CERT_PIN_MISMATCH") == true) {
                sawPinMismatch = true
            }
            current = current.cause
        }
        if (sawPinMismatch) return ApiError.PinMismatch

        return when (error) {
            is SSLHandshakeException -> ApiError.Network("TLS 握手失败：${error.message ?: "证书不被接受"}")
            is SSLPeerUnverifiedException -> ApiError.Network("服务器证书不可信")
            is SSLException -> ApiError.Network("TLS 连接失败：${error.message ?: "未知错误"}")
            is SocketTimeoutException -> ApiError.Network("连接超时")
            is IOException -> ApiError.Network(error.message ?: "网络不可用")
            else -> ApiError.Network(error.message ?: "请求失败")
        }
    }
}
