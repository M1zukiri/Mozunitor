package com.mozunitor.app.feature.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryVisibilityTest {

    @Test
    fun `列表类页面显示设备桥按钮`() {
        listOf("panels", "overview/{panelId}", "overview/panel-1", "settings", "sync").forEach {
            assertTrue(it, EntryVisibility.allows(it))
        }
    }

    @Test
    fun `沉浸页面隐藏设备桥按钮`() {
        listOf("login/{panelId}", "links/{panelId}", "ops/{panelId}/{serviceId}").forEach {
            assertFalse(it, EntryVisibility.allows(it))
        }
    }

    @Test
    fun `路由未就绪时隐藏`() {
        assertFalse(EntryVisibility.allows(null))
    }

    @Test
    fun `未知路由隐藏`() {
        assertFalse(EntryVisibility.allows("unknown"))
        assertFalse(EntryVisibility.allows("overview"))
    }
}
