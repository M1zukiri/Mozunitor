package com.mozunitor.app.core.device

import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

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

    @Test
    fun `stop 幂等并清空活动通道`() = runBlocking {
        enqueueEmpty(4)
        val bridge = DeviceBridge(tmp.root, store = null)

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
        val bridge = DeviceBridge(tmp.root, store = null)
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
        val bridge = DeviceBridge(tmp.root, store = null)
        val credentials = credentials()

        bridge.start(credentials)
        bridge.stop()
        bridge.start(credentials)
        assertEquals(credentials.deviceId, bridge.active.value?.deviceId)
        bridge.stop()
        assertNull(bridge.active.value)
    }
}
