package com.mozunitor.app.core.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnounceTableTest {

    private fun panel(
        id: String = "node-1",
        name: String = "面板",
        host: String = "192.168.1.10",
        port: Int = 18543,
        ts: Double = 1.0,
    ) = DiscoveredPanel(
        id = id,
        name = name,
        version = "1.3.15",
        host = host,
        port = port,
        tlsFp = "a".repeat(64),
        announcedAt = ts,
    )

    @Test
    fun `同 id 按 ts 取最新`() {
        val table = AnnounceTable()
        table.accept(panel(name = "旧", ts = 1.0), 1_000)
        table.accept(panel(name = "新", ts = 2.0), 2_000)
        assertEquals("新", table.snapshot(2_000).single().name)

        table.accept(panel(name = "迟到的旧", ts = 1.5), 3_000)
        assertEquals("新", table.snapshot(3_000).single().name)
    }

    @Test
    fun `30 s 内无公告移除且边界保留`() {
        val table = AnnounceTable()
        table.accept(panel(), 1_000)

        assertEquals(1, table.snapshot(31_000).size)
        assertTrue(table.snapshot(31_001).isEmpty())
    }

    @Test
    fun `重复公告刷新存活时间`() {
        val table = AnnounceTable()
        table.accept(panel(ts = 5.0), 1_000)
        table.accept(panel(ts = 4.0), 20_000)

        assertEquals(1, table.snapshot(50_000).size)
        assertTrue(table.snapshot(50_001).isEmpty())
    }

    @Test
    fun `容量上限淘汰最早收到的条目`() {
        val table = AnnounceTable(maxEntries = 2)
        table.accept(panel(id = "a", name = "A"), 1)
        table.accept(panel(id = "b", name = "B"), 2)
        table.accept(panel(id = "c", name = "C"), 3)

        assertEquals(listOf("b", "c"), table.snapshot(3).map { it.id })
    }

    @Test
    fun `清空后不再返回候选`() {
        val table = AnnounceTable()
        table.accept(panel(), 1_000)
        table.clear()
        assertTrue(table.snapshot(1_000).isEmpty())
    }

    @Test
    fun `按名称主机端口稳定排序`() {
        val table = AnnounceTable()
        table.accept(panel(id = "1", name = "beta", host = "192.168.1.10"), 1)
        table.accept(panel(id = "2", name = "Alpha", host = "192.168.1.20"), 2)
        table.accept(panel(id = "3", name = "alpha", host = "192.168.1.10"), 3)

        assertEquals(listOf("3", "2", "1"), table.snapshot(3).map { it.id })
    }
}
