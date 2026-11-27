package com.mozunitor.app.feature.overview

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.network.PanelHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverviewViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `加载成功后按服务端分组顺序渲染并过滤空分组`() = runTest {
        val viewModel = OverviewViewModel(json) { Result.success(TWO_GROUPS) }

        assertTrue(viewModel.ui.value.loading)
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertFalse(ui.loading)
        assertNull(ui.error)
        assertEquals(listOf("本地", "边缘"), ui.groups.map { it.title })
        assertEquals(listOf("a", "b", "c"), ui.groups.flatMap { it.items }.map { it.id })
        assertFalse(ui.isEmpty)
    }

    @Test
    fun `服务列表为空时进入空态`() = runTest {
        val viewModel = OverviewViewModel(json) { Result.success(EMPTY_GROUPS) }
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertTrue(ui.isEmpty)
        assertTrue(ui.groups.isEmpty())
        assertNull(ui.error)
    }

    @Test
    fun `401 清会话标记并提示重新登录`() = runTest {
        val viewModel = OverviewViewModel(json) {
            Result.failure(PanelHttpClient.HttpFailure(ApiError.Unauthorized))
        }
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertTrue(ui.sessionExpired)
        assertNull(ui.state)
        assertEquals("登录已失效，请重新登录", ui.error)
    }

    @Test
    fun `403 保留服务端原因且不跳登录`() = runTest {
        val viewModel = OverviewViewModel(json) {
            Result.failure(PanelHttpClient.HttpFailure(ApiError.Forbidden("只读账号")))
        }
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertFalse(ui.sessionExpired)
        assertEquals("权限不足：只读账号", ui.error)
    }

    @Test
    fun `409 显示重启锁提示`() = runTest {
        val viewModel = OverviewViewModel(json) {
            Result.failure(PanelHttpClient.HttpFailure(ApiError.RestartLocked()))
        }
        advanceUntilIdle()

        assertEquals("服务正忙（重启锁未释放），请稍后重试", viewModel.ui.value.error)
    }

    @Test
    fun `刷新失败保留旧内容而再次刷新成功后清除错误`() = runTest {
        var calls = 0
        val viewModel = OverviewViewModel(json) {
            calls += 1
            when (calls) {
                1 -> Result.success(TWO_GROUPS)
                2 -> Result.failure(PanelHttpClient.HttpFailure(ApiError.Network("连接超时")))
                else -> Result.success(TWO_GROUPS)
            }
        }
        advanceUntilIdle()
        assertNotNull(viewModel.ui.value.state)

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals("连接超时", viewModel.ui.value.error)
        assertNotNull(viewModel.ui.value.state)

        viewModel.refresh()
        assertTrue(viewModel.ui.value.refreshing)
        assertNull(viewModel.ui.value.error)
        advanceUntilIdle()

        val ui = viewModel.ui.value
        assertFalse(ui.refreshing)
        assertNull(ui.error)
        assertEquals(2, ui.groups.size)
    }

    @Test
    fun `响应体不是合法状态时提示解析失败`() = runTest {
        val viewModel = OverviewViewModel(json) { Result.success("not-json") }
        advanceUntilIdle()

        assertNull(viewModel.ui.value.state)
        assertEquals("面板状态格式无法解析", viewModel.ui.value.error)
    }

    private companion object {
        val TWO_GROUPS = """
            {
              "node": {"id": "d3", "name": "D3-Live"},
              "summary": {"up": 2, "down": 0, "total": 2, "deps_broken": 0},
              "groups": [
                {"id": "local", "title": "本地", "items": [
                  {"id": "a", "name": "A", "status": "up"},
                  {"id": "b", "name": "B", "status": "up"}
                ]},
                {"id": "empty", "title": "空组", "items": []},
                {"id": "edge", "title": "边缘", "items": [
                  {"id": "c", "name": "C", "status": "down"}
                ]}
              ]
            }
        """.trimIndent()

        val EMPTY_GROUPS = """
            {
              "node": {"id": "d3", "name": "D3-Live"},
              "summary": {"up": 0, "down": 0, "total": 0, "deps_broken": 0},
              "groups": [{"id": "local", "title": "本地", "items": []}]
            }
        """.trimIndent()
    }
}
