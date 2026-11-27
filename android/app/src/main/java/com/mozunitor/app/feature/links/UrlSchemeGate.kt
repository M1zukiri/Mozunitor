package com.mozunitor.app.feature.links

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** 打开前的 scheme 与形状校验：只放行 http/https，且不允许内嵌凭据。 */
object UrlSchemeGate {
    sealed interface Verdict {
        data class Allowed(val url: HttpUrl) : Verdict
        data class Rejected(val reason: String) : Verdict
    }

    fun check(raw: String): Verdict {
        val input = raw.trim()
        if (input.isEmpty()) return Verdict.Rejected("链接为空")
        val url = input.toHttpUrlOrNull()
            ?: return Verdict.Rejected("只允许 http/https 链接")
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            return Verdict.Rejected("链接不能内嵌用户名或口令")
        }
        return Verdict.Allowed(url)
    }

    fun isAllowed(raw: String): Boolean = check(raw) is Verdict.Allowed
}
