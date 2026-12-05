package com.mozunitor.app.core.device

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private fun fakeToken(): String =
        listOf("mozd", "0123456789abcdef".repeat(3)).joinToString("_")

    private fun completeBody(
        token: String = fakeToken(),
        deviceId: String = "dev_0123456789ab",
    ): String = buildJsonObject {
        put("ok", true)
        put("token", token)
        put(
            "device",
            buildJsonObject {
                put("id", deviceId)
                put("name", "测试机")
                put("fingerprint", pin())
                put("scope", "write")
            },
        )
    }.toString()

    private fun client(): PairingClient =
        PairingClient(panel, json, DeviceKeySource { DEVICE_KEY })

    @Test
    fun `配对请求带 device_key 且多次调用保持不变`() = runBlocking {
        val keys = DeviceKeySource { DEVICE_KEY }
        server.enqueue(jsonResponse(completeBody()))
        server.enqueue(jsonResponse(completeBody()))

        val client = PairingClient(panel, json, keys)
        client.pair("abcd2345", "测试机")
        client.pair("abcd2345", "测试机")

        val first = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        val second = json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(DEVICE_KEY, first.getValue("device_key").jsonPrimitive.content)
        assertEquals(first.getValue("device_key"), second.getValue("device_key"))
    }

    @Test
    fun `配对码换令牌成功并发出 complete 请求`() = runBlocking {
        server.enqueue(jsonResponse(completeBody()))

        val result = client().pair(" abcd2345 ", "测试机")

        assertTrue(result is PairingResult.Success)
        val credentials = (result as PairingResult.Success).credentials
        assertEquals("p1", credentials.panelId)
        assertEquals("测试面板", credentials.panelName)
        assertEquals("测试机", credentials.deviceName)
        assertEquals(pin(), credentials.certSha256)
        assertEquals("dev_0123456789ab", credentials.deviceId)
        assertTrue(credentials.token.startsWith("mozd_"))
        assertTrue(credentials.endpoint.endsWith("/api/device/channel"))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/pair/complete", request.path)
        assertNull(request.getHeader("X-Mozunitor-CSRF"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"code\":\"abcd2345\""))
        assertTrue(body.contains("\"name\":\"测试机\""))
        assertTrue(body.contains(pin()))
        assertTrue(!body.contains("password"))
    }

    @Test
    fun `配对码错误返回 Forbidden`() = runBlocking {
        server.enqueue(
            jsonResponse(
                buildJsonObject { put("error", "配对码不正确或已过期") }.toString(),
                403,
            ),
        )

        val result = client().pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertEquals(PairingStep.COMPLETE, failure.step)
        assertTrue(failure.error is ApiError.Forbidden)
        assertEquals("配对码不正确或已过期", (failure.error as ApiError.Forbidden).detail)
    }

    @Test
    fun `429 返回限流错误`() = runBlocking {
        server.enqueue(jsonResponse("{}", 429))

        val result = client().pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        val error = (result as PairingResult.Failure).error
        assertTrue(error is ApiError.Server)
        assertEquals(429, (error as ApiError.Server).code)
    }

    @Test
    fun `服务端证书与固定指纹不一致时返回 PinMismatch`() = runBlocking {
        val wrong = panel.copy(certSha256 = "0".repeat(64))

        val result = PairingClient(wrong, json, DeviceKeySource { DEVICE_KEY })
            .pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        val failure = result as PairingResult.Failure
        assertTrue(failure.error is ApiError.PinMismatch)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `token 前缀不对时拒绝保存`() = runBlocking {
        server.enqueue(jsonResponse(completeBody(token = "not-a-device-token")))

        val result = client().pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        assertTrue((result as PairingResult.Failure).error is ApiError.Server)
    }

    @Test
    fun `设备 ID 前缀不对时拒绝保存`() = runBlocking {
        server.enqueue(jsonResponse(completeBody(deviceId = "node_1")))

        val result = client().pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        assertTrue((result as PairingResult.Failure).error is ApiError.Server)
    }

    @Test
    fun `空配对码不发请求`() = runBlocking {
        val result = client().pair("   ", "测试机")

        assertTrue(result is PairingResult.Failure)
        val error = (result as PairingResult.Failure).error
        assertTrue(error is ApiError.Server)
        assertEquals(400, (error as ApiError.Server).code)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `响应缺少设备 ID 时拒绝保存`() = runBlocking {
        server.enqueue(
            jsonResponse(
                buildJsonObject {
                    put("ok", true)
                    put("token", fakeToken())
                    put("device", buildJsonObject { put("name", "测试机") })
                }.toString(),
            ),
        )

        val result = client().pair("abcd2345", "测试机")

        assertTrue(result is PairingResult.Failure)
        assertTrue((result as PairingResult.Failure).error is ApiError.Server)
    }

    private companion object {
        const val DEVICE_KEY = "0123456789abcdef0123456789abcdef"
    }
}
