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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** [PanelHttpClient.getJson] 的读入口行为；写入口属于后续单元。 */
class PanelHttpClientReadTest {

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

    private fun panel() = PanelConfig(
        id = "p1",
        name = "测试面板",
        baseUrl = server.url("/").toString().trimEnd('/'),
        username = "m1",
        certSha256 = fingerprint,
    )

    private fun loginSuccess() = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .addHeader("Set-Cookie", "mozu_session=abc; Path=/; HttpOnly; SameSite=Strict")
        .setBody(
            """{"ok":true,"scope":"admin","csrf":"csrf-1",""" +
                """"node":{"id":"n1","name":"M1"},""" +
                """"account":{"exists":true,"created":1730000000.5,"rotated":0.0,"username_len":3},""" +
                """"version":"1.3.13"}""",
        )

    @Test
    fun `读取状态返回响应体并携带会话 Cookie`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"node":{"id":"d3","name":"D3-Live"},"groups":[]}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val body = client.getJson("/api/state").getOrNull()

        assertEquals("""{"node":{"id":"d3","name":"D3-Live"},"groups":[]}""", body)
        server.takeRequest(1, TimeUnit.SECONDS)
        val recorded = server.takeRequest(1, TimeUnit.SECONDS)
        assertEquals("/api/state", recorded?.path)
        assertEquals("GET", recorded?.method)
        assertEquals("application/json", recorded?.getHeader("Accept"))
        assertTrue(recorded?.getHeader("Cookie")?.contains("mozu_session=abc") == true)
    }

    @Test
    fun `读取遇到 401 清会话并返回 Unauthorized`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(401)
                .setBody("""{"error":"会话已失效"}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val failure = client.getJson("/api/state").exceptionOrNull()

        val httpFailure = failure as PanelHttpClient.HttpFailure
        assertEquals(ApiError.Unauthorized, httpFailure.error)
        assertEquals(SessionState.LoggedOut, client.session.value)
    }

    @Test
    fun `读取遇到 403 保留服务端原因且不清会话`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(403)
                .setBody("""{"error":"只读账号不能读取该节点"}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val failure = client.getJson("/api/state").exceptionOrNull()

        val httpFailure = failure as PanelHttpClient.HttpFailure
        assertEquals(ApiError.Forbidden("只读账号不能读取该节点"), httpFailure.error)
        assertEquals("权限不足：只读账号不能读取该节点", httpFailure.message)
        assertTrue(client.session.value is SessionState.LoggedIn)
    }

    @Test
    fun `读取遇到 409 归类为重启锁`() = runBlocking {
        server.enqueue(loginSuccess())
        server.enqueue(
            MockResponse().setResponseCode(409)
                .setBody("""{"error":"restart locked"}"""),
        )
        val client = PanelHttpClient(panel(), json)
        client.login("m1", "pw-good")

        val failure = client.getJson("/api/state").exceptionOrNull()

        assertEquals(ApiError.RestartLocked("restart locked"), (failure as PanelHttpClient.HttpFailure).error)
        assertTrue(client.session.value is SessionState.LoggedIn)
    }
}
