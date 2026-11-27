package com.mozunitor.app.feature.sync

import com.mozunitor.app.R
import com.mozunitor.app.core.device.ConflictSnapshot
import com.mozunitor.app.core.device.DeviceApiError
import com.mozunitor.app.core.device.DeviceCredentials
import com.mozunitor.app.core.device.DeviceResult
import com.mozunitor.app.core.device.SyncApi
import com.mozunitor.app.core.device.SyncConflict
import com.mozunitor.app.core.device.SyncDevice
import com.mozunitor.app.core.device.SyncOp
import com.mozunitor.app.core.device.SyncSnapshot
import com.mozunitor.app.core.device.SyncTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun credentialsOf(
        deviceId: String = "dev_1",
        name: String = "手机",
        token: String = "mozd_${"1".repeat(48)}",
    ) = DeviceCredentials(
        panelId = "p1",
        panelName = "D3",
        baseUrl = "https://127.0.0.1:18543",
        certSha256 = "ab".repeat(32),
        deviceId = deviceId,
        deviceName = name,
        token = token,
        createdAt = 1L,
    )

    private fun task(
        id: String = "t1",
        enabled: Boolean = true,
        state: String = "idle",
    ) = SyncTask(
        id = id,
        name = "任务 $id",
        enabled = enabled,
        state = state,
        mode = "both",
        localPath = "/sdcard/Mozunitor",
    )

    private fun snapshot(vararg tasks: SyncTask, name: String = "手机") =
        SyncSnapshot(device = SyncDevice("dev_1", name), tasks = tasks.toList())

    private fun viewModel(
        api: SyncApi,
        credentials: () -> List<DeviceCredentials> = { listOf(credentialsOf()) },
        onTokenInvalid: (DeviceCredentials) -> Unit = {},
        pollIntervalMs: Long = 1_000L,
    ) = SyncViewModel(
        loadCredentials = credentials,
        apiFor = { api },
        onTokenInvalid = onTokenInvalid,
        io = dispatcher,
        pollIntervalMs = pollIntervalMs,
    )

    private fun viewModel(
        apiFor: (DeviceCredentials) -> SyncApi,
        credentials: () -> List<DeviceCredentials>,
    ) = SyncViewModel(
        loadCredentials = credentials,
        apiFor = apiFor,
        onTokenInvalid = {},
        io = dispatcher,
        pollIntervalMs = 1_000L,
    )

    @Test
    fun `页面可见时加载任务与设备名`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("a"), task("b")))
        }
        val viewModel = viewModel(api)

        viewModel.onVisible()
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.loaded)
        assertFalse(ui.loading)
        assertFalse(ui.refreshing)
        assertFalse(ui.offline)
        assertNull(ui.error)
        assertEquals("手机", ui.deviceName)
        assertEquals(listOf("a", "b"), ui.tasks.map { it.id })
        assertEquals("p1/dev_1", ui.selectedKey)
        assertEquals(1, api.syncCalls)
        viewModel.onHidden()
    }

    @Test
    fun `已配对但无任务时进入空列表状态`() = runTest {
        val api = FakeApi()
        val viewModel = viewModel(api)

        viewModel.onVisible()
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.loaded)
        assertTrue(ui.tasks.isEmpty())
        assertFalse(ui.devices.isEmpty())
        viewModel.onHidden()
    }

    @Test
    fun `网络错误标记通道未连接`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Failed(DeviceApiError.Network("connect timed out"))
        }
        val viewModel = viewModel(api)

        viewModel.onVisible()
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.offline)
        assertFalse(ui.loaded)
        assertEquals(SyncMessage.Res(R.string.sync_channel_down), ui.error)
        viewModel.onHidden()
    }

    @Test
    fun `静默轮询失败不覆盖已有任务`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("a")))
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        api.syncResult = DeviceResult.Failed(DeviceApiError.Network("掉线"))
        advanceTimeBy(1_000)
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.loaded)
        assertEquals(listOf("a"), ui.tasks.map { it.id })
        assertNull(ui.error)
        assertTrue(ui.offline)
        viewModel.onHidden()
    }

    @Test
    fun `401 清掉该设备令牌并标记失效`() = runTest {
        val removed = mutableListOf<DeviceCredentials>()
        val api = FakeApi().apply {
            syncResult = DeviceResult.Failed(DeviceApiError.Unauthorized)
        }
        val viewModel = viewModel(api, onTokenInvalid = { removed += it })

        viewModel.onVisible()
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.tokenExpired)
        assertTrue(ui.devices.isEmpty())
        assertNull(ui.selected)
        assertTrue(ui.tasks.isEmpty())
        assertEquals(1, removed.size)
        assertEquals("dev_1", removed.single().deviceId)
        assertEquals(1, api.closeCalls)
        assertEquals(SyncMessage.Res(R.string.sync_token_invalid), ui.error)
        viewModel.onHidden()
    }

    @Test
    fun `请求进行中忽略再次操作`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("t1")))
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        api.operateGate = gate
        api.operateResult = DeviceResult.Ok(listOf(task("t1", enabled = false, state = "paused")))
        val target = viewModel.ui.value.tasks.single()

        viewModel.operate(SyncAction.PAUSE, target)
        runCurrent()
        assertTrue(viewModel.ui.value.busy)
        assertEquals("t1", viewModel.ui.value.pendingTaskId)

        viewModel.operate(SyncAction.RESUME, target)
        runCurrent()
        assertEquals(1, api.operations.size)

        gate.complete(Unit)
        runCurrent()

        val ui = viewModel.ui.value
        assertFalse(ui.busy)
        assertFalse(ui.tasks.single().enabled)
        assertEquals(SyncMessage.Res(R.string.sync_pause_requested), ui.notice)
        viewModel.onHidden()
    }

    @Test
    fun `操作冲突显示任务正在运行`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("t1")))
            operateResult = DeviceResult.Failed(DeviceApiError.Conflict)
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        viewModel.operate(SyncAction.RUN, viewModel.ui.value.tasks.single())
        runCurrent()

        assertEquals(SyncMessage.Res(R.string.sync_task_running), viewModel.ui.value.error)
        assertEquals("", viewModel.ui.value.pendingTaskId)
        assertFalse(viewModel.ui.value.busy)
        viewModel.onHidden()
    }

    @Test
    fun `操作 404 提示刷新`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("t1")))
            operateResult = DeviceResult.Failed(DeviceApiError.NotFound)
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        viewModel.operate(SyncAction.PAUSE, viewModel.ui.value.tasks.single())
        runCurrent()

        assertEquals(SyncMessage.Res(R.string.sync_task_missing), viewModel.ui.value.error)
        viewModel.onHidden()
    }

    @Test
    fun `轮询只在页面可见时进行`() = runTest {
        val api = FakeApi()
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()
        assertEquals(1, api.syncCalls)

        advanceTimeBy(1_000)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(3, api.syncCalls)

        viewModel.onHidden()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(3, api.syncCalls)
    }

    @Test
    fun `轮询在途时隐藏页面不会卡住后续加载`() = runTest {
        val api = FakeApi().apply { syncResult = DeviceResult.Ok(snapshot(task("a"))) }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()
        assertEquals(1, api.syncCalls)

        val gate = CompletableDeferred<Unit>()
        api.syncGate = gate
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(2, api.syncCalls)

        viewModel.onHidden()
        runCurrent()

        api.syncGate = null
        api.syncResult = DeviceResult.Ok(snapshot(task("b")))
        viewModel.onVisible()
        runCurrent()

        assertEquals(3, api.syncCalls)
        assertEquals(listOf("b"), viewModel.ui.value.tasks.map { it.id })
        assertTrue(viewModel.ui.value.loaded)
        viewModel.onHidden()
    }

    @Test
    fun `静默轮询不清掉操作成功的提示`() = runTest {
        val api = FakeApi().apply { syncResult = DeviceResult.Ok(snapshot(task("a"))) }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        api.operateResult = DeviceResult.Ok(listOf(task("a", enabled = false, state = "paused")))
        viewModel.operate(SyncAction.PAUSE, viewModel.ui.value.tasks.single())
        runCurrent()
        assertEquals(SyncMessage.Res(R.string.sync_pause_requested), viewModel.ui.value.notice)

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(SyncMessage.Res(R.string.sync_pause_requested), viewModel.ui.value.notice)

        viewModel.refresh()
        runCurrent()
        assertNull(viewModel.ui.value.notice)
        viewModel.onHidden()
    }

    @Test
    fun `同一设备复用客户端换令牌后重建`() = runTest {
        val created = mutableListOf<FakeApi>()
        var devices = listOf(credentialsOf())
        val viewModel = viewModel(
            apiFor = { FakeApi().also { created += it } },
            credentials = { devices },
        )
        viewModel.onVisible()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(1, created.size)

        devices = listOf(credentialsOf(token = "mozd_${"2".repeat(48)}"))
        viewModel.retry()
        runCurrent()

        assertEquals(2, created.size)
        assertEquals(1, created[0].closeCalls)
        viewModel.onHidden()
    }

    @Test
    fun `切设备后旧请求晚到不覆盖新设备`() = runTest {
        val api = FakeApi().apply {
            syncResult = DeviceResult.Ok(snapshot(task("new")))
        }
        api.syncQueue.addLast(DeviceResult.Ok(snapshot(task("old"))))
        val devices = listOf(credentialsOf("dev_1"), credentialsOf("dev_2"))
        val viewModel = viewModel(api, credentials = { devices })

        val gate = CompletableDeferred<Unit>()
        api.syncGate = gate
        viewModel.onVisible()
        runCurrent()
        assertEquals("p1/dev_1", viewModel.ui.value.selectedKey)

        viewModel.selectDevice("p1/dev_2")
        runCurrent()
        assertEquals("p1/dev_2", viewModel.ui.value.selectedKey)
        assertEquals(listOf("new"), viewModel.ui.value.tasks.map { it.id })

        gate.complete(Unit)
        runCurrent()
        assertEquals("p1/dev_2", viewModel.ui.value.selectedKey)
        assertEquals(listOf("new"), viewModel.ui.value.tasks.map { it.id })
        viewModel.onHidden()
    }

    @Test
    fun `冲突标签首次加载并倒序排列`() = runTest {
        val older = SyncConflict("t1", "a.txt", "l1", "r1", "both", "2026-11-27T10:00:00Z")
        val newer = SyncConflict("t1", "b.txt", "l2", "r2", "both", "2026-11-27T11:00:00Z")
        val api = FakeApi().apply {
            conflictsResult = DeviceResult.Ok(ConflictSnapshot(listOf(older, newer), truncated = true))
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()

        viewModel.selectTab(SyncTab.CONFLICTS)
        runCurrent()

        val ui = viewModel.ui.value
        assertTrue(ui.conflictsLoaded)
        assertEquals(listOf("b.txt", "a.txt"), ui.conflicts.map { it.path })
        assertTrue(ui.truncated)
        assertEquals(1, api.conflictsCalls)

        viewModel.selectTab(SyncTab.TASKS)
        viewModel.selectTab(SyncTab.CONFLICTS)
        runCurrent()
        assertEquals(1, api.conflictsCalls)
        viewModel.onHidden()
    }

    @Test
    fun `手动刷新冲突遇到 429 显示限流文案`() = runTest {
        val api = FakeApi().apply {
            conflictsResult = DeviceResult.Ok(
                ConflictSnapshot(listOf(SyncConflict("t1", "a.txt", "l", "r", "both", "2026-11-27T10:00:00Z"))),
            )
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()
        viewModel.selectTab(SyncTab.CONFLICTS)
        runCurrent()

        api.conflictsResult = DeviceResult.Failed(DeviceApiError.RateLimited(2))
        viewModel.refresh()
        runCurrent()

        val ui = viewModel.ui.value
        assertEquals(
            SyncMessage.ResArg(R.string.sync_rate_limited, listOf("2")),
            ui.conflictsError,
        )
        assertEquals(1, ui.conflicts.size)
        viewModel.onHidden()
    }

    @Test
    fun `静默轮询撞 429 保留旧冲突且不弹错误`() = runTest {
        val api = FakeApi().apply {
            conflictsResult = DeviceResult.Ok(
                ConflictSnapshot(listOf(SyncConflict("t1", "a.txt", "l", "r", "both", "2026-11-27T10:00:00Z"))),
            )
        }
        val viewModel = viewModel(api)
        viewModel.onVisible()
        runCurrent()
        viewModel.selectTab(SyncTab.CONFLICTS)
        runCurrent()

        api.conflictsResult = DeviceResult.Failed(DeviceApiError.RateLimited(2))
        advanceTimeBy(1_000)
        runCurrent()

        val ui = viewModel.ui.value
        assertNull(ui.conflictsError)
        assertEquals(1, ui.conflicts.size)
        viewModel.onHidden()
    }

    @Test
    fun `切换设备读取对应设备的数据`() = runTest {
        val first = FakeApi().apply { syncResult = DeviceResult.Ok(snapshot(task("a"))) }
        val second = FakeApi().apply {
            syncResult = DeviceResult.Ok(
                SyncSnapshot(SyncDevice("dev_2", "平板"), listOf(task("b"))),
            )
        }
        val devices = listOf(credentialsOf(), credentialsOf(deviceId = "dev_2", name = "平板"))
        val viewModel = viewModel(
            apiFor = { if (it.deviceId == "dev_2") second else first },
            credentials = { devices },
        )
        viewModel.onVisible()
        runCurrent()
        assertEquals(listOf("a"), viewModel.ui.value.tasks.map { it.id })

        viewModel.selectDevice("p1/dev_2")
        runCurrent()

        val ui = viewModel.ui.value
        assertEquals("dev_2", ui.selected?.deviceId)
        assertEquals(listOf("b"), ui.tasks.map { it.id })
        assertEquals("平板", ui.deviceName)
        assertEquals(1, second.syncCalls)
        viewModel.onHidden()
    }

    @Test
    fun `retry 重新读取令牌并加载`() = runTest {
        var devices = emptyList<DeviceCredentials>()
        val api = FakeApi().apply { syncResult = DeviceResult.Ok(snapshot(task("a"))) }
        val viewModel = viewModel(api, credentials = { devices })

        viewModel.onVisible()
        runCurrent()
        assertTrue(viewModel.ui.value.devices.isEmpty())
        assertEquals(0, api.syncCalls)

        devices = listOf(credentialsOf())
        viewModel.retry()
        runCurrent()

        assertTrue(viewModel.ui.value.loaded)
        assertEquals(listOf("a"), viewModel.ui.value.tasks.map { it.id })
        assertEquals(1, api.syncCalls)
        viewModel.onHidden()
    }

    private class FakeApi : SyncApi {
        var syncResult: DeviceResult<SyncSnapshot> = DeviceResult.Ok(SyncSnapshot())
        var operateResult: DeviceResult<List<SyncTask>> = DeviceResult.Ok(emptyList())
        var conflictsResult: DeviceResult<ConflictSnapshot> = DeviceResult.Ok(ConflictSnapshot())
        var operateGate: CompletableDeferred<Unit>? = null
        var syncGate: CompletableDeferred<Unit>? = null
        var syncCalls = 0
        var conflictsCalls = 0
        var closeCalls = 0
        val syncQueue = ArrayDeque<DeviceResult<SyncSnapshot>>()
        val operations = mutableListOf<Pair<SyncOp, String>>()

        override suspend fun sync(): DeviceResult<SyncSnapshot> {
            syncCalls++
            val result = if (syncQueue.isNotEmpty()) syncQueue.removeFirst() else syncResult
            val gate = syncGate
            syncGate = null
            gate?.await()
            return result
        }

        override suspend fun operate(op: SyncOp, taskId: String): DeviceResult<List<SyncTask>> {
            operations += op to taskId
            operateGate?.await()
            return operateResult
        }

        override suspend fun conflicts(): DeviceResult<ConflictSnapshot> {
            conflictsCalls++
            return conflictsResult
        }

        override fun close() {
            closeCalls++
        }
    }
}
