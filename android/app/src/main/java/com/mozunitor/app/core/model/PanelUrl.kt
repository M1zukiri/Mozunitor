package com.mozunitor.app.core.model

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 面板基础地址，只保留 scheme、host、port。
 *
 * 服务端 API 路由按根路径精确匹配，带路径前缀会 404，因此解析阶段直接拒绝。
 */
data class PanelUrl(
    val scheme: String,
    val host: String,
    val port: Int,
) {
    val origin: String
        get() {
            val defaultPort = if (scheme == "https") 443 else 80
            val portPart = if (port == defaultPort) "" else ":$port"
            val hostPart = if (host.contains(':')) "[$host]" else host
            return "$scheme://$hostPart$portPart"
        }

    val baseUrl: String get() = origin

    val isSecure: Boolean get() = scheme == "https"

    fun apiUrl(relativePath: String): String =
        origin + "/" + relativePath.trimStart('/')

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
            if (url.encodedPath.isNotEmpty() && url.encodedPath != "/") {
                return Result.failure(IllegalArgumentException("面板地址不能带路径前缀，服务端接口固定在根路径"))
            }

            return Result.success(PanelUrl(url.scheme, url.host, url.port))
        }
    }
}
