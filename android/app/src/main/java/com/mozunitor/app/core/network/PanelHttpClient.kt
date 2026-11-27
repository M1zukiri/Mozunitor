package com.mozunitor.app.core.network

import com.mozunitor.app.core.auth.LoginRequest
import com.mozunitor.app.core.auth.LoginResponse
import com.mozunitor.app.core.auth.reportedTlsFingerprint
import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.model.SessionState
import com.mozunitor.app.core.model.describe
import com.mozunitor.app.core.security.PinnedHostnameVerifier
import com.mozunitor.app.core.security.PinnedTrustManager
import com.mozunitor.app.core.security.SecureClientFactory
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/**
 * 单个面板的 HTTP 会话：独立 OkHttpClient、独立 CookieJar、独立 CSRF token。
 *
 * 除登录外的请求都走已固定指纹的客户端；证书链指纹不匹配时握手失败，
 * 映射为 [ApiError.PinMismatch]，不会降级为其它信任方式。
 */
class PanelHttpClient(
    val panel: PanelConfig,
    private val json: Json,
) {
    init {
        require(panel.hasPin) { "面板必须先固定证书指纹" }
    }

    private val panelUrl: PanelUrl = panel.url().getOrElse {
        throw IllegalArgumentException("面板地址无效：${panel.baseUrl}")
    }

    private val cookieJar = MemoryCookieJar()
    private val csrf = AtomicReference<String?>(null)
    private val hostnameVerifier = PinnedHostnameVerifier()
    private val trustManager = PinnedTrustManager(panel.certSha256)

    private val client: OkHttpClient = SecureClientFactory.pinnedClient(
        trustManager = trustManager,
        cookieJar = cookieJar,
        verifier = hostnameVerifier,
        interceptors = listOf(CsrfInterceptor { csrf.get() }),
    )

    private val _session = MutableStateFlow<SessionState>(SessionState.LoggedOut)
    val session: StateFlow<SessionState> = _session.asStateFlow()

    /** 主机名与证书不一致但按 TOFU 规则放行时为非空，UI 据此标注。 */
    val hostnameMismatch: String? get() = hostnameVerifier.mismatchedHost

    val isLoggedIn: Boolean get() = _session.value is SessionState.LoggedIn

    suspend fun login(username: String, password: String): ApiError? = withContext(Dispatchers.IO) {
        if (username.isBlank() || password.isEmpty()) {
            return@withContext ApiError.Unauthorized
        }
        _session.value = SessionState.LoggingIn
        val payload = json.encodeToString(LoginRequest.serializer(), LoginRequest(username, password))
        val request = Request.Builder()
            .url(panelUrl.apiUrl("/api/session/login"))
            .post(payload.toRequestBody(JSON))
            .header("Accept", "application/json")
            .build()

        val error = runCatching { client.newCall(request).execute().use { it.toOutcome() } }.fold(
            onSuccess = { outcome ->
                if (!outcome.isSuccessful) {
                    outcome.error()
                } else {
                    val parsed = runCatching {
                        json.decodeFromString(LoginResponse.serializer(), outcome.body ?: "")
                    }.getOrNull()
                    if (parsed == null || !parsed.ok || parsed.csrf.isBlank()) {
                        ApiError.Server(outcome.code, "登录响应缺少 csrf")
                    } else {
                        csrf.set(parsed.csrf)
                        _session.value = SessionState.LoggedIn(parsed.csrf, parsed.scope)
                        null
                    }
                }
            },
            onFailure = { mapFailure(it) },
        )
        if (error != null) {
            clearSession()
            _session.value = SessionState.Error(error)
        }
        error
    }

    /**
     * 登录后核对服务端上报的指纹与本地固定值。
     *
     * 返回 null 表示一致，或服务端不允许读取 `/api/security`（只读账号 403，
     * 此时以首连捕获的指纹为准）。返回 [ApiError.PinMismatch] 时必须阻断并
     * 让用户重新确认指纹。
     */
    suspend fun verifyServerPin(): ApiError? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(panelUrl.apiUrl("/api/security"))
            .header("Accept", "application/json")
            .build()
        runCatching { client.newCall(request).execute().use { it.toOutcome() } }.fold(
            onSuccess = { outcome ->
                when {
                    outcome.code == 403 -> null
                    outcome.code == 401 -> {
                        clearSession()
                        ApiError.Unauthorized
                    }
                    !outcome.isSuccessful -> outcome.error()
                    else -> {
                        val reported = reportedTlsFingerprint(json, outcome.body ?: "")
                        val normalized = reported?.let(TlsFingerprint::normalize)
                        when {
                            normalized == null -> {
                                clearSession()
                                val error = ApiError.Server(outcome.code, "安全接口未返回证书指纹")
                                _session.value = SessionState.Error(error)
                                error
                            }
                            !TlsFingerprint.matches(panel.certSha256, normalized) -> {
                                clearSession()
                                _session.value = SessionState.Error(ApiError.PinMismatch)
                                ApiError.PinMismatch
                            }
                            else -> null
                        }
                    }
                }
            },
            onFailure = { mapFailure(it) },
        )
    }

    /** 注销：无论服务端返回什么都在本地清空 Cookie 与 CSRF，会话只存在内存。 */
    suspend fun logout(): ApiError? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(panelUrl.apiUrl("/api/session/logout"))
            .post(EMPTY_JSON.toRequestBody(JSON))
            .header("Accept", "application/json")
            .build()
        val error = runCatching { client.newCall(request).execute().use { it.toOutcome() } }.fold(
            onSuccess = { outcome -> if (outcome.isSuccessful) null else outcome.error() },
            onFailure = { mapFailure(it) },
        )
        clearSession()
        error
    }

    /**
     * 读取 JSON 响应体。404 等非 2xx 状态走 [ApiErrorMapper]；401 清空本地会话，
     * 调用方据此回到登录页。
     */
    suspend fun getJson(path: String): Result<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(panelUrl.apiUrl(path))
            .header("Accept", "application/json")
            .build()
        runCatching { client.newCall(request).execute().use { it.toOutcome() } }.fold(
            onSuccess = { outcome ->
                if (outcome.isSuccessful) {
                    Result.success(outcome.body.orEmpty())
                } else {
                    val error = outcome.error()
                    if (error == ApiError.Unauthorized) clearSession()
                    Result.failure(HttpFailure(error))
                }
            },
            onFailure = { Result.failure(HttpFailure(mapFailure(it))) },
        )
    }

    /**
     * 以 JSON 提交并读取响应体。非 2xx 与传输失败的处理同 [getJson]，
     * CSRF 头由拦截器补齐。
     */
    suspend fun postJson(path: String, body: String): Result<String> = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(panelUrl.apiUrl(path))
            .post(body.toRequestBody(JSON))
            .header("Accept", "application/json")
            .build()
        runCatching { client.newCall(request).execute().use { it.toOutcome() } }.fold(
            onSuccess = { outcome ->
                if (outcome.isSuccessful) {
                    Result.success(outcome.body.orEmpty())
                } else {
                    val error = outcome.error()
                    if (error == ApiError.Unauthorized) clearSession()
                    Result.failure(HttpFailure(error))
                }
            },
            onFailure = { Result.failure(HttpFailure(mapFailure(it))) },
        )
    }

    /** [getJson] 与 [postJson] 的非 2xx/传输失败都以本异常承载，[error] 已归类。 */
    class HttpFailure(val error: ApiError) : Exception(error.describe())

    /**
     * 指纹不匹配时 JSSE 可能把 [java.security.cert.CertificateException] 包成
     * SSLHandshakeException 甚至丢失 cause，所以以 TrustManager 的实际判定为准。
     */
    private fun mapFailure(t: Throwable): ApiError =
        if (trustManager.mismatchDetected) ApiError.PinMismatch else ApiErrorMapper.fromThrowable(t)

    fun clearSession() {
        csrf.set(null)
        cookieJar.clear()
        _session.value = SessionState.LoggedOut
    }

    private class Outcome(
        val code: Int,
        val body: String?,
    ) {
        val isSuccessful: Boolean get() = code in 200..299

        fun error(): ApiError = ApiErrorMapper.fromStatus(code, body)
    }

    private fun Response.toOutcome(): Outcome =
        Outcome(code, runCatching { body?.string() }.getOrNull())

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private const val EMPTY_JSON = "{}"
    }
}
