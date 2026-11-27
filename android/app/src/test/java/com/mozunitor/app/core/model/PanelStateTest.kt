package com.mozunitor.app.core.model

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelStateTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `完整状态解析节点摘要与分组`() {
        val state = json.decodeFromString(PanelState.serializer(), FULL_STATE)

        assertEquals("D3-Live", state.node?.name)
        assertEquals("d3", state.node?.id)
        assertEquals(1, state.summary?.up)
        assertEquals(1, state.summary?.down)
        assertEquals(2, state.summary?.total)
        assertEquals("2026-11-27T07:00:00Z", state.serverTime)
        assertEquals(3600L, state.uptimeSeconds)
        assertEquals(listOf("本地", "远端"), state.groups.map { it.title })

        val up = state.groups[0].items[0]
        assertEquals("demo1", up.id)
        assertEquals("演示一", up.name)
        assertEquals(ServiceHealth.UP, up.health)
        assertEquals(12.5, up.latencyMs)
        assertEquals(1, up.ops.size)
        assertEquals(1, up.needs.size)
        assertTrue(up.serviceInterface?.valid == true)

        val down = state.groups[1].items[0]
        assertEquals(ServiceHealth.DOWN, down.health)
        assertEquals("端口无响应", down.detail)
        assertEquals(listOf("demo1"), down.depsBroken)
        assertEquals(1795764523.38, down.since)
    }

    @Test
    fun `顶层缺字段时使用默认值`() {
        val state = json.decodeFromString(PanelState.serializer(), "{}")

        assertNull(state.node)
        assertNull(state.summary)
        assertTrue(state.groups.isEmpty())
        assertEquals("", state.serverTime)
        assertEquals(0L, state.uptimeSeconds)
    }

    @Test
    fun `服务项缺字段时使用默认值`() {
        val item = json.decodeFromString(ServiceItem.serializer(), """{"id":"demo1"}""")

        assertEquals("demo1", item.id)
        assertEquals("", item.name)
        assertEquals("unknown", item.status)
        assertEquals(ServiceHealth.UNKNOWN, item.health)
        assertNull(item.latencyMs)
        assertNull(item.since)
        assertTrue(item.ops.isEmpty())
        assertTrue(item.needs.isEmpty())
        assertTrue(item.depsBroken.isEmpty())
    }

    @Test
    fun `未知 status 归为 UNKNOWN`() {
        val item = json.decodeFromString(ServiceItem.serializer(), """{"id":"x","status":"degraded"}""")

        assertEquals(ServiceHealth.UNKNOWN, item.health)
    }

    @Test
    fun `status 大小写与空白不影响判定`() {
        fun healthOf(status: String): ServiceHealth =
            json.decodeFromString(ServiceItem.serializer(), """{"id":"x","status":"$status"}""").health

        assertEquals(ServiceHealth.UP, healthOf(" UP "))
        assertEquals(ServiceHealth.DOWN, healthOf("Down"))
        assertEquals(ServiceHealth.UNKNOWN, healthOf(""))
    }

    private companion object {
        val FULL_STATE = """
            {
              "node": {"id": "d3", "name": "D3-Live"},
              "summary": {"up": 1, "down": 1, "total": 2, "deps_broken": 0, "by_tier": {"core": 2}},
              "groups": [
                {
                  "id": "local",
                  "title": "本地",
                  "items": [
                    {
                      "id": "demo1",
                      "name": "演示一",
                      "group": "local",
                      "tier": "core",
                      "status": "up",
                      "latency_ms": 12.5,
                      "detail": "",
                      "since": 1795764000.0,
                      "restart_kind": "none",
                      "stoppable": true,
                      "ops": [{"id": "usage", "label": "用法", "kind": "view"}],
                      "interface": {"declared": true, "valid": true, "errors": []},
                      "needs": [{"id": "net", "label": "网络", "status": "up"}],
                      "deps_broken": [],
                      "unexpected_field": 1
                    }
                  ]
                },
                {
                  "id": "remote",
                  "title": "远端",
                  "items": [
                    {
                      "id": "demo2",
                      "name": "演示二",
                      "group": "remote",
                      "tier": "core",
                      "status": "down",
                      "latency_ms": 2023.0,
                      "detail": "端口无响应",
                      "since": 1795764523.38,
                      "deps_broken": ["demo1"]
                    }
                  ]
                }
              ],
              "server_time": "2026-11-27T07:00:00Z",
              "uptime_s": 3600,
              "peers": [],
              "mesh": {},
              "restarts": {}
            }
        """.trimIndent()
    }
}
