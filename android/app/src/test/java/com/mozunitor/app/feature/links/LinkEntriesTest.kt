package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkEntriesTest {

    private val panel = PanelUrl.parse("https://192.0.2.10:8443").getOrThrow()

    private fun op(kind: String, name: String, url: String) = buildJsonObject {
        put("id", name)
        put("kind", kind)
        put("name", name)
        put("url", url)
    }

    private fun state(vararg items: LinksItem) = LinksState(
        groups = listOf(LinksGroup(id = "main", title = "主要服务", items = items.toList())),
    )

    @Test
    fun `link 操作按转发端口改写`() {
        val item = LinksItem(
            id = "demo1",
            name = "演示一",
            fwdPort = 18443,
            ops = listOf(op("link", "打开首页", "https://127.0.0.1:18543/")),
        )
        val sections = LinkEntries.sections(state(item), panel)

        assertEquals(1, sections.size)
        assertEquals("main", sections[0].id)
        assertEquals("主要服务", sections[0].title)
        val service = sections[0].services.single()
        assertEquals("demo1", service.id)
        assertEquals("演示一", service.name)
        assertEquals(
            listOf(LinkEntry("打开首页", "https://192.0.2.10:18443/")),
            service.entries,
        )
    }

    @Test
    fun `没有转发端口时地址保持原样`() {
        val item = LinksItem(
            id = "demo1",
            name = "演示一",
            ops = listOf(op("link", "打开首页", "https://127.0.0.1:18543/")),
        )
        val entry = LinkEntries.sections(state(item), panel).single().services.single().entries.single()
        assertEquals("https://127.0.0.1:18543/", entry.url)
    }

    @Test
    fun `没有 link 操作时回退到 access url`() {
        val item = LinksItem(
            id = "demo-web",
            name = "网页",
            access = LinksAccess(
                kind = "url",
                url = "http://127.0.0.1:18096/",
                label = "打开网页",
            ),
        )
        val entry = LinkEntries.sections(state(item), panel).single().services.single().entries.single()
        assertEquals("打开网页", entry.label)
        assertEquals("http://127.0.0.1:18096/", entry.url)
    }

    @Test
    fun `access 回退同样按转发端口改写`() {
        val item = LinksItem(
            id = "demo-web",
            name = "网页",
            fwdPort = 18443,
            access = LinksAccess(kind = "url", url = "http://127.0.0.1:18096/", label = ""),
        )
        val entry = LinkEntries.sections(state(item), panel).single().services.single().entries.single()
        assertEquals("打开", entry.label)
        assertEquals("https://192.0.2.10:18443/", entry.url)
    }

    @Test
    fun `非 link 操作与非法 scheme 不产生入口但服务仍占位`() {
        val item = LinksItem(
            id = "demo2",
            name = "演示二",
            ops = listOf(
                op("exec", "重启", "https://192.0.2.10/run"),
                op("link", "脚本", "javascript:alert(1)"),
                op("link", "文件", "file:///sdcard/x"),
            ),
        )
        val service = LinkEntries.sections(state(item), panel).single().services.single()
        assertEquals("demo2", service.id)
        assertTrue(service.entries.isEmpty())
    }

    @Test
    fun `access 的 kind 不是 url 时忽略但服务仍占位`() {
        val item = LinksItem(
            id = "demo3",
            name = "演示三",
            access = LinksAccess(kind = "exec", url = "https://192.0.2.10/run", label = "运行"),
        )
        val service = LinkEntries.sections(state(item), panel).single().services.single()
        assertEquals("demo3", service.id)
        assertTrue(service.entries.isEmpty())
    }

    @Test
    fun `重复地址只保留一个入口`() {
        val item = LinksItem(
            id = "demo1",
            name = "演示一",
            ops = listOf(
                op("link", "打开首页", "https://127.0.0.1:18543/"),
                op("link", "再次打开", "https://127.0.0.1:18543/"),
            ),
        )
        val entries = LinkEntries.sections(state(item), panel).single().services.single().entries
        assertEquals(1, entries.size)
        assertEquals("打开首页", entries.single().label)
    }

    @Test
    fun `多个入口保持声明顺序并回退文案`() {
        val item = LinksItem(
            id = "demo1",
            name = "",
            ops = listOf(
                buildJsonObject {
                    put("kind", "link")
                    put("url", "https://192.0.2.10/a")
                },
                buildJsonObject {
                    put("kind", "link")
                    put("name", "健康检查")
                    put("url", "https://192.0.2.10/health")
                },
            ),
        )
        val service = LinkEntries.sections(state(item), panel).single().services.single()
        assertEquals("demo1", service.name)
        assertEquals(listOf("打开", "健康检查"), service.entries.map { it.label })
    }

    @Test
    fun `空分组不占标题且标题回退 id`() {
        val state = LinksState(
            groups = listOf(
                LinksGroup(id = "empty", title = "空", items = emptyList()),
                LinksGroup(
                    id = "ops",
                    title = "",
                    items = listOf(
                        LinksItem(
                            id = "svc",
                            name = "服务",
                            ops = listOf(op("link", "打开", "https://192.0.2.10/")),
                        ),
                    ),
                ),
            ),
        )
        val sections = LinkEntries.sections(state, panel)
        assertEquals(1, sections.size)
        assertEquals("ops", sections[0].id)
        assertEquals("ops", sections[0].title)
    }
}
