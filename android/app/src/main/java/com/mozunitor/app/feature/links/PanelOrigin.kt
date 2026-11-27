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
     * 主框架导航放行条件：HTTPS + 面板 host，不看端口。
     * 与打开策略一致，同主机的 HTTPS 页面（含 fwd_port 转发）继续留在应用内。
     */
    fun navigationAllowed(raw: String?, panel: PanelUrl): Boolean {
        val parsed = raw?.trim()?.toHttpUrlOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) &&
            parsed.host.equals(panel.host, ignoreCase = true)
    }

    /** 页面地址是否与面板来源一致（scheme、host、端口全等）。 */
    fun urlMatches(raw: String?, panel: PanelUrl): Boolean {
        val parsed = raw?.trim()?.toHttpUrlOrNull() ?: return false
        return parsed.scheme.equals(panel.scheme, ignoreCase = true) &&
            parsed.host.equals(panel.host, ignoreCase = true) &&
            parsed.port == panel.port
    }

    /**
     * WebView 的认证回调只给出 host（通常不带端口），端口从回调时的页面地址补齐：
     * host 与页面地址都落在面板上才允许回填口令。回调自带端口时必须等于面板端口。
     *
     * host 只接受 `host`、`host:port`、`[v6]`、`[v6]:port` 四种形态；出现 `@`、多余
     * 冒号、非法端口等一律拒绝，避免用宽松解析绕过端口门槛。
     */
    fun authAllowed(host: String?, pageUrl: String?, panel: PanelUrl): Boolean {
        if (!urlMatches(pageUrl, panel)) return false
        val challengeHost = host?.trim().orEmpty()
        if (challengeHost.isEmpty()) return false
        if (challengeHost.any { it.isWhitespace() }) return false
        if (challengeHost.contains('@') || challengeHost.contains('/') ||
            challengeHost.contains('?') || challengeHost.contains('#')
        ) {
            return false
        }

        val parsedHost: String
        val parsedPort: Int?
        if (challengeHost.startsWith("[")) {
            val end = challengeHost.indexOf(']')
            if (end <= 1) return false
            parsedHost = challengeHost.substring(1, end)
            val rest = challengeHost.substring(end + 1)
            parsedPort = when {
                rest.isEmpty() -> null
                !rest.startsWith(":") -> return false
                else -> rest.substring(1).toIntOrNull() ?: return false
            }
        } else {
            val colon = challengeHost.indexOf(':')
            if (colon < 0) {
                parsedHost = challengeHost
                parsedPort = null
            } else {
                if (challengeHost.indexOf(':', colon + 1) >= 0) return false
                parsedHost = challengeHost.substring(0, colon)
                if (parsedHost.isEmpty()) return false
                parsedPort = challengeHost.substring(colon + 1).toIntOrNull() ?: return false
            }
        }

        if (parsedPort != null && parsedPort !in 1..65535) return false
        if (!parsedHost.equals(panel.host, ignoreCase = true)) return false
        return parsedPort == null || parsedPort == panel.port
    }
}
