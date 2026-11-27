package com.mozunitor.app.core.panel

import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.serialization.json.Json

/**
 * 按面板缓存 HTTP 客户端与会话。
 *
 * 面板地址或固定指纹变化时重建客户端并丢弃旧会话，避免拿旧 Cookie
 * 或旧指纹继续请求。
 */
class PanelSessionRegistry(private val json: Json) {

    private class Entry(val signature: String, val client: PanelHttpClient)

    private val entries = mutableMapOf<String, Entry>()

    @Synchronized
    fun clientFor(panel: PanelConfig): PanelHttpClient {
        val signature = "${panel.baseUrl}|${panel.certSha256}"
        val existing = entries[panel.id]
        if (existing != null && existing.signature == signature) return existing.client
        existing?.client?.clearSession()
        return PanelHttpClient(panel, json).also { entries[panel.id] = Entry(signature, it) }
    }

    @Synchronized
    fun find(panelId: String): PanelHttpClient? = entries[panelId]?.client

    @Synchronized
    fun invalidate(panelId: String) {
        entries.remove(panelId)?.client?.clearSession()
    }

    @Synchronized
    fun clearAll() {
        entries.values.forEach { it.client.clearSession() }
        entries.clear()
    }
}
