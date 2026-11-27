package com.mozunitor.app.core.security

import java.security.MessageDigest
import java.security.cert.X509Certificate

/** SHA-256 证书指纹的规范化与展示。存储用 64 位小写十六进制，展示用大写冒号分隔。 */
object TlsFingerprint {
    private val HEX = Regex("^[0-9a-fA-F]{64}$")

    fun of(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /** 兼容 `AA:BB:…`、空格分隔与带 `sha256:` 前缀的写法；非法返回 null。 */
    fun normalize(raw: String): String? {
        val stripped = raw.trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .replace(":", "")
            .replace(" ", "")
            .lowercase()
        return if (HEX.matches(stripped)) stripped else null
    }

    fun pretty(stored: String): String =
        stored.uppercase().chunked(2).joinToString(":")

    /** 常数时间比较，避免按字符提前返回。 */
    fun matches(expected: String, actual: String): Boolean =
        MessageDigest.isEqual(expected.toByteArray(), actual.toByteArray())
}
