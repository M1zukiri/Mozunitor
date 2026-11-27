package com.mozunitor.app.feature.ops

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OpsViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val json = Json { ignoreUnknownKeys = true }
    private val panel = PanelConfig(
        id = "p1",
        name = "D3",
        baseUrl = "https://192.0.2.10:8443",
        certSha256 = "a".repeat(64),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `加载状态与历史`() = runTest {
        val paths = mutableListOf<String>()
        val viewModel = viewModel(fetch = defaultFetch(paths))

        assertTrue(viewModel.ui.value.loading)
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertFalse(ui.loading)
        assertFalse(ui.refreshing)
        assertTrue(ui.loaded)
        assertEquals("演示一", ui.service?.name)
        assertEquals("exe", ui.service?.restartKind)
        assertTrue(ui.service?.stoppable == true)
        assertNull(ui.error)
        assertFalse(ui.historyLoading)
        assertNull(ui.historyError)
        assertTrue(ui.history.single() is OpsSection.Table)
        assertEquals(listOf("/api/state", "/api/history?id=demo1"), paths)
    }

    @Test
    fun `停止需确认，取消不发请求，确认只发一次`() = runTest {
        val submits = mutableListOf<Pair<String, String>>()
        val viewModel = viewModel(submit = { path, body ->
            submits += path to body
            Result.success(STOP_OK)
        })
        advanceUntilIdle()

        viewModel.requestStop()
        assertEquals(OpsConfirm.STOP, viewModel.ui.value.confirm)
        assertTrue(submits.isEmpty())

        viewModel.cancelConfirm()
        assertNull(viewModel.ui.value.confirm)
        assertTrue(submits.isEmpty())

        viewModel.requestStop()
        viewModel.confirm()
        advanceUntilIdle()

        assertEquals(1, submits.size)
        assertEquals("/api/stop", submits[0].first)
        assertEquals("""{"id":"demo1"}""", submits[0].second)
        assertNull(viewModel.ui.value.confirm)
        assertNull(viewModel.ui.value.running)
        assertNotNull(viewModel.ui.value.result)
        assertTrue(viewModel.ui.value.result!!.ok)
        assertEquals("停止", viewModel.ui.value.result!!.title)
    }

    @Test
    fun `重启确认后请求 restart 接口`() = runTest {
        val submits = mutableListOf<String>()
        val viewModel = viewModel(submit = { path, _ ->
            submits += path
            Result.success(STOP_OK)
        })
        advanceUntilIdle()

        viewModel.requestRestart()
        viewModel.confirm()
        advanceUntilIdle()

        assertEquals(listOf("/api/restart"), submits)
    }

    @Test
    fun `stoppable 与 restart_kind 缺失时不弹确认也不发请求`() = runTest {
        val submits = mutableListOf<String>()
        val viewModel = viewModel(
            state = STATE_DISABLED,
            submit = { path, _ ->
                submits += path
                Result.success(STOP_OK)
            },
        )
        advanceUntilIdle()

        viewModel.requestStop()
        assertNull(viewModel.ui.value.confirm)
        assertEquals("该服务未声明停止方式", viewModel.ui.value.actionError)

        viewModel.requestRestart()
        assertNull(viewModel.ui.value.confirm)
        assertEquals("该服务未声明重启方式", viewModel.ui.value.actionError)
        assertTrue(submits.isEmpty())
    }

    @Test
    fun `409 显示重启锁并阻止重复提交`() = runTest {
        var submits = 0
        val viewModel = viewModel(submit = { _, _ ->
            submits += 1
            Result.failure(PanelHttpClient.HttpFailure(ApiError.RestartLocked()))
        })
        advanceUntilIdle()

        viewModel.requestRestart()
        viewModel.confirm()
        advanceUntilIdle()

        assertTrue(viewModel.ui.value.locked)
        assertFalse(viewModel.ui.value.sessionExpired)
        assertEquals("服务正忙（重启锁未释放），请稍后重试", viewModel.ui.value.actionError)
        assertEquals(1, submits)

        viewModel.requestRestart()
        advanceUntilIdle()
        assertEquals(1, submits)
        assertNull(viewModel.ui.value.confirm)
    }

    @Test
    fun `403 显示权限不足且不跳登录`() = runTest {
        val viewModel = viewModel(submit = { _, _ ->
            Result.failure(PanelHttpClient.HttpFailure(ApiError.Forbidden("只读账号")))
        })
        advanceUntilIdle()

        viewModel.requestStop()
        viewModel.confirm()
        advanceUntilIdle()

        assertFalse(viewModel.ui.value.sessionExpired)
        assertNull(viewModel.ui.value.running)
        assertEquals("权限不足：只读账号", viewModel.ui.value.actionError)
    }

    @Test
    fun `401 标记会话失效`() = runTest {
        val viewModel = viewModel(submit = { _, _ ->
            Result.failure(PanelHttpClient.HttpFailure(ApiError.Unauthorized))
        })
        advanceUntilIdle()

        viewModel.requestStop()
        viewModel.confirm()
        advanceUntilIdle()

        assertTrue(viewModel.ui.value.sessionExpired)
        assertNull(viewModel.ui.value.running)
        assertEquals("登录已失效，请重新登录", viewModel.ui.value.actionError)
    }

    @Test
    fun `自定义 action 提交声明字段`() = runTest {
        val submits = mutableListOf<Pair<String, String>>()
        val viewModel = viewModel(submit = { path, body ->
            submits += path to body
            Result.success(ACTION_OK)
        })
        advanceUntilIdle()

        viewModel.requestOp("set_note")
        assertNotNull(viewModel.ui.value.form)
        assertEquals(mapOf("note" to "", "count" to ""), viewModel.ui.value.form!!.values)

        viewModel.updateField("note", "hello")
        viewModel.updateField("count", "2")
        viewModel.submitForm()
        advanceUntilIdle()

        assertEquals(1, submits.size)
        assertEquals("/api/op?id=demo1&op=set_note", submits[0].first)
        val body = json.parseToJsonElement(submits[0].second).jsonObject
        assertEquals("hello", body["note"]!!.jsonPrimitive.content)
        assertEquals(2, body["count"]!!.jsonPrimitive.int)
        assertNull(viewModel.ui.value.form)
        assertNotNull(viewModel.ui.value.result)
        assertEquals("写入备注", viewModel.ui.value.result!!.title)
    }

    @Test
    fun `空字段不拦截且不进入提交体`() = runTest {
        val submits = mutableListOf<String>()
        val viewModel = viewModel(submit = { _, body ->
            submits += body
            Result.success(ACTION_OK)
        })
        advanceUntilIdle()

        viewModel.requestOp("set_note")
        viewModel.submitForm()
        advanceUntilIdle()

        assertEquals(1, submits.size)
        assertTrue(json.parseToJsonElement(submits.single()).jsonObject.isEmpty())
        assertNull(viewModel.ui.value.form)
        assertNotNull(viewModel.ui.value.result)
    }

    @Test
    fun `run 操作固定字段覆盖表单值`() = runTest {
        val submits = mutableListOf<Pair<String, String>>()
        val viewModel = viewModel(
            state = STATE_RUN,
            submit = { path, body ->
                submits += path to body
                Result.success("""{"started":true,"steps":[]}""")
            },
        )
        advanceUntilIdle()

        viewModel.requestOp("model_restart")
        viewModel.updateField("q", "form")
        viewModel.updateField("n", "7")
        viewModel.submitForm()
        advanceUntilIdle()

        assertEquals(1, submits.size)
        assertEquals("/api/op?id=demo1&op=model_restart", submits[0].first)
        val body = json.parseToJsonElement(submits[0].second).jsonObject
        assertEquals("fixed", body["q"]!!.jsonPrimitive.content)
        assertEquals(1, body["n"]!!.jsonPrimitive.int)
    }

    @Test
    fun `view 操作 GET sections 并展示面板`() = runTest {
        val paths = mutableListOf<String>()
        val viewModel = viewModel(fetch = defaultFetch(paths))
        advanceUntilIdle()

        viewModel.requestOp("status")
        advanceUntilIdle()

        assertEquals("/api/op?id=demo1&op=status", paths.last())
        val pane = viewModel.ui.value.pane
        assertNotNull(pane)
        assertEquals("查看状态", pane!!.title)
        assertEquals("运行中", (pane.sections.single() as OpsSection.Text).text)
    }

    @Test
    fun `历史 401 标记会话失效`() = runTest {
        val viewModel = viewModel(fetch = { path ->
            if (path.startsWith("/api/history")) {
                Result.failure(PanelHttpClient.HttpFailure(ApiError.Unauthorized))
            } else {
                Result.success(STATE)
            }
        })
        advanceUntilIdle()

        assertTrue(viewModel.ui.value.sessionExpired)
        assertEquals("登录已失效，请重新登录", viewModel.ui.value.error)
        assertFalse(viewModel.ui.value.historyLoading)
    }

    @Test
    fun `历史不是合法格式时提示解析失败`() = runTest {
        val viewModel = viewModel(fetch = { path ->
            if (path.startsWith("/api/history")) Result.success("not-json") else Result.success(STATE)
        })
        advanceUntilIdle()

        assertEquals("操作历史格式无法解析", viewModel.ui.value.historyError)
        assertFalse(viewModel.ui.value.sessionExpired)
        assertTrue(viewModel.ui.value.history.isEmpty())
    }

    @Test
    fun `刷新失败保留旧服务并显示错误`() = runTest {
        var stateCalls = 0
        val viewModel = viewModel(fetch = { path ->
            if (path.startsWith("/api/history")) {
                Result.success(HISTORY)
            } else {
                stateCalls += 1
                if (stateCalls == 1) {
                    Result.success(STATE)
                } else {
                    Result.failure(PanelHttpClient.HttpFailure(ApiError.Network("连接超时")))
                }
            }
        })
        advanceUntilIdle()
        assertNotNull(viewModel.ui.value.service)

        viewModel.refresh()
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertNotNull(ui.service)
        assertEquals("连接超时", ui.error)
        assertFalse(ui.refreshing)
    }

    @Test
    fun `服务不存在时进入缺失态`() = runTest {
        val viewModel = viewModel(state = """{"groups":[{"id":"main","items":[]}]}""")
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertTrue(ui.loaded)
        assertNull(ui.service)
        assertEquals("服务不存在或已被删除", ui.error)
    }

    @Test
    fun `只读会话不能打开写操作表单`() = runTest {
        var submits = 0
        val viewModel = viewModel(
            scope = "read",
            submit = { _, _ ->
                submits += 1
                Result.success(ACTION_OK)
            },
        )
        advanceUntilIdle()

        viewModel.requestOp("set_note")

        assertNull(viewModel.ui.value.form)
        assertEquals("权限不足", viewModel.ui.value.actionError)
        assertEquals(0, submits)
    }

    @Test
    fun `面板状态不是合法 JSON 时提示解析失败`() = runTest {
        val viewModel = viewModel(state = "not-json")
        advanceUntilIdle()

        assertFalse(viewModel.ui.value.loaded)
        assertNull(viewModel.ui.value.service)
        assertEquals("面板状态格式无法解析", viewModel.ui.value.error)
    }

    @Test
    fun `停止失败后 running 清空并可再次操作`() = runTest {
        val viewModel = viewModel(submit = { _, _ ->
            Result.failure(PanelHttpClient.HttpFailure(ApiError.Network("连接超时")))
        })
        advanceUntilIdle()

        viewModel.requestStop()
        viewModel.confirm()
        advanceUntilIdle()

        assertNull(viewModel.ui.value.running)
        assertFalse(viewModel.ui.value.locked)
        assertEquals("连接超时", viewModel.ui.value.actionError)
    }

    @Test
    fun `操作完成时正在刷新则排队再拉一次状态`() = runTest {
        val gate = CompletableDeferred<Unit>()
        var stateCalls = 0
        val paths = mutableListOf<String>()
        val viewModel = viewModel(
            fetch = { path ->
                paths += path
                if (path.startsWith("/api/history")) {
                    Result.success(HISTORY)
                } else {
                    stateCalls += 1
                    if (stateCalls == 2) gate.await()
                    Result.success(STATE)
                }
            },
        )
        advanceUntilIdle()
        viewModel.refresh()
        assertTrue(viewModel.ui.value.refreshing)

        viewModel.requestRestart()
        viewModel.confirm()
        advanceUntilIdle()
        assertEquals(2, paths.count { it == "/api/state" })

        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(3, paths.count { it == "/api/state" })
        assertNull(viewModel.ui.value.running)
        assertNotNull(viewModel.ui.value.result)
    }

    private fun defaultFetch(paths: MutableList<String>): suspend (String) -> Result<String> = { path ->
        paths += path
        when {
            path.startsWith("/api/history") -> Result.success(HISTORY)
            path.startsWith("/api/op?") -> Result.success(OP_VIEW)
            else -> Result.success(STATE)
        }
    }

    private fun viewModel(
        scope: String = "admin",
        state: String = STATE,
        fetch: suspend (String) -> Result<String> = { path ->
            when {
                path.startsWith("/api/history") -> Result.success(HISTORY)
                path.startsWith("/api/op?") -> Result.success(OP_VIEW)
                else -> Result.success(state)
            }
        },
        submit: suspend (String, String) -> Result<String> = { _, _ -> Result.success(STOP_OK) },
    ) = OpsViewModel(
        panel = panel,
        serviceId = "demo1",
        json = json,
        scope = scope,
        fetch = fetch,
        submit = submit,
    )

    private companion object {
        val STATE = """
            {"groups": [{"id": "main", "title": "主要服务", "items": [{
              "id": "demo1",
              "name": "演示一",
              "status": "up",
              "restart_kind": "exe",
              "stoppable": true,
              "ops": [
                {"id": "status", "name": "查看状态", "kind": "view"},
                {"id": "set_note", "name": "写入备注", "kind": "action", "fields": [
                  {"name": "note", "label": "备注", "type": "string"},
                  {"name": "count", "label": "数量", "type": "int"}
                ]}
              ]
            }]}]}
        """.trimIndent()

        val STATE_DISABLED = """
            {"groups": [{"id": "main", "items": [{
              "id": "demo1",
              "name": "演示一",
              "status": "up",
              "restart_kind": "",
              "stoppable": false,
              "ops": []
            }]}]}
        """.trimIndent()

        val STATE_RUN = """
            {"groups": [{"id": "main", "items": [{
              "id": "demo1",
              "name": "演示一",
              "status": "up",
              "restart_kind": "exe",
              "stoppable": true,
              "ops": [{
                "id": "model_restart",
                "name": "重启模型",
                "kind": "run",
                "endpoint": "/api/model",
                "body": {"q": "fixed", "n": 1},
                "fields": [
                  {"name": "q", "label": "查询", "type": "string"},
                  {"name": "n", "label": "数量", "type": "int"}
                ]
              }]
            }]}]}
        """.trimIndent()

        val HISTORY = """
            {"id": "demo1", "sections": [{
              "kind": "table",
              "title": "最近 1 次",
              "cols": ["时间", "动作", "结果", "耗时"],
              "rows": [{"cells": ["18:00", "stop", {"t": "成功", "hot": true}, "1.2s"]}]
            }]}
        """.trimIndent()

        val OP_VIEW = """
            {"id": "demo1", "op": "status", "sections": [
              {"kind": "text", "title": "详情", "text": "运行中", "mono": false}
            ]}
        """.trimIndent()

        val STOP_OK = """
            {"id": "demo1", "name": "演示一", "action": "stop", "ok": true,
             "steps": [{"t": "执行", "msg": "已停止"}], "elapsed_s": 1.5,
             "freed_mb": 12.0, "at": "2026-11-27T10:00:00"}
        """.trimIndent()

        val ACTION_OK = """
            {"ok": true, "id": "demo1", "applied": ["note"],
             "sections": [{"kind": "kv", "rows": [{"label": "字段", "value": "note"}]}]}
        """.trimIndent()
    }
}
