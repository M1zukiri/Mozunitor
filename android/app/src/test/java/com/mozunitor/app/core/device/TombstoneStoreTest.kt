package com.mozunitor.app.core.device

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TombstoneStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = 1_800_000_000L

    private fun store(directory: File = tmp.newFolder()): TombstoneStore =
        TombstoneStore(directory, clock = { now })

    @Test
    fun `空目录返回空页`() = runBlocking {
        val page = store().page(0.0, 0, TombstoneStore.DEFAULT_LIMIT)
        assertTrue(page.entries.isEmpty())
        assertEquals(0, page.next)
        assertEquals(0, page.total)
    }

    @Test
    fun `损坏文件当空`() = runBlocking {
        val directory = tmp.newFolder()
        File(directory, "tombstones.json").writeText("{ not json")
        File(directory, "snapshot.json").writeText("[]")
        val store = store(directory)
        val page = store.page(0.0, 0, 2000)
        assertEquals(0, page.total)

        store.record("a.txt", now, 3)
        assertEquals(listOf("a.txt"), store.page(0.0, 0, 2000).entries.map { it.path })
    }

    @Test
    fun `since 过滤与跨实例读取`() = runBlocking {
        val directory = tmp.newFolder()
        val first = store(directory)
        first.record("old.txt", now - 100, 1)
        first.record("new.txt", now, 2)

        val second = store(directory)
        val all = second.page(0.0, 0, 2000)
        assertEquals(listOf("new.txt", "old.txt"), all.entries.map { it.path })
        assertEquals(2, all.total)

        val filtered = second.page((now - 50).toDouble(), 0, 2000)
        assertEquals(listOf("new.txt"), filtered.entries.map { it.path })
        assertEquals(1, filtered.total)

        val boundary = second.page(now.toDouble(), 0, 2000)
        assertEquals(listOf("new.txt"), boundary.entries.map { it.path })
    }

    @Test
    fun `分页边界与游标钳制`() = runBlocking {
        val store = store()
        for (index in 0 until 5) store.record("f$index.txt", now, index.toLong())

        val first = store.page(0.0, 0, 2)
        assertEquals(listOf("f0.txt", "f1.txt"), first.entries.map { it.path })
        assertEquals(2, first.next)
        assertEquals(5, first.total)

        val second = store.page(0.0, first.next, 2)
        assertEquals(listOf("f2.txt", "f3.txt"), second.entries.map { it.path })
        assertEquals(4, second.next)

        val last = store.page(0.0, second.next, 2)
        assertEquals(listOf("f4.txt"), last.entries.map { it.path })
        assertEquals(0, last.next)

        val beyond = store.page(0.0, 99, 2)
        assertTrue(beyond.entries.isEmpty())
        assertEquals(0, beyond.next)
        assertEquals(5, beyond.total)

        val negative = store.page(0.0, -3, 2)
        assertEquals(listOf("f0.txt", "f1.txt"), negative.entries.map { it.path })

        val single = store.page(0.0, 0, 1)
        assertEquals(1, single.entries.size)
        assertEquals(1, single.next)
    }

    @Test
    fun `排序按路径小写且分页稳定`() = runBlocking {
        val store = store()
        store.record("B/x.txt", now, 1)
        store.record("a/z.txt", now, 1)
        store.record("A/y.txt", now, 1)
        store.record("a/b.txt", now, 1)

        val all = store.page(0.0, 0, 10).entries.map { it.path }
        assertEquals(listOf("a/b.txt", "A/y.txt", "a/z.txt", "B/x.txt"), all)

        val paged = ArrayList<String>()
        var cursor = 0
        do {
            val page = store.page(0.0, cursor, 1)
            paged += page.entries.map { it.path }
            cursor = page.next
        } while (cursor != 0)
        assertEquals(all, paged)
    }

    @Test
    fun `超过三十天读取过滤且写入清理`() = runBlocking {
        val directory = tmp.newFolder()
        val store = store(directory)
        store.record("stale.txt", now - 31L * 24 * 60 * 60, 1)
        store.record("fresh.txt", now - 29L * 24 * 60 * 60, 1)

        val page = store.page(0.0, 0, 2000)
        assertEquals(listOf("fresh.txt"), page.entries.map { it.path })

        store.record("newer.txt", now, 1)
        val reread = store(directory).page(0.0, 0, 2000)
        assertEquals(listOf("fresh.txt", "newer.txt"), reread.entries.map { it.path })
    }

    @Test
    fun `超过上限按删除时间淘汰最旧`() = runBlocking {
        val directory = tmp.newFolder()
        val seed = buildString {
            append("{\"version\":1,\"rows\":[")
            for (index in 1..200_000) {
                if (index > 1) append(',')
                append("{\"path\":\"f")
                append(index.toString().padStart(6, '0'))
                append("\",\"at\":")
                append(now - 200_000 + index)
                append(",\"size\":1}")
            }
            append("]}")
        }
        File(directory, "tombstones.json").writeText(seed)

        val store = store(directory)
        store.record("newest.txt", now + 1, 1)

        val page = store(directory).page(0.0, 0, 2)
        assertEquals(TombstoneStore.MAX_ROWS, page.total)
        assertEquals(listOf("f000002", "f000003"), page.entries.map { it.path })
    }

    @Test
    fun `清单消失记为墓碑并更新快照`() = runBlocking {
        val store = store()
        val first = (1..30).associate { "f$it.txt" to it.toLong() }
        store.observeManifest("", first)
        assertEquals(0, store.page(0.0, 0, 2000).total)

        val second = first - "f7.txt"
        store.observeManifest("", second)
        val page = store.page(0.0, 0, 2000)
        assertEquals(1, page.total)
        assertEquals("f7.txt", page.entries[0].path)
        assertEquals(now, page.entries[0].at)
        assertEquals(7L, page.entries[0].size)

        store.observeManifest("", second)
        assertEquals(1, store.page(0.0, 0, 2000).total)
    }

    @Test
    fun `消失超过一半时判为不可读且不动快照`() = runBlocking {
        val store = store()
        val full = (1..30).associate { "f$it.txt" to it.toLong() }
        store.observeManifest("", full)

        val truncated = (1..9).associate { "f$it.txt" to it.toLong() }
        store.observeManifest("", truncated)
        assertEquals(0, store.page(0.0, 0, 2000).total)

        store.observeManifest("", truncated)
        assertEquals(0, store.page(0.0, 0, 2000).total)

        store.observeManifest("", full)
        assertEquals(0, store.page(0.0, 0, 2000).total)
    }

    @Test
    fun `小规模消失仍然记录`() = runBlocking {
        val store = store()
        val full = (1..5).associate { "f$it.txt" to it.toLong() }
        store.observeManifest("", full)
        store.observeManifest("", full - "f3.txt")
        val page = store.page(0.0, 0, 2000)
        assertEquals(listOf("f3.txt"), page.entries.map { it.path })
    }

    @Test
    fun `重置清空墓碑与快照`() = runBlocking {
        val store = store()
        store.observeManifest("", mapOf("a.txt" to 1L))
        store.record("b.txt", now, 1)
        assertEquals(1, store.page(0.0, 0, 2000).total)

        store.reset()
        assertEquals(0, store.page(0.0, 0, 2000).total)

        store.observeManifest("", mapOf("c.txt" to 1L))
        assertEquals(0, store.page(0.0, 0, 2000).total)
    }

    @Test
    fun `同一路径保留较新的删除记忆`() = runBlocking {
        val store = store()
        store.record("a.txt", now - 10, 1)
        store.record("a.txt", now, 9)
        val page = store.page(0.0, 0, 2000)
        assertEquals(1, page.total)
        assertEquals(now, page.entries[0].at)
        assertEquals(9L, page.entries[0].size)
    }

    @Test
    fun `子目录清单消失同样记为墓碑`() = runBlocking {
        val store = store()
        val first = mapOf("a.txt" to 1L, "b.txt" to 2L)
        store.observeManifest("smoke", first)
        assertEquals(0, store.page(0.0, 0, 2000).total)

        store.observeManifest("smoke", first - "a.txt")
        val page = store.page(0.0, 0, 2000)
        assertEquals(1, page.total)
        assertEquals("smoke/a.txt", page.entries[0].path)
        assertEquals(1L, page.entries[0].size)
    }

    @Test
    fun `不同目录的快照互不影响`() = runBlocking {
        val directory = tmp.newFolder()
        val store = store(directory)
        store.observeManifest("", mapOf("a.txt" to 1L))
        store.observeManifest("smoke", mapOf("b.txt" to 2L))

        store.observeManifest("", emptyMap())
        assertEquals(listOf("a.txt"), store.page(0.0, 0, 2000).entries.map { it.path })

        store.observeManifest("smoke", emptyMap())
        store.observeManifest("smoke", emptyMap())
        val page = store(directory).page(0.0, 0, 2000)
        assertEquals(listOf("a.txt", "smoke/b.txt"), page.entries.map { it.path })
    }

    @Test
    fun `目录首次出现只写快照不写墓碑`() = runBlocking {
        val directory = tmp.newFolder()
        val store = store(directory)
        store.observeManifest("smoke", mapOf("a.txt" to 3L))
        assertEquals(0, store.page(0.0, 0, 2000).total)
        store.observeManifest("smoke", mapOf("a.txt" to 3L))
        assertEquals(0, store(directory).page(0.0, 0, 2000).total)
    }
}
