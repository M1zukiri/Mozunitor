package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 服务入口地址的改写规则，与面板网页端「局域网」按钮一致：
 * 回环主机且服务有转发端口时，换成面板的 scheme/host + 转发端口；
 * 其余地址保持原样（含没有 fwd_port 的回环地址）。
 */
object LinkUrl {
    private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1")

    fun isLoopbackHost(host: String): Boolean =
        host.trim().removePrefix("[").removeSuffix("]").lowercase() in LOOPBACK_HOSTS

    fun rewrite(raw: String, panel: PanelUrl, fwdPort: Int?): String {
        if (fwdPort == null || fwdPort !in 1..65535) return raw
        val url = raw.trim().toHttpUrlOrNull() ?: return raw
        if (!isLoopbackHost(url.host)) return raw
        return url.newBuilder()
            .scheme(panel.scheme)
            .host(panel.host)
            .port(fwdPort)
            .build()
            .toString()
    }
}
