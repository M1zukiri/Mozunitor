package com.mozunitor.app.core.device

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PairingClientTest {

    private val held = HeldCertificate.Builder()
        .addSubjectAlternativeName("localhost")
        .build()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private lateinit var server: MockWebServer
    private lateinit var panel: PanelConfig

    private fun pin(): String = TlsFingerprint.of(held.certificate)

    @Before
    fun setUp() {
        val handshake = HandshakeCertificates.Builder().heldCertificate(held).build()
        server = MockWebServer()
        server.useHttps(handshake.sslSocketFactory(), false)
        server.start()
        panel = PanelConfig(
            id = "p1",
            name = "测试面板",
            baseUrl = server.url("/").toString().trimEnd('/'),
            username = "admin",
            certSha256 = pin(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun jsonResponse(body: String, code: Int = 200): MockResponse =
        MockResponse()
            .setResponseCode(code)
            .addHeader("Content-Type", "application/json")
            .setBody(body)

    private fun loginBody(scope: String = "admin"): String = buildJsonObject {
        put("ok", true)
        put("scope", scope)
        put("csrf", "csrf-1")
    }.toString()

    private fun startBody(fingerprint: String = TlsFingerprint.pretty(pin())): String = buildJsonObject {
        put("ok", true)
        put("code", "ABCD2345")
        put("expires_in", 300)
        put(
            "pair",
            buildJsonObject {
                put("url", "https://localhost/")
                put("fingerprint", fingerprint)
                put("code", "ABCD2345")
                put(
                    "node",
                    buildJsonObject {
                        put("id", "n1")
                        put("name", "M1")
                    },
                )
            },
        )
    }.toString()

    private fun fakeToken(): String =
        listOf("mozd", "0123456789abcdef".repeat(3)).joinToString("_")

    private fun completeBody(token: String = fakeToken()): String = buildJsonObject {
        put("ok", true)
        put("token", token)
        put(
            "device",
            buildJsonObject {
                put("id", "dev_0123456789ab")
                put("name", "测试机")
                put("fingerprint", pin())
                put("scope", "write")
            },
        )
    }.toString()

    private fun client(): PairingClient = PairingClient(panel, json, "pw-good")

    @Test
    fun `配对三步成功后返回设备凭据`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse(startBody()))
        server.enqueue(jsonResponse(completeBody()))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Success)
        val credentials = (result as PairingResult.Success).credentials
        assertEquals("p1", credentials.panelId)
        assertEquals("测试面板", credentials.panelName)
        assertEquals("测试机", credentials.deviceName)
        assertEquals(pin(), credentials.certSha256)
        assertEquals("dev_0123456789ab", credentials.deviceId)
        assertTrue(credentials.token.startsWith("mozd"))
        assertTrue(credentials.endpoint.endsWith("/api/device/channel"))
        assertTrue(!credentials.endpoint.contains("//api/device/channel"))

        val login = server.takeRequest()
        val start = server.takeRequest()
        val complete = server.takeRequest()
        assertEquals("POST", login.method)
        assertEquals("/api/session/login", login.path)
        assertTrue(login.body.readUtf8().contains("\"username\":\"admin\""))
        assertEquals("/api/pair/start", start.path)
        assertEquals("csrf-1", start.getHeader("X-Mozunitor-CSRF"))
        assertEquals("{}", start.body.readUtf8())
        assertEquals("/api/pair/complete", complete.path)
        val completeBody = complete.body.readUtf8()
        assertTrue(completeBody.contains("\"code\":\"ABCD2345\""))
        assertTrue(completeBody.contains("\"name\":\"测试机\""))
        assertTrue(completeBody.contains(pin()))
    }

    @Test
    fun `配对码过期返回 Forbidden`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse(startBody()))
        server.enqueue(
            jsonResponse(
                buildJsonObject { put("error", "配对码不正确或已过期") }.toString(),
                403,
            ),
        )

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.COMPLETE, failure.step)
        assertTrue(failure.error is ApiError.Forbidden)
        assertEquals("配对码不正确或已过期", (failure.error as ApiError.Forbidden).detail)
    }

    @Test
    fun `口令错误返回 Unauthorized`() = runBlocking {
        server.enqueue(
            jsonResponse(buildJsonObject { put("error", "用户名或口令错误") }.toString(), 401),
        )

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.LOGIN, failure.step)
        assertTrue(failure.error is ApiError.Unauthorized)
    }

    @Test
    fun `非 admin 会话被拒绝`() = runBlocking {
        server.enqueue(jsonResponse(loginBody(scope = "write")))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.LOGIN, failure.step)
        assertTrue(failure.error is ApiError.Forbidden)
        assertTrue((failure.error as ApiError.Forbidden).detail!!.contains("管理员"))
    }

    @Test
    fun `服务端指纹不匹配时返回 PinMismatch`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse(startBody(TlsFingerprint.pretty("0".repeat(64)))))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.START, failure.step)
        assertTrue(failure.error is ApiError.PinMismatch)
    }

    @Test
    fun `token 前缀不对时拒绝保存`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse(startBody()))
        server.enqueue(jsonResponse(completeBody(token = "not-a-device-token")))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.COMPLETE, failure.step)
        assertTrue(failure.error is ApiError.Server)
    }

    @Test
    fun `429 返回限流错误`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse("{}", 429))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.START, failure.step)
        val error = failure.error
        assertTrue(error is ApiError.Server)
        assertEquals(429, (error as ApiError.Server).code)
    }

    @Test
    fun `start 缺少指纹时报 PinMismatch`() = runBlocking {
        server.enqueue(jsonResponse(loginBody()))
        server.enqueue(jsonResponse(buildJsonObject { put("ok", true); put("code", "ABCD2345") }.toString()))

        val result = client().pair("测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.START, failure.step)
        assertTrue(failure.error is ApiError.PinMismatch)
    }
}
