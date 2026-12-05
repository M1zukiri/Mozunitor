package com.mozunitor.app.core.device

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.network.ApiErrorMapper
import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

enum class PairingStep { COMPLETE }

sealed interface PairingResult {
    data class Success(val credentials: DeviceCredentials) : PairingResult

    data class Failure(val step: PairingStep, val error: ApiError) : PairingResult
}

/**
 * 用桌面面板生成的一次性配对码换设备令牌。
 *
 * `POST /api/pair/complete` 只接受 `{code, name, fingerprint, device_key}`，不需要管理员会话，
 * 因此手机端不保存、也不传输面板的管理员口令。令牌不写日志。
 */
class PairingClient(
    private val panel: PanelConfig,
    private val json: Json,
    private val deviceKeys: DeviceKeySource,
) {

    init {
        require(panel.hasPin) { "面板必须先固定证书指纹" }
    }

    private val panelUrl: PanelUrl = panel.url().getOrElse {
        throw IllegalArgumentException("面板地址无效：${panel.baseUrl}")
    }

    private val trustManager = PinnedTrustManager(panel.certSha256)

    private val client: OkHttpClient = SecureClientFactory.pinnedClient(
        trustManager = trustManager,
        cookieJar = CookieJar.NO_COOKIES,
        verifier = PinnedHostnameVerifier(),
        interceptors = emptyList(),
    )

    suspend fun pair(code: String, deviceName: String): PairingResult = withContext(Dispatchers.IO) {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) {
            return@withContext PairingResult.Failure(
                PairingStep.COMPLETE,
                ApiError.Server(400, "请输入配对码"),
            )
        }
        try {
            PairingResult.Success(complete(trimmed, deviceName))
        } catch (e: StepFailure) {
            PairingResult.Failure(PairingStep.COMPLETE, e.error)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PairingResult.Failure(PairingStep.COMPLETE, mapFailure(t))
        }
    }

    private fun complete(code: String, deviceName: String): DeviceCredentials {
        val name = deviceName.trim().ifBlank { DEFAULT_DEVICE_NAME }
        val payload = json.encodeToString(
            PairCompleteRequest.serializer(),
            PairCompleteRequest(
                code = code,
                name = name,
                fingerprint = panel.certSha256,
                deviceKey = deviceKeys.key(),
            ),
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
    private data class PairCompleteRequest(
        val code: String,
        val name: String,
        val fingerprint: String,
        @SerialName("device_key") val deviceKey: String,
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
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
