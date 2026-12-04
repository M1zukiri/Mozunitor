package com.mozunitor.app.core.discovery

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * 解析桌面端每 10 s 广播的一行 JSON。
 *
 * 源地址必须属于 RFC1918/CGNAT（回环仅测试放行）；报文只提供 id/name/version/port/tls_fp/ts，
 * 主机一律取 [DatagramPacket.address]，避免被报文里的内容重定向到任意地址。
 */
internal object AnnounceCodec {

    private val hexFingerprint = Regex("[0-9a-fA-F]{64}")

    fun parse(raw: ByteArray, sourceIp: String, allowLoopback: Boolean = false): DiscoveredPanel? {
        if (raw.isEmpty() || raw.size > MAX_ANNOUNCE_BYTES) return null
        if (!SourcePolicy.allows(sourceIp, allowLoopback)) return null
        val text = decodeUtf8(raw) ?: return null
        val obj = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        if (obj.int("moz") != 1 || obj.int("proto") != 1) return null
        val id = obj.text("id", 64) ?: return null
        val name = obj.text("name", 64) ?: return null
        val version = obj.text("version", 32) ?: return null
        val port = obj.int("port")?.takeIf { it in 1..65535 } ?: return null
        val tlsFp = obj.text("tls_fp", 64)?.takeIf { hexFingerprint.matches(it) } ?: return null
        val ts = obj.number("ts")?.takeIf { it.isFinite() } ?: return null
        return DiscoveredPanel(
            id = id,
            name = name,
            version = version,
            host = sourceIp,
            port = port,
            tlsFp = tlsFp.lowercase(),
            announcedAt = ts,
        )
    }

    private fun decodeUtf8(raw: ByteArray): String? = runCatching {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(raw))
            .toString()
    }.getOrNull()

    private fun JsonObject.int(key: String): Int? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (value.isString) return null
        return value.intOrNull
    }

    private fun JsonObject.number(key: String): Double? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (value.isString) return null
        return value.doubleOrNull
    }

    private fun JsonObject.text(key: String, maxLength: Int): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (!value.isString) return null
        val text = value.content.trim()
        if (text.isEmpty() || text.length > maxLength) return null
        return text
    }
}

/** 只接受 RFC1918、CGNAT 与链路本地源；回环单独开关，生产路径保持关闭。 */
internal object SourcePolicy {

    fun allows(host: String, allowLoopback: Boolean): Boolean {
        val octets = parseIpv4(host) ?: return false
        val a = octets[0]
        val b = octets[1]
        return when {
            a == 10 -> true
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            a == 100 && b in 64..127 -> true
            a == 169 && b == 254 -> true
            a == 127 -> allowLoopback
            else -> false
        }
    }

    private fun parseIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || part.any { !it.isDigit() }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toInt()
            if (value > 255) return null
            octets[index] = value
        }
        return octets
    }
}
