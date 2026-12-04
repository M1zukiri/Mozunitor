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
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    /** 退避不真等：把时长记下来，循环照跑。 */
    private fun fastClient(pauses: MutableList<Long>? = null): DeviceChannelClient = DeviceChannelClient(
        baseUrl = server.url("/").toString(),
        credentials = credentials(),
        executor = executor,
        http = OkHttpClient(),
        pause = { pauses?.add(it) },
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
    fun `429 按 Retry-After 退避一秒后继续轮询`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "1")
                .setBody("""{"error":"请求过于频繁"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = mutableListOf<ChannelStatus>()
        val job = launch(Dispatchers.IO) { client().run { statuses += it } }
        val first = server.takeRequest(5, TimeUnit.SECONDS)
        val sentAt = System.currentTimeMillis()
        val second = server.takeRequest(5, TimeUnit.SECONDS)
        val gap = System.currentTimeMillis() - sentAt
        job.cancelAndJoin()

        assertNotNull(first)
        assertNotNull(second)
        assertTrue("429 后应等待约 1 秒再领取，实测 ${gap}ms", gap >= 800)
        assertEquals("/api/device/channel", second!!.path)
        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(statuses.none { it.tokenRejected })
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
        assertTrue(statuses.none { it.tokenRejected })
        val channels = statuses.map { it.channel }.filter { it.isNotBlank() }.distinct()
        assertTrue("断开后应换新通道，实际 $channels", channels.size >= 2)
    }

    @Test
    fun `401 终止轮询并标记令牌失效`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(401).setBody("""{"error":"设备令牌已失效"}"""),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

        val statuses = collect(client(), 1_000)

        val failed = statuses.lastOrNull { it.phase == ChannelPhase.FAILED }
        assertNotNull(failed)
        assertTrue(failed!!.tokenRejected)
        assertEquals("设备令牌已失效", failed.lastError)
        assertTrue(statuses.none { it.phase == ChannelPhase.STOPPED })
    }

    @Test
    fun `回报 401 终止轮询并标记令牌失效`() = runBlocking {
        val dispatched = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (dispatched.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"op":{"id":"0123456789abcdef","method":"hello","params":{}}}""")
                } else {
                    MockResponse().setResponseCode(401).setBody("""{"error":"设备令牌已失效"}""")
                }
        }

        val statuses = collect(client(), 2_000)

        val failed = statuses.lastOrNull { it.phase == ChannelPhase.FAILED }
        assertNotNull(failed)
        assertTrue(failed!!.tokenRejected)
    }

    @Test
    fun `403 只重试不删令牌`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(403).setBody("""{"error":"设备已被禁用"}""")
        }

        val statuses = collect(fastClient(), 600)

        assertTrue("应持续重试，实际请求 ${server.requestCount}", server.requestCount >= 3)
        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(statuses.none { it.tokenRejected })
        assertTrue(statuses.none { it.phase == ChannelPhase.FAILED })
        assertEquals("设备已被禁用", statuses.lastOrNull { it.phase == ChannelPhase.RETRYING }!!.lastError)
    }

    @Test
    fun `403 E_DEVICE 终止轮询并标记令牌失效`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse()
                .setResponseCode(403)
                .setBody("""{"error":"设备令牌与设备不匹配","code":"E_DEVICE"}""")
        }

        val statuses = collect(fastClient(), 600)

        val failed = statuses.lastOrNull { it.phase == ChannelPhase.FAILED }
        assertNotNull(failed)
        assertTrue(failed!!.tokenRejected)
        assertEquals("设备令牌与设备不匹配", failed.lastError)
        assertTrue("E_DEVICE 不应重试", statuses.none { it.phase == ChannelPhase.RETRYING })
    }

    @Test
    fun `回报 403 不删令牌`() = runBlocking {
        val dispatched = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (dispatched.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"op":{"id":"0123456789abcdef","method":"hello","params":{}}}""")
                } else {
                    MockResponse().setResponseCode(403).setBody("""{"error":"设备已被禁用"}""")
                }
        }

        val statuses = collect(fastClient(), 2_000)

        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(statuses.none { it.tokenRejected })
        assertTrue(statuses.none { it.phase == ChannelPhase.FAILED })
        assertTrue("应尝试回报，实际 ${statuses.map { it.lastReportMillis }}", statuses.any { it.lastReportMillis > 0 })
    }

    @Test
    fun `回报 403 E_DEVICE 终止轮询并标记令牌失效`() = runBlocking {
        val dispatched = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (dispatched.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"op":{"id":"0123456789abcdef","method":"hello","params":{}}}""")
                } else {
                    MockResponse()
                        .setResponseCode(403)
                        .setBody("""{"error":"设备令牌与设备不匹配","code":"E_DEVICE"}""")
                }
        }

        val statuses = collect(client(), 2_000)

        val failed = statuses.lastOrNull { it.phase == ChannelPhase.FAILED }
        assertNotNull(failed)
        assertTrue(failed!!.tokenRejected)
    }

    @Test
    fun `429 按服务端 Retry-After 退避三百秒`() = runBlocking {
        val dispatched = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (dispatched.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(429)
                        .addHeader("Retry-After", "300")
                        .setBody("""{"error":"请求过于频繁","code":"E_LIMIT"}""")
                } else {
                    MockResponse().setResponseCode(200).setBody("{}")
                }
        }

        val pauses = mutableListOf<Long>()
        val statuses = collect(fastClient(pauses), 600)

        assertTrue("应记下 300 秒退避，实际 $pauses", pauses.contains(300_000L))
        assertTrue(statuses.any { it.phase == ChannelPhase.RETRYING })
        assertTrue(statuses.none { it.tokenRejected })
    }

    @Test
    fun `成功领取空结果后保持轮询`() = runBlocking {
        val gate = CountDownLatch(1)
        val dispatched = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (dispatched.incrementAndGet() >= 3) gate.await(2, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("{}")
            }
        }

        val job = launch(Dispatchers.IO) { client().run { } }
        delay(500)
        assertEquals(3, server.requestCount)
        gate.countDown()
        job.cancelAndJoin()
    }
}
