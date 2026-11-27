package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 面板本机来源判定：scheme、host、端口三者全等才算面板本身。
 *
 * 服务入口会把回环地址改写成「面板主机 + 转发端口」，同主机不同端口的服务既不能
 * 拿到面板凭据，也不能按面板指纹放行。
 */
object PanelOrigin {

    /**
     * WebView 的认证回调只给出 host（通常不带端口），端口从回调时的页面地址补齐：
     * host 与页面地址都落在面板上才允许回填口令。回调自带端口时必须等于面板端口。
     */
    fun authAllowed(host: String?, pageUrl: String?, panel: PanelUrl): Boolean {
        if (!urlMatches(pageUrl, panel)) return false
        val challengeHost = host?.trim().orEmpty()
        if (challengeHost.isEmpty()) return false
        val parsed = ("https://" + challengeHost).toHttpUrlOrNull() ?: return false
        if (!parsed.host.equals(panel.host, ignoreCase = true)) return false
        val explicitPort = explicitPortOf(challengeHost)
        return explicitPort == null || explicitPort == panel.port
    }

    /** 页面地址是否与面板来源一致。 */
    fun urlMatches(raw: String?, panel: PanelUrl): Boolean {
        val parsed = raw?.trim()?.toHttpUrlOrNull() ?: return false
        return parsed.scheme.equals(panel.scheme, ignoreCase = true) &&
            parsed.host.equals(panel.host, ignoreCase = true) &&
            parsed.port == panel.port
    }

    /** 从 `host:port` / `[v6]:port` 取出显式端口；没有端口或不是 IPv4 域名形式时返回 null。 */
    private fun explicitPortOf(host: String): Int? {
        if (host.startsWith("[")) {
            val end = host.indexOf(']')
            if (end < 0) return null
            val rest = host.substring(end + 1)
            if (!rest.startsWith(":")) return null
            return rest.substring(1).toIntOrNull()
        }
        val colon = host.lastIndexOf(':')
        if (colon <= 0) return null
        return host.substring(colon + 1).toIntOrNull()
    }
}
