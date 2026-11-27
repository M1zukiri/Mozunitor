package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl

sealed interface LinkDecision {
    val url: String

    data class WebView(override val url: String) : LinkDecision
    data class External(override val url: String) : LinkDecision
    data class Blocked(override val url: String, val reason: String) : LinkDecision
}

/**
 * 打开方式判定：只有面板同主机的 HTTPS 才在应用内 WebView 打开；
 * 其余地址默认拦截，面板开启「允许外部打开」后交给系统浏览器。
 */
object LinkPolicy {
    const val BLOCKED_REASON =
        "默认拦截：HTTP 或非面板主机的链接。打开上方的「允许外部打开」后改用系统浏览器。"

    fun decide(raw: String, panel: PanelUrl, allowExternal: Boolean): LinkDecision {
        return when (val checked = UrlSchemeGate.check(raw)) {
            is UrlSchemeGate.Verdict.Rejected ->
                LinkDecision.Blocked(raw, checked.reason)

            is UrlSchemeGate.Verdict.Allowed -> {
                val url = checked.url
                val sameHost = url.host.equals(panel.host, ignoreCase = true)
                when {
                    url.scheme == "https" && panel.isSecure && sameHost ->
                        LinkDecision.WebView(url.toString())

                    allowExternal -> LinkDecision.External(url.toString())
                    else -> LinkDecision.Blocked(url.toString(), BLOCKED_REASON)
                }
            }
        }
    }
}
