package com.mozunitor.app.core.device

import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import kotlin.math.ceil

/** 设备同步 API 的错误，按 `docs/android/DEVICE_API.md` 的 HTTP 语义分类。 */
sealed interface DeviceApiError {
    data object Unauthorized : DeviceApiError
    data object Forbidden : DeviceApiError
    data object PinMismatch : DeviceApiError
    data class BadRequest(val detail: String) : DeviceApiError
    data object NotFound : DeviceApiError
    data object Conflict : DeviceApiError
    data class RateLimited(val retryAfterSeconds: Long) : DeviceApiError
    data class Server(val code: Int, val detail: String) : DeviceApiError
    data class Network(val detail: String) : DeviceApiError
    data object Malformed : DeviceApiError
}

sealed interface DeviceResult<out T> {
    data class Ok<T>(val value: T) : DeviceResult<T>
    data class Failed(val error: DeviceApiError) : DeviceResult<Nothing>
}

enum class SyncOp(val wire: String) {
    PAUSE("pause"),
    RESUME("resume"),
    RUN("run"),
}

@Serializable
data class SyncDevice(
    val id: String = "",
    val name: String = "",
)

@Serializable
data class SyncStats(
    val files: Int = 0,
    @SerialName("bytes_in") val bytesIn: Long = 0,
    @SerialName("bytes_out") val bytesOut: Long = 0,
    val conflicts: Int = 0,
    val deletes: Int = 0,
)

@Serializable
data class SyncProgress(
    val running: Boolean = false,
    val phase: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val bytes: Long = 0,
    @SerialName("speed_bps") val speedBps: Double = 0.0,
)

@Serializable
data class SyncTask(
    val id: String = "",
    val name: String = "",
    val enabled: Boolean = true,
    val state: String = "",
    val mode: String = "",
    @SerialName("local_path") val localPath: String = "",
    @SerialName("remote_path") val remotePath: String = "",
    val stats: SyncStats = SyncStats(),
    val progress: SyncProgress? = null,
    @SerialName("waiting_reason") val waitingReason: String = "",
    @SerialName("next_try") val nextTry: Double = 0.0,
)

@Serializable
data class SyncSnapshot(
    val device: SyncDevice = SyncDevice(),
    val tasks: List<SyncTask> = emptyList(),
)

@Serializable
data class SyncConflict(
    @SerialName("task_id") val taskId: String = "",
    val path: String = "",
    val local: String = "",
    val remote: String = "",
    val kept: String = "",
    val at: String = "",
)

@Serializable
data class ConflictSnapshot(
    val conflicts: List<SyncConflict> = emptyList(),
    val truncated: Boolean = false,
)

/** 三个设备端点：GET/POST `/api/device/sync` 与 GET `/api/device/conflicts`。 */
interface SyncApi {
    suspend fun sync(): DeviceResult<SyncSnapshot>
    suspend fun operate(op: SyncOp, taskId: String): DeviceResult<List<SyncTask>>
    suspend fun conflicts(): DeviceResult<ConflictSnapshot>

    /** 释放底层连接池与线程；被缓存的实现替换或销毁时调用。 */
    fun close() {}
}

class DeviceSyncApi(
    private val baseUrl: String,
    private val token: String,
    private val http: OkHttpClient,
    private val json: Json,
    private val trustManager: PinnedTrustManager? = null,
) : SyncApi {

    override suspend fun sync(): DeviceResult<SyncSnapshot> =
        decode(request(get(SYNC_PATH))) { json.decodeFromString<SyncSnapshot>(it) }

    override suspend fun operate(op: SyncOp, taskId: String): DeviceResult<List<SyncTask>> {
        val payload = json.encodeToString(SyncRequest(op.wire, taskId))
        return decode(request(post(SYNC_PATH, payload))) {
            json.decodeFromString<SyncTasksResponse>(it).tasks
        }
    }

    override suspend fun conflicts(): DeviceResult<ConflictSnapshot> =
        decode(request(get(CONFLICTS_PATH))) { json.decodeFromString<ConflictSnapshot>(it) }

    override fun close() {
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
    }

    private fun get(path: String): Request = Request.Builder()
        .url(endpoint(path))
        .get()
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json")
        .build()

    private fun post(path: String, body: String): Request = Request.Builder()
        .url(endpoint(path))
        .post(body.toRequestBody(JSON))
        .header("Authorization", "Bearer $token")
        .header("Accept", "application/json")
        .build()

    private fun endpoint(path: String): String = baseUrl.trimEnd('/') + path

    private suspend fun request(request: Request): DeviceResult<HttpReply> =
        withContext(Dispatchers.IO) {
            try {
                http.newCall(request).execute().use { response ->
                    DeviceResult.Ok(
                        HttpReply(
                            code = response.code,
                            body = runCatching { response.body?.string() }.getOrNull().orEmpty(),
                            retryAfter = response.header("Retry-After"),
                        ),
                    )
                }
            } catch (e: IOException) {
                DeviceResult.Failed(
                    if (trustManager?.mismatchDetected == true) {
                        DeviceApiError.PinMismatch
                    } else {
                        DeviceApiError.Network(e.message ?: "网络错误")
                    },
                )
            }
        }

    private inline fun <T> decode(
        reply: DeviceResult<HttpReply>,
        block: (String) -> T,
    ): DeviceResult<T> {
        val value = when (reply) {
            is DeviceResult.Failed -> return reply
            is DeviceResult.Ok -> reply.value
        }
        if (value.code == 200) {
            return try {
                DeviceResult.Ok(block(value.body))
            } catch (e: kotlinx.serialization.SerializationException) {
                DeviceResult.Failed(DeviceApiError.Malformed)
            } catch (e: IllegalArgumentException) {
                DeviceResult.Failed(DeviceApiError.Malformed)
            }
        }
        return DeviceResult.Failed(mapError(value))
    }

    private fun mapError(reply: HttpReply): DeviceApiError {
        val body = runCatching { json.decodeFromString<SyncErrorBody>(reply.body) }.getOrNull()
        val detail = body?.error.orEmpty().take(200)
        return when (reply.code) {
            401 -> DeviceApiError.Unauthorized
            403 -> DeviceApiError.Forbidden
            404 -> DeviceApiError.NotFound
            409 -> DeviceApiError.Conflict
            429 -> DeviceApiError.RateLimited(retrySeconds(reply, body))
            400 -> DeviceApiError.BadRequest(detail.ifBlank { "请求被拒绝" })
            else -> DeviceApiError.Server(reply.code, detail)
        }
    }

    private fun retrySeconds(reply: HttpReply, body: SyncErrorBody?): Long {
        val header = reply.retryAfter?.trim()?.toDoubleOrNull()
        val seconds = body?.retryAfter?.takeIf { it > 0 } ?: header ?: 1.0
        return ceil(seconds).toLong().coerceAtLeast(1L)
    }

    private class HttpReply(val code: Int, val body: String, val retryAfter: String?)

    @Serializable
    private data class SyncRequest(val op: String, val id: String)

    @Serializable
    private data class SyncTasksResponse(val tasks: List<SyncTask> = emptyList())

    @Serializable
    private data class SyncErrorBody(
        val error: String = "",
        val code: String = "",
        @SerialName("retry_after") val retryAfter: Double = 0.0,
    )

    companion object {
        private const val SYNC_PATH = "/api/device/sync"
        private const val CONFLICTS_PATH = "/api/device/conflicts"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        fun create(credentials: DeviceCredentials, json: Json): DeviceSyncApi {
            val trustManager = PinnedTrustManager(credentials.certSha256)
            val http = SecureClientFactory.pinnedClient(
                trustManager = trustManager,
                cookieJar = CookieJar.NO_COOKIES,
                verifier = PinnedHostnameVerifier(),
                interceptors = emptyList(),
            )
            return DeviceSyncApi(
                baseUrl = credentials.baseUrl,
                token = credentials.token,
                http = http,
                json = json,
                trustManager = trustManager,
            )
        }
    }
}
