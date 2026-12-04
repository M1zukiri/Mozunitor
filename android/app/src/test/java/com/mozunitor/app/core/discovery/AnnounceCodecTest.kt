package com.mozunitor.app.core.discovery

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnounceCodecTest {

    private val fingerprint =
        "85adb9cefd4348812172407adc2981b45f6035247913b2edd1d2690f0234215c"

    private fun base() = linkedMapOf<String, JsonPrimitive>(
        "moz" to JsonPrimitive(1),
        "proto" to JsonPrimitive(1),
        "id" to JsonPrimitive("node-1"),
        "name" to JsonPrimitive("书房面板"),
        "version" to JsonPrimitive("1.3.15"),
        "port" to JsonPrimitive(18543),
        "tls_fp" to JsonPrimitive(fingerprint),
        "ts" to JsonPrimitive(1_700_000_000.5),
    )

    private fun encode(fields: Map<String, JsonPrimitive> = base()): ByteArray =
        JsonObject(fields).toString().toByteArray()

    private fun parse(
        fields: Map<String, JsonPrimitive> = base(),
        source: String = "192.168.1.20",
        allowLoopback: Boolean = false,
    ) = AnnounceCodec.parse(encode(fields), source, allowLoopback)

    @Test
    fun `合法公告取源地址而不采信报文内容`() {
        val panel = parse(
            fields = base().apply { put("host", JsonPrimitive("8.8.8.8")) },
        )!!

        assertEquals("node-1", panel.id)
        assertEquals("书房面板", panel.name)
        assertEquals("1.3.15", panel.version)
        assertEquals("192.168.1.20", panel.host)
        assertEquals(18543, panel.port)
        assertEquals("https://192.168.1.20:18543", panel.url)
        assertEquals(fingerprint, panel.tlsFp)
        assertEquals(1_700_000_000.5, panel.announcedAt, 0.0)
    }

    @Test
    fun `RFC1918 与 CGNAT 源全部接受`() {
        listOf(
            "10.0.0.1",
            "172.16.0.1",
            "172.31.255.255",
            "192.168.56.58",
            "100.64.0.1",
            "100.127.255.255",
            "169.254.1.1",
        ).forEach { source ->
            assertNotNull(source, parse(source = source))
        }
    }

    @Test
    fun `公网回环与非法地址源默认拒绝`() {
        listOf(
            "8.8.8.8",
            "172.15.0.1",
            "172.32.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "169.253.0.1",
            "169.255.0.1",
            "127.0.0.1",
            "0.0.0.0",
            "::1",
            "192.168.1",
            "192.168.01.1",
        ).forEach { source ->
            assertNull(source, parse(source = source))
        }
    }

    @Test
    fun `回环只在显式测试开关下接受`() {
        assertNotNull(parse(source = "127.0.0.1", allowLoopback = true))
        assertNull(parse(source = "127.0.0.1"))
        assertNotNull(parse(source = "10.0.0.1", allowLoopback = true))
    }

    @Test
    fun `moz 与 proto 必须为 1`() {
        assertNull(parse(base().apply { put("moz", JsonPrimitive(2)) }))
        assertNull(parse(base().apply { put("proto", JsonPrimitive(2)) }))
        assertNull(parse(base().apply { put("moz", JsonPrimitive("1")) }))
        assertNull(parse(base().apply { put("proto", JsonPrimitive(true)) }))
    }

    @Test
    fun `必填字段缺失时拒绝`() {
        listOf("moz", "proto", "id", "name", "version", "port", "tls_fp", "ts").forEach { key ->
            assertNull(key, parse(base().apply { remove(key) }))
        }
    }

    @Test
    fun `端口越界或非整数时拒绝`() {
        assertNull(parse(base().apply { put("port", JsonPrimitive(0)) }))
        assertNull(parse(base().apply { put("port", JsonPrimitive(-1)) }))
        assertNull(parse(base().apply { put("port", JsonPrimitive(65536)) }))
        assertNull(parse(base().apply { put("port", JsonPrimitive("18543")) }))
        assertNull(parse(base().apply { put("port", JsonPrimitive(18.5)) }))
        assertNotNull(parse(base().apply { put("port", JsonPrimitive(65535)) }))
    }

    @Test
    fun `指纹必须为 64 位十六进制`() {
        assertNull(parse(base().apply { put("tls_fp", JsonPrimitive(fingerprint.dropLast(1))) }))
        assertNull(parse(base().apply { put("tls_fp", JsonPrimitive(fingerprint + "0")) }))
        assertNull(parse(base().apply { put("tls_fp", JsonPrimitive("g" + fingerprint.drop(1))) }))
        assertNull(parse(base().apply { put("tls_fp", JsonPrimitive(1234)) }))
        assertEquals(
            fingerprint,
            parse(base().apply { put("tls_fp", JsonPrimitive(fingerprint.uppercase())) })!!.tlsFp,
        )
    }

    @Test
    fun `时间戳必须是数值`() {
        assertNull(parse(base().apply { put("ts", JsonPrimitive("now")) }))
        assertNull(parse(base().apply { put("ts", JsonPrimitive(true)) }))
    }

    @Test
    fun `名称与标识长度受限且不能为空`() {
        assertNull(parse(base().apply { put("name", JsonPrimitive(" ")) }))
        assertNull(parse(base().apply { put("name", JsonPrimitive("名".repeat(65))) }))
        assertNull(parse(base().apply { put("id", JsonPrimitive("x".repeat(65))) }))
        assertNull(parse(base().apply { put("version", JsonPrimitive("v".repeat(33))) }))
    }

    @Test
    fun `超过 2 KiB 的报文拒绝`() {
        val fields = base().apply { put("pad", JsonPrimitive("x".repeat(2100))) }
        assertTrue(encode(fields).size > MAX_ANNOUNCE_BYTES)
        assertNull(AnnounceCodec.parse(encode(fields), "10.0.0.1"))
    }

    @Test
    fun `空报文非法 JSON 与非法 UTF-8 拒绝`() {
        assertNull(AnnounceCodec.parse(ByteArray(0), "10.0.0.1"))
        assertNull(AnnounceCodec.parse("not-json".toByteArray(), "10.0.0.1"))
        assertNull(AnnounceCodec.parse("{}".toByteArray(), "10.0.0.1"))
        assertNull(AnnounceCodec.parse(byteArrayOf(0x7b, 0xC3.toByte(), 0x28, 0x7d), "10.0.0.1"))
    }
}
