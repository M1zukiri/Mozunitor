package com.mozunitor.app.core.device

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.util.Base64

data class DeviceOp(val id: String, val method: String, val params: JsonObject)

sealed interface PollOutcome {
    data class Operation(val op: DeviceOp) : PollOutcome
    data object Empty : PollOutcome
    data class Rejected(
        val status: Int,
        val code: String?,
        val message: String?,
        val retryAfterSeconds: Long?,
    ) : PollOutcome

    data class Malformed(val detail: String) : PollOutcome
}

/**
 * 设备通道的线格式：领取请求、关闭请求、握手响应解析与结果分片。
 *
 * 这里不碰网络，只负责字节形状，方便用单元测试钉住服务端契约。
 */
object ChannelProtocol {

    const val FRAGMENT_BYTES = 512 * 1024
    const val MAX_PAYLOAD_BYTES = 512 * 1024
    const val MAX_RESULT_BYTES = 32 * 1024 * 1024
    const val MAX_WAIT_SECONDS = 25

    private val OP_ID = Regex("^[0-9a-f]{8,64}$")
    val CHANNEL_ID = Regex("^[A-Za-z0-9._:-]{1,64}$")

    private val random = SecureRandom()
    private val HEX = "0123456789abcdef".toCharArray()

    fun newChannelId(): String = buildString {
        append("ch-")
        val bytes = ByteArray(8)
        random.nextBytes(bytes)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX[value shr 4])
            append(HEX[value and 0x0F])
        }
    }

    fun pollBody(channel: String, waitSeconds: Int = MAX_WAIT_SECONDS, deviceId: String? = null): String =
        buildJsonObject {
            put("channel", channel)
            put("wait", waitSeconds.coerceIn(0, MAX_WAIT_SECONDS))
            if (!deviceId.isNullOrBlank()) put("device_id", deviceId)
        }.toString()

    fun closeBody(channel: String): String =
        buildJsonObject {
            put("close", true)
            put("channel", channel)
        }.toString()

    fun parsePoll(status: Int, body: String?, retryAfter: String?): PollOutcome {
        if (status == 200) {
            val document = runCatching { Json.parseToJsonElement(body.orEmpty()).jsonObject }.getOrNull()
                ?: return PollOutcome.Malformed("响应不是 JSON 对象")
            val opElement = document["op"] ?: return PollOutcome.Empty
            val op = opElement as? JsonObject
                ?: return PollOutcome.Malformed("op 不是对象")
            val id = op.string("id") ?: return PollOutcome.Malformed("op 缺少 id")
            if (!OP_ID.matches(id)) return PollOutcome.Malformed("op id 非法")
            val method = op.string("method")?.takeIf { it.isNotBlank() }
                ?: return PollOutcome.Malformed("op 缺少 method")
            val params = op["params"] as? JsonObject ?: buildJsonObject { }
            return PollOutcome.Operation(DeviceOp(id, method, params))
        }

        val error = runCatching { Json.parseToJsonElement(body.orEmpty()).jsonObject }.getOrNull()
        return PollOutcome.Rejected(
            status = status,
            code = error?.string("code"),
            message = error?.string("error") ?: error?.string("message"),
            retryAfterSeconds = retryAfter?.trim()?.toLongOrNull(),
        )
    }

    /**
     * 把一个 op 的结果切成服务端接受的帧：首帧带 payload，数据按 512 KiB 分片，
     * 每帧 total 相同，末帧 final=true。空结果也发一帧 total=0/final=true。
     */
    fun reportFrames(opId: String, payload: JsonObject, data: ByteArray): List<String> {
        if (payload.toString().toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return listOf(errorFrame(opId, "E_LIMIT", "结果超出单帧上限"))
        }
        if (data.size > MAX_RESULT_BYTES) {
            return listOf(errorFrame(opId, "E_LIMIT", "结果超过 32 MiB"))
        }

        payload.failure()?.let { error ->
            return listOf(errorFrame(opId, error.code, error.message))
        }

        if (data.isEmpty()) {
            return listOf(frame(opId, payload, offset = 0, total = 0, final = true, encoded = ""))
        }

        val frames = ArrayList<String>(data.size / FRAGMENT_BYTES + 1)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + FRAGMENT_BYTES, data.size)
            val chunk = data.copyOfRange(offset, end)
            frames += frame(
                opId = opId,
                payload = if (offset == 0) payload else null,
                offset = offset,
                total = data.size,
                final = end >= data.size,
                encoded = Base64.getEncoder().encodeToString(chunk),
            )
            offset = end
        }
        return frames
    }

    private fun frame(
        opId: String,
        payload: JsonObject?,
        offset: Int,
        total: Int,
        final: Boolean,
        encoded: String,
    ): String = buildJsonObject {
        put(
            "result",
            buildJsonObject {
                put("op_id", opId)
                put("ok", true)
                if (payload != null) put("payload", payload)
                put("data", encoded)
                put("offset", offset)
                put("total", total)
                put("final", final)
            },
        )
    }.toString()

    /** 失败结果按服务端契约发 `ok: false` + `error`，不带 `data`。 */
    private fun errorFrame(opId: String, code: String, message: String): String = buildJsonObject {
        put(
            "result",
            buildJsonObject {
                put("op_id", opId)
                put("ok", false)
                put(
                    "error",
                    buildJsonObject {
                        put("code", code)
                        put("message", message)
                    },
                )
                put("offset", 0)
                put("total", 0)
                put("final", true)
            },
        )
    }.toString()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private data class FrameFailure(val code: String, val message: String)

    /** 提取 `ok: false` 的失败结果，缺 `code` 时按 `E_IO`。 */
    private fun JsonObject.failure(): FrameFailure? {
        val failed = (this["ok"] as? JsonPrimitive)?.booleanOrNull == false
        if (!failed) return null
        val code = (this["code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: "E_IO"
        val message = (this["error"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return FrameFailure(code, message)
    }
}
