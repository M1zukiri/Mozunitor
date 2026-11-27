package com.mozunitor.app.core.device

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeviceChannelClientTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var executor: LocalOpExecutor

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        executor = LocalOpExecutor(tmp.root, "dev_test000001", "测试机")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun credentials(): DeviceCredentials = DeviceCredentials(
        panelId = "p1",
        panelName = "测试面板",
        baseUrl = server.url("/").toString().trimEnd('/'),
        certSha256 = "0".repeat(64),
        deviceId = "dev_test000001",
        deviceName = "测试机",
        token = "mozd_test",
        createdAt = 0,
    )

    private fun client(): DeviceChannelClient = DeviceChannelClient(
        baseUrl = server.url("/").toString(),
        credentials = credentials(),
        executor = executor,
        http = OkHttpClient(),
    )

    private suspend fun collect(client: DeviceChannelClient, millis: Long): List<ChannelStatus> =
        coroutineScope {
            val seen = mutableListOf<ChannelStatus>()
            val job = launch(Dispatchers.IO) { client.run { seen += it } }
            delay(millis)
            job.cancelAndJoin()
            seen.toList()
        }

    private fun channelOf(request: okhttp3.mockwebserver.RecordedRequest): String {
        val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
        return body["channel"]!!.jsonPrimitive.content
    }

    @Test
    fun `429 按 Retry-After 退避后继续轮询`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "1")
                .setBody("""{"error":"请求过于频繁"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = collect(client(), 2_500)

        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(statuses.any { it.phase == ChannelPhase.POLLING })
        assertTrue(server.requestCount >= 2)
    }

    @Test
    fun `E_RECONNECT 换新通道后继续`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(409)
                .setBody("""{"ok":false,"code":"E_RECONNECT","message":"通道已重连"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = collect(client(), 2_500)

        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        val first = channelOf(server.takeRequest())
        val second = channelOf(server.takeRequest())
        assertTrue(first.isNotBlank())
        assertTrue("换通道后 channel 应变化：$first -> $second", first != second)
    }

    @Test
    fun `网络断开时退避并换通道重试`() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = collect(client(), 3_000)

        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(server.requestCount >= 2)
        val channels = statuses.map { it.channel }.filter { it.isNotBlank() }.distinct()
        assertTrue("断开后应换新通道，实际 $channels", channels.size >= 2)
    }

    @Test
    fun `成功领取空结果后保持轮询`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = collect(client(), 1_000)

        assertTrue(statuses.any { it.phase == ChannelPhase.POLLING })
        assertEquals(true, server.requestCount >= 2)
    }
}
