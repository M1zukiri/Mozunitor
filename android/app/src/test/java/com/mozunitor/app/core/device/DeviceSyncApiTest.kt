package com.mozunitor.app.core.device

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceSyncApiTest {

    private lateinit var server: MockWebServer
    private lateinit var api: DeviceSyncApi

    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        api = DeviceSyncApi(
            baseUrl = server.url("/").toString().trimEnd('/'),
            token = TOKEN,
            http = OkHttpClient(),
            json = json,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `GET 同步快照带令牌并解析任务`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"device":{"id":"dev_1","name":"手机"},"tasks":[
                  {"id":"t1","name":"项目","enabled":true,"state":"transferring","mode":"both",
                   "local_path":"/sdcard/Mozunitor","remote_path":"",
                   "stats":{"files":3,"bytes_in":10,"bytes_out":20,"conflicts":1,"deletes":2},
                   "progress":{"running":true,"phase":"up","done":1,"total":4,"bytes":100,"speed_bps":2048.5},
                   "waiting_reason":"","next_try":0.0}
                ]}
                """.trimIndent(),
            ),
        )

        val result = api.sync()

        val snapshot = (result as DeviceResult.Ok).value
        assertEquals("手机", snapshot.device.name)
        val task = snapshot.tasks.single()
        assertEquals("t1", task.id)
        assertEquals("/sdcard/Mozunitor", task.localPath)
        assertEquals("", task.remotePath)
        assertEquals(10L, task.stats.bytesIn)
        assertEquals(2048.5, task.progress?.speedBps)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/device/sync", request.path)
        assertEquals("Bearer $TOKEN", request.getHeader("Authorization"))
    }

    @Test
    fun `POST 操作发送 op 与 id 并解析返回任务`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"ok":true,"tasks":[{"id":"t1","enabled":false,"state":"paused"}]}""",
            ),
        )

        val result = api.operate(SyncOp.PAUSE, "t1")

        val tasks = (result as DeviceResult.Ok).value
        assertEquals(false, tasks.single().enabled)
        assertEquals("paused", tasks.single().state)
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/device/sync", request.path)
        assertEquals("Bearer $TOKEN", request.getHeader("Authorization"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = request.body.readUtf8()
        assertTrue(body.contains("\"op\":\"pause\""))
        assertTrue(body.contains("\"id\":\"t1\""))
    }

    @Test
    fun `GET 冲突列表解析截断标记`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {"ok":true,"conflicts":[
                  {"task_id":"t1","path":"a.txt","local":"a (1).txt","remote":"a.txt",
                   "kept":"both","at":"2026-11-27T10:00:00Z"}
                ],"truncated":true}
                """.trimIndent(),
            ),
        )

        val result = api.conflicts()

        val snapshot = (result as DeviceResult.Ok).value
        assertTrue(snapshot.truncated)
        assertEquals("a.txt", snapshot.conflicts.single().path)
        assertEquals("both", snapshot.conflicts.single().kept)
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/api/device/conflicts", request.path)
    }

    @Test
    fun `认证与存在性错误映射`() = runTest {
        val cases = listOf(
            401 to DeviceApiError.Unauthorized,
            403 to DeviceApiError.Forbidden,
            404 to DeviceApiError.NotFound,
            409 to DeviceApiError.Conflict,
        )
        for ((code, expected) in cases) {
            server.enqueue(
                MockResponse().setResponseCode(code).setBody("""{"ok":false,"error":"x"}"""),
            )
            assertEquals(DeviceResult.Failed(expected), api.sync())
        }
    }

    @Test
    fun `429 优先用响应体的 retry_after`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(429).setBody(
                """{"ok":false,"error":"请求过于频繁","code":"E_LIMIT","retry_after":1.7}""",
            ),
        )

        assertEquals(DeviceResult.Failed(DeviceApiError.RateLimited(2)), api.conflicts())
    }

    @Test
    fun `429 无响应体时用 Retry-After 头`() = runTest {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "3"))

        assertEquals(DeviceResult.Failed(DeviceApiError.RateLimited(3)), api.conflicts())
    }

    @Test
    fun `400 保留服务端原因`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(400).setBody(
                """{"ok":false,"error":"任务已暂停，请先继续同步"}""",
            ),
        )

        assertEquals(
            DeviceResult.Failed(DeviceApiError.BadRequest("任务已暂停，请先继续同步")),
            api.operate(SyncOp.RUN, "t1"),
        )
    }

    @Test
    fun `400 空响应体使用默认文案`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400))

        assertEquals(
            DeviceResult.Failed(DeviceApiError.BadRequest("请求被拒绝")),
            api.operate(SyncOp.RUN, "t1"),
        )
    }

    @Test
    fun `500 带上状态码与服务端原因`() = runTest {
        server.enqueue(
            MockResponse().setResponseCode(500).setBody("""{"ok":false,"error":"遍历失败"}"""),
        )

        assertEquals(DeviceResult.Failed(DeviceApiError.Server(500, "遍历失败")), api.sync())
    }

    @Test
    fun `无法解析的响应标记 Malformed`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))

        assertEquals(DeviceResult.Failed(DeviceApiError.Malformed), api.sync())
    }

    @Test
    fun `连接失败标记网络错误`() = runTest {
        val offline = DeviceSyncApi(
            baseUrl = "http://127.0.0.1:1",
            token = TOKEN,
            http = OkHttpClient(),
            json = json,
        )

        val result = offline.sync()

        val error = (result as DeviceResult.Failed).error
        assertTrue(error is DeviceApiError.Network)
    }

    private companion object {
        const val TOKEN = "mozd_111111111111111111111111111111111111111111111111"
    }
}
