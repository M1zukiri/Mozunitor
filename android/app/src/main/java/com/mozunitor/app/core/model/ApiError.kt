package com.mozunitor.app.core.model

sealed interface ApiError {
    data object Unauthorized : ApiError
    data object Csrf : ApiError

    /** 403 但响应体不含 CSRF；[detail] 保留服务端给出的原因。 */
    data class Forbidden(val detail: String? = null) : ApiError

    /** 409 重启锁；[detail] 保留服务端给出的原因，缺省时用本地文案。 */
    data class RestartLocked(val detail: String? = null) : ApiError

    /** 叶子证书 SHA-256 与固定值不一致，连接已阻断。 */
    data object PinMismatch : ApiError

    data class Network(val detail: String? = null) : ApiError
    data class Server(val code: Int, val detail: String? = null) : ApiError
}

fun ApiError.describe(): String = when (this) {
    ApiError.Unauthorized -> "用户名或口令错误"
    ApiError.Csrf -> "CSRF 令牌失效，请重新登录"
    is ApiError.Forbidden -> when {
        detail.isNullOrBlank() -> "权限不足"
        detail == "权限不足" -> detail
        else -> "权限不足：$detail"
    }
    is ApiError.RestartLocked -> detail?.takeIf { it.isNotBlank() }
        ?: "服务正忙（重启锁未释放），请稍后重试"
    ApiError.PinMismatch -> "服务器证书指纹不匹配，连接已阻断"
    is ApiError.Network -> detail ?: "网络不可用"
    is ApiError.Server -> buildString {
        append("服务器错误（HTTP ").append(code).append('）')
        if (!detail.isNullOrBlank()) append("：").append(detail)
    }
}
