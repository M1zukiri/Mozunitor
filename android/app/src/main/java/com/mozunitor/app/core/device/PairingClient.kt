package com.mozunitor.app.core.device

import com.mozunitor.app.core.auth.LoginRequest
import com.mozunitor.app.core.auth.LoginResponse
import com.mozunitor.app.core.auth.NodeInfo
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.network.ApiErrorMapper
import com.mozunitor.app.core.network.CsrfInterceptor
import com.mozunitor.app.core.network.MemoryCookieJar
import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

enum class PairingStep { LOGIN, START, COMPLETE }

sealed interface PairingResult {
    data class Success(val credentials: DeviceCredentials) : PairingResult

    data class Failure(val step: PairingStep, val error: ApiError) : PairingResult
}

/**
 * 在面板 admin 会话里完成设备配对：
 * 登录拿 CSRF → `POST /api/pair/start` 取一次性配对码 → `POST /api/pair/complete` 换设备令牌。
 *
 * 使用独立的 CookieJar 与 CSRF 引用，不触碰 [com.mozunitor.app.core.network.PanelHttpClient]
 * 的会话；令牌与口令都不写日志。
 */
class PairingClient(
    private val panel: PanelConfig,
    private val json: Json,
    private val password: String,
) {

    init {
        require(panel.hasPin) { "面板必须先固定证书指纹" }
    }

    private val panelUrl: PanelUrl = panel.url().getOrElse {
        throw IllegalArgumentException("面板地址无效：${panel.baseUrl}")
    }

    private val cookieJar = MemoryCookieJar()
    private val csrf = AtomicReference<String?>(null)
    private val trustManager = PinnedTrustManager(panel.certSha256)
    private val hostnameVerifier = PinnedHostnameVerifier()

    private val client: OkHttpClient = SecureClientFactory.pinnedClient(
        trustManager = trustManager,
        cookieJar = cookieJar,
        verifier = hostnameVerifier,
        interceptors = listOf(CsrfInterceptor { csrf.get() }),
    )

    suspend fun pair(deviceName: String): PairingResult = withContext(Dispatchers.IO) {
        var step = PairingStep.LOGIN
        try {
            login()
            step = PairingStep.START
            val code = startPairing()
            step = PairingStep.COMPLETE
            PairingResult.Success(completePairing(code, deviceName))
        } catch (e: StepFailure) {
            PairingResult.Failure(step, e.error)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PairingResult.Failure(step, mapFailure(t))
        }
    }

    private fun login() {
        val payload = json.encodeToString(
            LoginRequest.serializer(),
            LoginRequest(panel.username, password),
        )
        val outcome = call("/api/session/login", payload)
        if (!outcome.isSuccessful) throw StepFailure(statusError(outcome))
        val parsed = runCatching {
            json.decodeFromString(LoginResponse.serializer(), outcome.body)
        }.getOrNull() ?: throw StepFailure(ApiError.Server(outcome.code, "登录响应不是合法 JSON"))
        if (!parsed.ok || parsed.csrf.isBlank()) {
            throw StepFailure(ApiError.Server(outcome.code, "登录响应缺少 csrf"))
        }
        if (parsed.scope != "admin") {
            throw StepFailure(ApiError.Forbidden("设备配对需要管理员账号"))
        }
        csrf.set(parsed.csrf)
    }

    private fun startPairing(): String {
        val outcome = call("/api/pair/start", EMPTY_JSON)
        if (!outcome.isSuccessful) throw StepFailure(statusError(outcome))
        val parsed = runCatching {
            json.decodeFromString(PairStartResponse.serializer(), outcome.body)
        }.getOrNull() ?: throw StepFailure(ApiError.Server(outcome.code, "配对响应不是合法 JSON"))
        val reported = TlsFingerprint.normalize(parsed.pair.fingerprint)
        if (reported == null || !TlsFingerprint.matches(panel.certSha256, reported)) {
            throw StepFailure(ApiError.PinMismatch)
        }
        val code = parsed.code.ifBlank { parsed.pair.code }
        if (code.isBlank()) throw StepFailure(ApiError.Server(outcome.code, "配对响应缺少配对码"))
        return code
    }

    private fun completePairing(code: String, deviceName: String): DeviceCredentials {
        val name = deviceName.trim().ifBlank { DEFAULT_DEVICE_NAME }
        val payload = json.encodeToString(
            PairCompleteRequest.serializer(),
            PairCompleteRequest(code = code, name = name, fingerprint = panel.certSha256),
        )
        val outcome = call("/api/pair/complete", payload)
        if (!outcome.isSuccessful) throw StepFailure(statusError(outcome))
        val parsed = runCatching {
            json.decodeFromString(PairCompleteResponse.serializer(), outcome.body)
        }.getOrNull() ?: throw StepFailure(ApiError.Server(outcome.code, "配对响应不是合法 JSON"))
        if (!parsed.ok) throw StepFailure(ApiError.Server(outcome.code, "配对响应无效"))
        if (!parsed.token.startsWith("mozd_")) {
            throw StepFailure(ApiError.Server(outcome.code, "配对响应缺少设备令牌"))
        }
        if (!parsed.device.id.startsWith("dev_")) {
            throw StepFailure(ApiError.Server(outcome.code, "配对响应缺少设备 ID"))
        }
        return DeviceCredentials(
            panelId = panel.id,
            panelName = panel.name,
            baseUrl = panel.baseUrl.trimEnd('/'),
            certSha256 = panel.certSha256,
            deviceId = parsed.device.id,
            deviceName = parsed.device.name.ifBlank { name },
            token = parsed.token,
            createdAt = System.currentTimeMillis(),
        )
    }

    private fun call(path: String, payload: String): Outcome {
        val request = Request.Builder()
            .url(panelUrl.apiUrl(path))
            .post(payload.toRequestBody(JSON))
            .header("Accept", "application/json")
            .build()
        return client.newCall(request).execute().use { response ->
            Outcome(
                code = response.code,
                body = runCatching { response.body?.string() }.getOrNull().orEmpty(),
            )
        }
    }

    private fun statusError(outcome: Outcome): ApiError =
        if (outcome.code == 429) {
            ApiError.Server(429, "配对请求过于频繁")
        } else {
            ApiErrorMapper.fromStatus(outcome.code, outcome.body)
        }

    private fun mapFailure(t: Throwable): ApiError =
        if (trustManager.mismatchDetected) ApiError.PinMismatch else ApiErrorMapper.fromThrowable(t)

    private class StepFailure(val error: ApiError) : Exception()

    private class Outcome(val code: Int, val body: String) {
        val isSuccessful: Boolean get() = code in 200..299
    }

    @Serializable
    private data class PairStartResponse(
        val ok: Boolean = false,
        val code: String = "",
        val pair: PairInfo = PairInfo(),
    )

    @Serializable
    private data class PairInfo(
        val url: String = "",
        val fingerprint: String = "",
        val code: String = "",
        val node: NodeInfo = NodeInfo(),
    )

    @Serializable
    private data class PairCompleteRequest(
        val code: String,
        val name: String,
        val fingerprint: String,
    )

    @Serializable
    private data class PairCompleteResponse(
        val ok: Boolean = false,
        val token: String = "",
        val device: DeviceInfo = DeviceInfo(),
    )

    @Serializable
    private data class DeviceInfo(
        val id: String = "",
        val name: String = "",
        val fingerprint: String = "",
        val scope: String = "",
    )

    companion object {
        private const val DEFAULT_DEVICE_NAME = "Android 设备"
        private const val EMPTY_JSON = "{}"
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
