package com.mozunitor.app.core.network

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.SessionState
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
import java.util.concurrent.TimeUnit

class PanelHttpClientTest {

    private val held = HeldCertificate.Builder()
        .addSubjectAlternativeName("localhost")
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        val handshake = HandshakeCertificates.Builder().heldCertificate(held).build()
        server = MockWebServer()
        server.useHttps(handshake.sslSocketFactory(), false)
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val fingerprint: String get() = TlsFingerprint.of(held.certificate)

    private fun panel(pin: String = fingerprint, baseUrl: String? = null) = PanelConfig(
        id = "p1",
        name = "测试面板",
        baseUrl = baseUrl ?: server.url("/").toString().trimEnd('/'),
        username = "m1",
        certSha256 = pin,
    )

    private fun loginSuccess(scope: String = "admin") = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .addHeader("Set-Cookie", "mozu_session=abc; Path=/; HttpOnly; SameSite=Strict")
        .setBody(
            """{"ok":true,"scope":"$scope","csrf":"csrf-1",""" +
                """"node":{"id":"n1","name":"M1"},""" +
                """"account":{"exists":true,"created":1730000000.5,"rotated":0.0,"username_len":3},""" +
                """"version":"1.3.13"}""",
        )

    @Test
    fun `登录成功保存 csrf 与会话状态`() = runBlocking {
        server.enqueue(loginSuccess())
        val client = PanelHttpClient(panel(), json)

        val error = client.login("m1", "pw-good")

        assertNull(error)
        val state = client.session.value as SessionState.LoggedIn
        assertEquals("csrf-1", state.csrf)
        assertEquals("admin", state.scope)
        val recorded = server.takeRequest()
        assertEquals("/api/session/login", recorded.path)
        assertTrue(recorded.body.readUtf8().contains("pw-good"))
    }

    @Test
    fun `注销请求带 CSRF 头并携带会话 Cookie`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val error = client.logout()

        assertNull(error)
        server.takeRequest(1, TimeUnit.SECONDS)
        val logout = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals("/api/session/logout", logout.path)
        assertEquals("csrf-1", logout.getHeader("X-Mozunitor-CSRF"))
        assertTrue(logout.getHeader("Cookie")?.contains("mozu_session=abc") == true)
        assertEquals(SessionState.LoggedOut, client.session.value)
    }

    @Test
    fun `错误口令返回 Unauthorized`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":"用户名或口令错误"}"""),
        )
        val client = PanelHttpClient(panel(), json)

        val error = client.login("m1", "bad")

        assertEquals(ApiError.Unauthorized, error)
        assertEquals(SessionState.Error(ApiError.Unauthorized), client.session.value)
    }

    @Test
    fun `空口令登录发出请求并接受只读会话`() = runBlocking {
        server.enqueue(loginSuccess(scope = "read"))
        val client = PanelHttpClient(panel(), json)

        val error = client.login("m1", "")

        assertNull(error)
        val state = client.session.value as SessionState.LoggedIn
        assertEquals("read", state.scope)
        val recorded = server.takeRequest()
        assertTrue(recorded.body.readUtf8().contains("\"password\":\"\""))
    }

    @Test
    fun `空用户名本地拒绝且不发请求`() = runBlocking {
        val client = PanelHttpClient(panel(), json)

        val error = client.login("  ", "")

        assertEquals(ApiError.Unauthorized, error)
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `指纹不匹配时阻断握手`() = runBlocking {
        val client = PanelHttpClient(panel(pin = "0".repeat(64)), json)

        val error = client.login("m1", "pw-good")

        assertEquals(ApiError.PinMismatch, error)
        assertTrue(client.session.value is SessionState.Error)
        // 请求不应到达应用层
        assertNull(server.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `服务端上报指纹一致时通过`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"network":{"tls_fingerprint":"$fingerprint"},"version":"1.3.13"}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        assertNull(client.verifyServerPin())
        assertTrue(client.session.value is SessionState.LoggedIn)
    }

    @Test
    fun `服务端上报指纹不一致时清会话并阻断`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"network":{"tls_fingerprint":"${"ab".repeat(32)}"}}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        assertEquals(ApiError.PinMismatch, client.verifyServerPin())
        assertEquals(SessionState.Error(ApiError.PinMismatch), client.session.value)
    }

    @Test
    fun `安全接口缺少指纹时按服务端错误处理`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"network":{"enabled":true},"version":"1.3.13"}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val error = client.verifyServerPin()
        assertTrue(error is ApiError.Server)
        assertTrue(client.session.value is SessionState.Error)
    }

    @Test
    fun `只读账号无法读取安全接口时以首连指纹为准`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"error":"权限不足"}"""))
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        assertNull(client.verifyServerPin())
    }

    @Test
    fun `两个面板的 Cookie 不互相携带`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(loginSuccess())
        val first = PanelHttpClient(panel(), json)
        val second = PanelHttpClient(panel(), json)

        first.login("m1", "pw-good")
        second.login("m1", "pw-good")

        val firstRequest = server.takeRequest(1, TimeUnit.SECONDS)!!
        val secondRequest = server.takeRequest(1, TimeUnit.SECONDS)!!
        assertNull(firstRequest.getHeader("Cookie"))
        // 同一主机不同面板各自的 Jar 不能把前一个面板的会话带过去
        assertNull(secondRequest.getHeader("Cookie"))
    }
}
