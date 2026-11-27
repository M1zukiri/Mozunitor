package com.mozunitor.app.core.auth

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `解析真实登录响应`() {
        val body = """
            {"ok":true,"scope":"admin","csrf":"csrf-1",
             "node":{"id":"n1","name":"M1"},
             "account":{"exists":true,"created":1730000000.5,"rotated":0.0,"username_len":6},
             "version":"1.3.13","setup_done":true}
        """.trimIndent()

        val parsed = json.decodeFromString(LoginResponse.serializer(), body)

        assertTrue(parsed.ok)
        assertEquals("admin", parsed.scope)
        assertEquals("csrf-1", parsed.csrf)
        assertEquals("M1", parsed.node.name)
        assertTrue(parsed.account.exists)
        assertEquals(6, parsed.account.usernameLen)
        assertEquals("1.3.13", parsed.version)
    }

    @Test
    fun `从 network 子对象读取证书指纹`() {
        val body = """
            {"needs_setup":false,
             "account":{"exists":true,"created":1730000000.5,"rotated":0.0,"username_len":6},
             "network":{"enabled":true,"tls_fingerprint":"$FINGERPRINT",
                        "tls_fingerprint_pretty":"AA:BB"},
             "node":{"id":"n1","name":"M1"},"version":"1.3.13"}
        """.trimIndent()

        assertEquals(FINGERPRINT, reportedTlsFingerprint(json, body))
    }

    @Test
    fun `顶层指纹字段不算数`() {
        assertNull(reportedTlsFingerprint(json, """{"tls_fingerprint":"$FINGERPRINT"}"""))
    }

    @Test
    fun `缺少指纹字段返回 null`() {
        assertNull(reportedTlsFingerprint(json, """{"network":{"enabled":true}}"""))
        assertNull(reportedTlsFingerprint(json, """{"network":{"tls_fingerprint":"  "}}"""))
        assertNull(reportedTlsFingerprint(json, "not json"))
    }

    private companion object {
        const val FINGERPRINT = "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"
    }
}
