package com.mozunitor.app.core.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 面板基础地址。只接受 http/https；缺省 scheme 时补 https://。
 * 端口与路径前缀保留，供反向代理场景使用。
 */
data class PanelUrl(
    val scheme: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    val origin: String
        get() {
            val defaultPort = if (scheme == "https") 443 else 80
            val portPart = if (port == defaultPort) "" else ":$port"
            val hostPart = if (host.contains(':')) "[$host]" else host
            return "$scheme://$hostPart$portPart"
        }

    val baseUrl: String get() = origin + path

    val isSecure: Boolean get() = scheme == "https"

    /** 在路径前缀之后拼接 API 路径，例如 https://host/mozu + /api/session/login。 */
    fun apiUrl(relativePath: String): String =
        origin + path.trimEnd('/') + "/" + relativePath.trimStart('/')

    companion object {
        private val SCHEME_PREFIX = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*)://")
        private val OTHER_SCHEME = Regex("^([a-zA-Z][a-zA-Z0-9+.-]*):(?![0-9])")

        fun parse(raw: String): Result<PanelUrl> {
            val input = raw.trim()
            if (input.isEmpty()) {
                return Result.failure(IllegalArgumentException("地址不能为空"))
            }

            val explicitScheme = SCHEME_PREFIX.find(input)
            if (explicitScheme != null) {
                val scheme = explicitScheme.groupValues[1].lowercase()
                if (scheme != "http" && scheme != "https") {
                    return Result.failure(IllegalArgumentException("只支持 http:// 或 https:// 地址"))
                }
            } else if (OTHER_SCHEME.containsMatchIn(input)) {
                return Result.failure(IllegalArgumentException("只支持 http:// 或 https:// 地址"))
            }

            val normalized = if (explicitScheme == null) "https://$input" else input
            val url = normalized.toHttpUrlOrNull()
                ?: return Result.failure(IllegalArgumentException("地址格式不正确"))

            if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
                return Result.failure(IllegalArgumentException("地址不能内嵌用户名或口令"))
            }
            if (url.query != null || url.fragment != null) {
                return Result.failure(IllegalArgumentException("地址不能包含查询参数或片段"))
            }

            return Result.success(
                PanelUrl(
                    scheme = url.scheme,
                    host = url.host,
                    port = url.port,
                    path = url.encodedPath.trimEnd('/'),
                ),
            )
        }
    }
}
