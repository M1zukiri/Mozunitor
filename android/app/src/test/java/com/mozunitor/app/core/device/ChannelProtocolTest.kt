package com.mozunitor.app.core.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ChannelProtocolTest {

    private val opId = "0123456789abcdef01234567"

    private fun parse(body: String) = Json.parseToJsonElement(body).jsonObject

    @Test
    fun `领取请求带 channel、wait 与设备 id`() {
        val body = parse(ChannelProtocol.pollBody("ch-abc", waitSeconds = 99, deviceId = "dev_1"))
        assertEquals("ch-abc", body["channel"]!!.jsonPrimitive.content)
        assertEquals(25, body["wait"]!!.jsonPrimitive.int)
        assertEquals("dev_1", body["device_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `wait 被夹在 0 到 25 秒`() {
        assertEquals(0, parse(ChannelProtocol.pollBody("ch-abc", waitSeconds = -5))["wait"]!!.jsonPrimitive.int)
        assertEquals(0, parse(ChannelProtocol.pollBody("ch-abc", waitSeconds = 0))["wait"]!!.jsonPrimitive.int)
        assertEquals(25, parse(ChannelProtocol.pollBody("ch-abc", waitSeconds = 25))["wait"]!!.jsonPrimitive.int)
    }

    @Test
    fun `没有设备 id 时省略 device_id`() {
        assertNull(parse(ChannelProtocol.pollBody("ch-abc"))["device_id"])
    }

    @Test
    fun `关闭请求带 close 与 channel`() {
        val body = parse(ChannelProtocol.closeBody("ch-abc"))
        assertEquals(true, body["close"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("ch-abc", body["channel"]!!.jsonPrimitive.content)
    }

    @Test
    fun `通道 id 符合服务端正则`() {
        val first = ChannelProtocol.newChannelId()
        val second = ChannelProtocol.newChannelId()
        assertTrue(first, ChannelProtocol.CHANNEL_ID.matches(first))
        assertTrue(second, ChannelProtocol.CHANNEL_ID.matches(second))
        assertTrue(first != second)
    }

    @Test
    fun `200 空对象是空领取`() {
        assertEquals(PollOutcome.Empty, ChannelProtocol.parsePoll(200, "{}", null))
    }

    @Test
    fun `200 带 op 解析出方法与参数`() {
        val outcome = ChannelProtocol.parsePoll(
            200,
            """{"op":{"id":"$opId","method":"list","params":{"share":"a10001","path":""}}}""",
            null,
        )
        assertTrue(outcome is PollOutcome.Operation)
        val op = (outcome as PollOutcome.Operation).op
        assertEquals(opId, op.id)
        assertEquals("list", op.method)
        assertEquals("a10001", op.params["share"]!!.jsonPrimitive.content)
    }

    @Test
    fun `op id 非法时报 malformed`() {
        val outcome = ChannelProtocol.parsePoll(
            200,
            """{"op":{"id":"XYZ","method":"list","params":{}}}""",
            null,
        )
        assertTrue(outcome is PollOutcome.Malformed)
    }

    @Test
    fun `非 200 解析错误码与 Retry-After`() {
        val outcome = ChannelProtocol.parsePoll(
            429,
            """{"code":"E_LIMIT","error":"请求过于频繁"}""",
            "12",
        )
        assertTrue(outcome is PollOutcome.Rejected)
        val rejected = outcome as PollOutcome.Rejected
        assertEquals(429, rejected.status)
        assertEquals("E_LIMIT", rejected.code)
        assertEquals("请求过于频繁", rejected.message)
        assertEquals(12L, rejected.retryAfterSeconds)
    }

    @Test
    fun `空结果只发一帧 total 0 final true`() {
        val frames = ChannelProtocol.reportFrames(opId, buildJsonObject { put("ok", true) }, ByteArray(0))
        assertEquals(1, frames.size)
        val result = parse(frames[0])["result"]!!.jsonObject
        assertEquals(opId, result["op_id"]!!.jsonPrimitive.content)
        assertEquals(0, result["offset"]!!.jsonPrimitive.int)
        assertEquals(0, result["total"]!!.jsonPrimitive.int)
        assertEquals(true, result["final"]!!.jsonPrimitive.content.toBoolean())
        assertNotNull(result["payload"])
        assertEquals("", result["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `失败结果发 ok false 与 error 且不带 data`() {
        val payload = buildJsonObject {
            put("ok", false)
            put("code", "E_TRAVERSAL")
            put("error", "路径越界")
        }
        val result = parse(ChannelProtocol.reportFrames(opId, payload, ByteArray(0)).single())["result"]!!.jsonObject
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0, result["total"]!!.jsonPrimitive.int)
        assertEquals(true, result["final"]!!.jsonPrimitive.content.toBoolean())
        val error = result["error"]!!.jsonObject
        assertEquals("E_TRAVERSAL", error["code"]!!.jsonPrimitive.content)
        assertEquals("路径越界", error["message"]!!.jsonPrimitive.content)
        assertNull(result["data"])
    }

    @Test
    fun `600 KiB 切成两帧且首帧带 payload`() {
        val data = ByteArray(600 * 1024) { (it % 251).toByte() }
        val payload = buildJsonObject { put("ok", true) }
        val frames = ChannelProtocol.reportFrames(opId, payload, data)
        assertEquals(2, frames.size)

        val first = parse(frames[0])["result"]!!.jsonObject
        val second = parse(frames[1])["result"]!!.jsonObject
        assertEquals(0, first["offset"]!!.jsonPrimitive.int)
        assertEquals(600 * 1024, first["total"]!!.jsonPrimitive.int)
        assertEquals(false, first["final"]!!.jsonPrimitive.content.toBoolean())
        assertNotNull(first["payload"])

        assertEquals(512 * 1024, Base64.getDecoder().decode(first["data"]!!.jsonPrimitive.content).size)
        assertEquals(512 * 1024, second["offset"]!!.jsonPrimitive.int)
        assertEquals(true, second["final"]!!.jsonPrimitive.content.toBoolean())
        assertNull(second["payload"])
        assertEquals(600 * 1024 - 512 * 1024, Base64.getDecoder().decode(second["data"]!!.jsonPrimitive.content).size)
    }

    @Test
    fun `payload 超过 512 KiB 返回 E_LIMIT 错误帧`() {
        val huge = buildJsonObject { put("blob", "a".repeat(600 * 1024)) }
        val frames = ChannelProtocol.reportFrames(opId, huge, ByteArray(0))
        assertEquals(1, frames.size)
        val result = parse(frames.single())["result"]!!.jsonObject
        assertEquals(opId, result["op_id"]!!.jsonPrimitive.content)
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0, result["total"]!!.jsonPrimitive.int)
        assertEquals(true, result["final"]!!.jsonPrimitive.content.toBoolean())
        val error = result["error"]!!.jsonObject
        assertEquals("E_LIMIT", error["code"]!!.jsonPrimitive.content)
        assertEquals("结果超出单帧上限", error["message"]!!.jsonPrimitive.content)
        assertNull(result["data"])
    }

    @Test
    fun `data 超过 32 MiB 返回 E_LIMIT 错误帧`() {
        val frames = ChannelProtocol.reportFrames(
            opId,
            buildJsonObject { put("ok", true) },
            ByteArray(ChannelProtocol.MAX_RESULT_BYTES + 1),
        )
        assertEquals(1, frames.size)
        val result = parse(frames.single())["result"]!!.jsonObject
        assertEquals(opId, result["op_id"]!!.jsonPrimitive.content)
        assertEquals(false, result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0, result["total"]!!.jsonPrimitive.int)
        assertEquals(true, result["final"]!!.jsonPrimitive.content.toBoolean())
        val error = result["error"]!!.jsonObject
        assertEquals("E_LIMIT", error["code"]!!.jsonPrimitive.content)
        assertEquals("结果超过 32 MiB", error["message"]!!.jsonPrimitive.content)
        assertNull(result["data"])
    }

    @Test
    fun `200 响应不是 JSON 时报 malformed`() {
        assertTrue(ChannelProtocol.parsePoll(200, "not-json", null) is PollOutcome.Malformed)
    }

    @Test
    fun `op 缺少 method 时报 malformed`() {
        assertTrue(
            ChannelProtocol.parsePoll(200, """{"op":{"id":"$opId"}}""", null) is PollOutcome.Malformed,
        )
    }

    @Test
    fun `整片 512 KiB 只发一帧且标 ok true`() {
        val frames = ChannelProtocol.reportFrames(opId, buildJsonObject { put("ok", true) }, ByteArray(512 * 1024))
        assertEquals(1, frames.size)
        val result = parse(frames.single())["result"]!!.jsonObject
        assertTrue(result["ok"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(result["final"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `空 data 帧的 data 是空串而不是缺字段`() {
        val frame = ChannelProtocol.reportFrames(opId, buildJsonObject { put("ok", true) }, ByteArray(0)).single()
        val result = parse(frame)["result"]!!.jsonObject
        assertEquals("", result["data"]!!.jsonPrimitive.content)
        assertTrue(result["data"]!!.jsonPrimitive.isString)
    }
}
