package com.mozunitor.app.core.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import com.mozunitor.app.core.security.PinnedTrustManager
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

enum class ChannelPhase { IDLE, STARTING, POLLING, WORKING, RETRYING, FAILED, STOPPED }

data class ChannelStatus(
    val phase: ChannelPhase = ChannelPhase.IDLE,
    val channel: String = "",
    val polls: Long = 0,
    val ops: Long = 0,
    val lastMethod: String = "",
    val lastPollMillis: Long = 0,
    val lastReportMillis: Long = 0,
    val lastError: String = "",
    val tokenRejected: Boolean = false,
)

/**
 * 设备令牌长轮询循环：领取 op → 本地执行 → 分片回报。
 *
 * 错误处理以服务端契约为准：401 或 403 `E_DEVICE` 终止；其它 403 只重试；
 * 429 按 Retry-After 退避；409 `E_RECONNECT` 换通道；400/409/413 的回报直接丢弃，不重发。
 */
class DeviceChannelClient(
    baseUrl: String,
    private val credentials: DeviceCredentials,
    private val executor: LocalOpExecutor,
    private val http: OkHttpClient,
    private val trustManager: PinnedTrustManager? = null,
    initialChannelId: String = ChannelProtocol.newChannelId(),
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {

    init {
        require(ChannelProtocol.CHANNEL_ID.matches(initialChannelId)) {
            "通道 id 不合法：$initialChannelId"
        }
    }

    private val endpoint = baseUrl.trimEnd('/') + "/api/device/channel"
    private var channel = initialChannelId
    private var phase = ChannelPhase.IDLE
    private var polls = 0L
    private var ops = 0L
    private var lastMethod = ""
    private var lastPollMillis = 0L
    private var lastReportMillis = 0L
    private var lastError = ""
    private var tokenRejected = false

    suspend fun run(onStatus: (ChannelStatus) -> Unit) {
        var backoff = INITIAL_BACKOFF_MS
        emit(onStatus, ChannelPhase.STARTING)
        try {
            while (currentCoroutineContext().isActive) {
                emit(onStatus, ChannelPhase.POLLING)
                val startedAt = System.currentTimeMillis()
                val outcome = try {
                    post(
                        ChannelProtocol.pollBody(
                            channel = channel,
                            waitSeconds = ChannelProtocol.MAX_WAIT_SECONDS,
                            deviceId = credentials.deviceId,
                        ),
                    )
                } catch (e: IOException) {
                    if (trustManager?.mismatchDetected == true) {
                        lastError = "服务器证书指纹不匹配，通道已阻断"
                        phase = ChannelPhase.FAILED
                        emit(onStatus, ChannelPhase.FAILED)
                        return
                    }
                    lastError = e.message ?: "网络错误"
                    channel = ChannelProtocol.newChannelId()
                    emit(onStatus, ChannelPhase.RETRYING)
                    pause(backoff)
                    backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                    continue
                }
                lastPollMillis = System.currentTimeMillis() - startedAt
                polls++

                when (val parsed = ChannelProtocol.parsePoll(outcome.code, outcome.body, outcome.retryAfter)) {
                    is PollOutcome.Operation -> {
                        backoff = INITIAL_BACKOFF_MS
                        lastError = ""
                        if (!handle(parsed.op, onStatus)) {
                            phase = ChannelPhase.FAILED
                            emit(onStatus, ChannelPhase.FAILED)
                            return
                        }
                    }

                    PollOutcome.Empty -> {
                        backoff = INITIAL_BACKOFF_MS
                        lastError = ""
                    }

                    is PollOutcome.Rejected -> {
                        when {
                            parsed.status == 401 || parsed.code == "E_DEVICE" -> {
                                lastError = parsed.message ?: "设备令牌已失效"
                                tokenRejected = true
                                phase = ChannelPhase.FAILED
                                emit(onStatus, ChannelPhase.FAILED)
                                return
                            }

                            parsed.status == 403 -> {
                                lastError = parsed.message ?: "通道被拒绝"
                                emit(onStatus, ChannelPhase.RETRYING)
                                pause(RETRY_DELAY_MS)
                            }

                            parsed.status == 429 -> {
                                lastError = parsed.message ?: "通道请求过于频繁"
                                emit(onStatus, ChannelPhase.RETRYING)
                                val seconds = (parsed.retryAfterSeconds ?: 5L).coerceIn(1L, 600L)
                                pause(seconds * 1_000L)
                            }

                            parsed.code == "E_RECONNECT" -> {
                                lastError = parsed.message ?: "通道已重连"
                                channel = ChannelProtocol.newChannelId()
                                emit(onStatus, ChannelPhase.RETRYING)
                                pause(RECONNECT_DELAY_MS)
                            }

                            parsed.code == "E_NOOP" -> {
                                lastError = parsed.message ?: "op 已失效"
                                pause(NOOP_DELAY_MS)
                            }

                            else -> {
                                lastError = parsed.message ?: "通道请求被拒绝（${parsed.status}）"
                                emit(onStatus, ChannelPhase.RETRYING)
                                pause(backoff)
                                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                            }
                        }
                    }

                    is PollOutcome.Malformed -> {
                        lastError = parsed.detail
                        emit(onStatus, ChannelPhase.RETRYING)
                        pause(MALFORMED_DELAY_MS)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { post(ChannelProtocol.closeBody(channel)) }
            }
            if (phase != ChannelPhase.FAILED) emit(onStatus, ChannelPhase.STOPPED)
        }
    }

    /** 返回 false 表示令牌失效，循环应终止。 */
    private suspend fun handle(op: DeviceOp, onStatus: (ChannelStatus) -> Unit): Boolean {
        ops++
        lastMethod = op.method
        emit(onStatus, ChannelPhase.WORKING)

        val reply = executor.execute(op.method, op.params)
        val frames = try {
            ChannelProtocol.reportFrames(op.id, reply.payload, reply.data)
        } catch (e: IllegalArgumentException) {
            lastError = e.message ?: "结果超过上限"
            emit(onStatus, ChannelPhase.POLLING)
            return true
        }

        for (frame in frames) {
            var attempt = 0
            while (true) {
                val startedAt = System.currentTimeMillis()
                val outcome = try {
                    post(frame)
                } catch (e: IOException) {
                    attempt++
                    if (attempt > MAX_REPORT_RETRIES) {
                        lastError = e.message ?: "结果回报失败"
                        emit(onStatus, ChannelPhase.POLLING)
                        return true
                    }
                    pause(200L * attempt)
                    continue
                }
                lastReportMillis = System.currentTimeMillis() - startedAt
                if (outcome.code in 200..299) break
                if (outcome.code == 401 || outcome.code == 403) {
                    val rejected = ChannelProtocol.parsePoll(outcome.code, outcome.body, null)
                        as PollOutcome.Rejected
                    if (outcome.code == 401 || rejected.code == "E_DEVICE") {
                        lastError = rejected.message ?: "设备令牌已失效"
                        tokenRejected = true
                        return false
                    }
                    lastError = rejected.message ?: "通道被拒绝"
                    emit(onStatus, ChannelPhase.RETRYING)
                    pause(RETRY_DELAY_MS)
                    return true
                }
                // 400/409/413：该 op 的这次回报被拒，丢弃剩余分片，不重发。
                lastError = "结果回报被拒绝（${outcome.code}）"
                emit(onStatus, ChannelPhase.POLLING)
                return true
            }
        }
        emit(onStatus, ChannelPhase.POLLING)
        return true
    }

    private suspend fun post(body: String): HttpOutcome = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(endpoint)
            .post(body.toRequestBody(JSON))
            .header("Authorization", "Bearer ${credentials.token}")
            .header("Accept", "application/json")
            .build()
        http.newCall(request).execute().use { response ->
            HttpOutcome(
                code = response.code,
                body = runCatching { response.body?.string() }.getOrNull().orEmpty(),
                retryAfter = response.header("Retry-After"),
            )
        }
    }

    private fun emit(onStatus: (ChannelStatus) -> Unit, next: ChannelPhase) {
        phase = next
        onStatus(
            ChannelStatus(
                phase = phase,
                channel = channel,
                polls = polls,
                ops = ops,
                lastMethod = lastMethod,
                lastPollMillis = lastPollMillis,
                lastReportMillis = lastReportMillis,
                lastError = lastError,
                tokenRejected = tokenRejected,
            ),
        )
    }

    private class HttpOutcome(val code: Int, val body: String, val retryAfter: String?)

    companion object {
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val MAX_REPORT_RETRIES = 2
        private const val RECONNECT_DELAY_MS = 200L
        private const val NOOP_DELAY_MS = 500L
        private const val MALFORMED_DELAY_MS = 500L
        private const val RETRY_DELAY_MS = 1_000L
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
