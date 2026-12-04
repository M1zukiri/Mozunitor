package com.mozunitor.app.core.device

import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class DeviceBridgeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val held = HeldCertificate.Builder()
        .addSubjectAlternativeName("localhost")
        .build()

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

    private fun credentials(): DeviceCredentials = DeviceCredentials(
        panelId = "p1",
        panelName = "测试面板",
        baseUrl = server.url("/").toString().trimEnd('/'),
        certSha256 = TlsFingerprint.of(held.certificate),
        deviceId = "dev_test000001",
        deviceName = "测试机",
        token = "mozd_test",
        createdAt = 0,
    )

    private fun enqueueEmpty(count: Int) {
        repeat(count) { server.enqueue(MockResponse().setResponseCode(200).setBody("{}")) }
    }

    private suspend fun awaitPhase(bridge: DeviceBridge, phase: ChannelPhase, millis: Long = 3_000) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline && bridge.status.value.phase != phase) {
            delay(50)
        }
    }

    private suspend fun awaitTrue(millis: Long = 3_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < deadline && !condition()) {
            delay(50)
        }
    }

    private fun store(): DeviceTokenStore = DeviceTokenStore(
        json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
    )

    @Test
    fun `stop 幂等并清空活动通道`() = runBlocking {
        enqueueEmpty(4)
        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, store = null)

        bridge.start(credentials())
        assertEquals("dev_test000001", bridge.active.value?.deviceId)

        bridge.stop()
        assertNull(bridge.active.value)
        assertEquals(ChannelPhase.STOPPED, bridge.status.value.phase)

        bridge.stop()
        assertNull(bridge.active.value)
        assertEquals(ChannelPhase.STOPPED, bridge.status.value.phase)
    }

    @Test
    fun `重复 start 同一设备不重建通道`() = runBlocking {
        enqueueEmpty(20)
        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, store = null)
        val credentials = credentials()

        bridge.start(credentials)
        awaitPhase(bridge, ChannelPhase.POLLING)
        val channel = bridge.status.value.channel

        bridge.start(credentials)
        delay(400)

        assertEquals(credentials.deviceId, bridge.active.value?.deviceId)
        assertEquals(channel, bridge.status.value.channel)
        bridge.stop()
    }

    @Test
    fun `stop 后可以再次启动`() = runBlocking {
        enqueueEmpty(10)
        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, store = null)
        val credentials = credentials()

        bridge.start(credentials)
        bridge.stop()
        bridge.start(credentials)
        assertEquals(credentials.deviceId, bridge.active.value?.deviceId)
        bridge.stop()
        assertNull(bridge.active.value)
    }

    @Test
    fun `通道 401 删除本地令牌且只删一次`() = runBlocking {
        val tokenStore = store()
        val credentials = credentials()
        tokenStore.save(credentials)
        val savedVersion = tokenStore.version.value
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401).setBody("""{"error":"设备令牌已失效"}""")
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(credentials)

        awaitTrue { tokenStore.list().isEmpty() }
        assertTrue(tokenStore.list().isEmpty())
        delay(400)
        assertTrue("重复 401 不应再次删除", tokenStore.list().isEmpty())
        assertEquals(savedVersion + 1, tokenStore.version.value)
        assertNull(bridge.active.value)
        assertEquals(listOf(credentials.deviceId), bridge.rejected.value.map { it.deviceId })
        assertEquals(credentials.token, bridge.rejected.value.single().token)
        bridge.clearRejected(credentials.panelId, credentials.deviceId)
        assertTrue(bridge.rejected.value.isEmpty())
    }

    @Test
    fun `通道 403 E_DEVICE 删除本地令牌`() = runBlocking {
        val tokenStore = store()
        val credentials = credentials()
        tokenStore.save(credentials)
        val savedVersion = tokenStore.version.value
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":"设备令牌与设备不匹配","code":"E_DEVICE"}""")
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(credentials)

        awaitTrue { tokenStore.list().isEmpty() }
        assertTrue(tokenStore.list().isEmpty())
        assertEquals(savedVersion + 1, tokenStore.version.value)
        assertNull(bridge.active.value)
        assertEquals(credentials.deviceId, bridge.rejected.value.single().deviceId)
    }

    @Test
    fun `通道普通 403 不删本地令牌`() = runBlocking {
        val tokenStore = store()
        val credentials = credentials()
        tokenStore.save(credentials)
        val savedVersion = tokenStore.version.value
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(403).setBody("""{"error":"设备已被禁用"}""")
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(credentials)
        awaitPhase(bridge, ChannelPhase.RETRYING)

        assertEquals(1, tokenStore.list().size)
        assertEquals(savedVersion, tokenStore.version.value)
        assertTrue(bridge.rejected.value.isEmpty())
        assertEquals(credentials.deviceId, bridge.active.value?.deviceId)
        assertEquals("设备已被禁用", bridge.status.value.lastError)
        assertTrue(!bridge.status.value.tokenRejected)
        bridge.stop()
    }

    @Test
    fun `旧通道 401 不删除重新配对的新令牌`() = runBlocking {
        val tokenStore = store()
        val old = credentials()
        tokenStore.save(old)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("{}")
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(old)
        awaitPhase(bridge, ChannelPhase.POLLING)

        val fresh = old.copy(token = "mozd_new", createdAt = 123L)
        tokenStore.save(fresh)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401).setBody("""{"error":"设备令牌已失效"}""")
        }

        awaitTrue(5_000) { bridge.active.value == null && bridge.rejected.value.isNotEmpty() }

        assertEquals(listOf(fresh.token), tokenStore.list().map { it.token })
        assertEquals(fresh.deviceId, bridge.rejected.value.single().deviceId)
    }

    @Test
    fun `网络错误不删本地令牌`() = runBlocking {
        val tokenStore = store()
        val credentials = credentials()
        tokenStore.save(credentials)
        val savedVersion = tokenStore.version.value
        val calls = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.incrementAndGet() == 1) {
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
                } else {
                    MockResponse().setResponseCode(200).setBody("{}")
                }
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(credentials)
        awaitPhase(bridge, ChannelPhase.RETRYING)
        delay(300)

        assertEquals(1, tokenStore.list().size)
        assertEquals(savedVersion, tokenStore.version.value)
        assertTrue(bridge.rejected.value.isEmpty())
        bridge.stop()
    }

    @Test
    fun `429 不删本地令牌`() = runBlocking {
        val tokenStore = store()
        val credentials = credentials()
        tokenStore.save(credentials)
        val savedVersion = tokenStore.version.value
        val calls = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(429)
                        .addHeader("Retry-After", "5")
                        .setBody("""{"error":"请求过于频繁"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody("{}")
                }
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(credentials)
        awaitPhase(bridge, ChannelPhase.RETRYING)

        assertEquals(1, tokenStore.list().size)
        assertEquals(savedVersion, tokenStore.version.value)
        assertTrue(bridge.rejected.value.isEmpty())
        bridge.stop()
    }

    @Test
    fun `restart 未配对时是空操作`() {
        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, store = null)

        bridge.restart()

        assertNull(bridge.active.value)
        assertEquals(ChannelPhase.IDLE, bridge.status.value.phase)
    }

    @Test
    fun `未配对时 restart 之后 start 清空删除记忆`() = runBlocking {
        enqueueEmpty(20)
        val tombstones = TombstoneStore(tmp.newFolder(".sync"))
        tombstones.record("old.txt", 1_800_000_000L, 1)
        val bridge = DeviceBridge(
            provideShareBackend = { FileShareBackend(tmp.root) },
            store = null,
            tombstones = tombstones,
        )

        bridge.restart()
        assertEquals(1, tombstones.page(0.0, 0, 10).total)

        bridge.start(credentials())
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && tombstones.page(0.0, 0, 10).total != 0) {
            delay(50)
        }
        assertEquals(0, tombstones.page(0.0, 0, 10).total)
        bridge.stop()
    }

    @Test
    fun `restart 后旧通道 401 不删除重新配对的新令牌`() = runBlocking {
        val tokenStore = store()
        val old = credentials()
        tokenStore.save(old)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(200).setBody("{}")
        }

        val bridge = DeviceBridge({ FileShareBackend(tmp.root) }, tokenStore)
        bridge.start(old)
        awaitPhase(bridge, ChannelPhase.POLLING)

        val fresh = old.copy(token = "mozd_new", createdAt = 123L)
        tokenStore.save(fresh)
        bridge.restart()
        awaitPhase(bridge, ChannelPhase.POLLING)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(401).setBody("""{"error":"设备令牌已失效"}""")
        }

        awaitTrue(5_000) { bridge.active.value == null && bridge.rejected.value.isNotEmpty() }

        assertEquals(listOf(fresh.token), tokenStore.list().map { it.token })
        assertEquals(fresh.deviceId, bridge.rejected.value.single().deviceId)
    }
}
