package com.mozunitor.app.core.discovery

/** 局域网广播解析出的一条候选面板；host 取自数据包源地址，不采信报文内容。 */
data class DiscoveredPanel(
    val id: String,
    val name: String,
    val version: String,
    val host: String,
    val port: Int,
    val tlsFp: String,
    val announcedAt: Double,
) {
    val url: String get() = "https://$host:$port"
}

internal const val DISCOVERY_PORT = 38090
internal const val MAX_ANNOUNCE_BYTES = 2 * 1024
internal const val DISCOVERY_TTL_MS = 30_000L
internal const val MAX_DISCOVERED = 64
