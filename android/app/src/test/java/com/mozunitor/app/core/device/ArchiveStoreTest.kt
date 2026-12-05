package com.mozunitor.app.core.device

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64

class ArchiveStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = MutableClock(Instant.parse("2026-12-04T09:00:00Z"))

    private lateinit var shareRoot: File
    private lateinit var archiveRoot: File

    @Before
    fun setUp() {
        shareRoot = File(tmp.root, "share").apply { mkdirs() }
        archiveRoot = File(tmp.root, "archive")
    }

    private fun executor(backend: ShareBackend = FileShareBackend(shareRoot)): LocalOpExecutor =
        LocalOpExecutor(
            backend = backend,
            nodeId = "dev_test000001",
            nodeName = "测试节点",
            archive = ArchiveStore(archiveRoot, clock),
        )

    private fun writeParams(path: String, offset: Long, total: Long, data: ByteArray): JsonObject =
        buildJsonObject {
            put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
            put("path", path)
            put("offset", offset)
            put("total", total)
            put("data", Base64.getEncoder().encodeToString(data))
        }

    private fun moveParams(path: String, to: String): JsonObject =
        buildJsonObject {
            put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
            put("path", path)
            put("to", to)
        }

    private fun params(path: String): JsonObject =
        buildJsonObject {
            put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
            put("path", path)
        }

    private fun LocalOpExecutor.OpReply.isOk(): Boolean =
        payload["ok"]!!.jsonPrimitive.boolean

    private fun archived(day: String, path: String): File = File(File(archiveRoot, day), path)

    private fun archiveDayNow(): String =
        Instant.ofEpochSecond(System.currentTimeMillis() / 1000).atZone(ZoneOffset.UTC).toLocalDate().toString()

    @Test
    fun `覆盖写先归档旧版本`() = runBlocking {
        val executor = executor()
        assertEquals(true, executor.execute("write", writeParams("a.txt", 0, 5, "first".toByteArray())).isOk())

        val reply = executor.execute("write", writeParams("a.txt", 0, 6, "second".toByteArray()))

        assertEquals(true, reply.isOk())
        assertEquals("second", File(shareRoot, "a.txt").readText())
        assertEquals("first", archived("2026-12-04", "a.txt").readText())
    }

    @Test
    fun `删除前归档文件`() = runBlocking {
        val executor = executor()
        executor.execute("write", writeParams("b.bin", 0, 4, byteArrayOf(0, 1, 2, 3)))

        assertEquals(true, executor.execute("delete", params("b.bin")).isOk())

        assertFalse(File(shareRoot, "b.bin").exists())
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), archived(archiveDayNow(), "b.bin").readBytes())
    }

    @Test
    fun `改名先归档被覆盖的目标`() = runBlocking {
        val executor = executor()
        executor.execute("write", writeParams("src.txt", 0, 3, "src".toByteArray()))
        executor.execute("mkdir", buildJsonObject { put("share", LocalOpExecutor.DEFAULT_SHARE_ID); put("path", "dest") })
        executor.execute("write", writeParams("dest/new.txt", 0, 3, "old".toByteArray()))

        assertEquals(true, executor.execute("move", moveParams("src.txt", "dest/new.txt")).isOk())

        assertEquals("src", File(shareRoot, "dest/new.txt").readText())
        assertEquals("old", archived("2026-12-04", "dest/new.txt").readText())
    }

    @Test
    fun `归档失败不阻断覆盖写`() = runBlocking {
        val executor = executor(BrokenReadBackend(FileShareBackend(shareRoot)))
        File(shareRoot, "keep.txt").writeText("old")

        val reply = executor.execute("write", writeParams("keep.txt", 0, 3, "new".toByteArray()))

        assertEquals(true, reply.isOk())
        assertEquals("new", File(shareRoot, "keep.txt").readText())
        assertFalse(archived("2026-12-04", "keep.txt").exists())
    }

    @Test
    fun `目录不归档`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        File(shareRoot, "folder").mkdirs()
        File(shareRoot, "folder/inner.txt").writeText("x")

        assertEquals(false, store.archive(FileShareBackend(shareRoot), "folder"))
        assertEquals(false, File(archiveRoot, "2026-12-04").exists())
    }

    @Test
    fun `归档写边车记录归档时刻`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        File(shareRoot, "a.txt").writeText("hello")

        assertEquals(true, store.archive(FileShareBackend(shareRoot), "a.txt"))

        val sidecar = File(File(archiveRoot, "2026-12-04"), "a.txt.mozu-at")
        assertEquals(clock.millis() / 1000, sidecar.readText().trim().toLong())
    }

    @Test
    fun `边车写入失败时归档失败并删除归档`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        File(shareRoot, "a.txt").writeText("hello")
        val dayDir = File(archiveRoot, "2026-12-04").apply { mkdirs() }
        File(dayDir, "a.txt.mozu-at").mkdirs()

        assertEquals(false, store.archive(FileShareBackend(shareRoot), "a.txt"))

        assertFalse(File(dayDir, "a.txt").exists())
    }

    @Test
    fun `硬链接归档不改源 mtime`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        val source = File(shareRoot, "a.txt").apply { writeText("hello") }
        val fixed = 1_700_000_000_000L
        assertTrue(source.setLastModified(fixed))

        assertEquals(true, store.archive(FileShareBackend(shareRoot), "a.txt"))

        assertEquals(fixed, source.lastModified())
        assertEquals(fixed, archived("2026-12-04", "a.txt").lastModified())
    }

    @Test
    fun `复制归档保留源 mtime`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        val source = File(shareRoot, "a.txt").apply { writeText("hello") }
        val fixed = 1_700_000_000_000L
        assertTrue(source.setLastModified(fixed))

        assertEquals(true, store.archive(CountingReadBackend(FileShareBackend(shareRoot)), "a.txt"))

        assertEquals(fixed, archived("2026-12-04", "a.txt").lastModified())
        assertEquals(fixed, source.lastModified())
    }

    @Test
    fun `删除时边车与墓碑用同一时间`() = runBlocking {
        val tombstones = TombstoneStore(File(shareRoot, ".sync/pr114-state"))
        val executor = LocalOpExecutor(
            backend = FileShareBackend(shareRoot),
            nodeId = "dev_test000001",
            nodeName = "测试节点",
            tombstones = tombstones,
            archive = ArchiveStore(archiveRoot, clock),
        )
        executor.execute("write", writeParams("d.txt", 0, 2, "dd".toByteArray()))

        assertEquals(true, executor.execute("delete", params("d.txt")).isOk())

        val at = tombstones.page(0.0, 0, 10).entries.single { it.path == "d.txt" }.at
        val day = Instant.ofEpochSecond(at).atZone(ZoneOffset.UTC).toLocalDate().toString()
        assertEquals(at.toString(), File(File(archiveRoot, day), "d.txt.mozu-at").readText())
    }

    @Test
    fun `清理按边车时间删除过期归档`() {
        val now = Instant.parse("2026-12-04T09:00:00Z").epochSecond
        val day = 24L * 60 * 60
        val old = File(archiveRoot, "2026-11-03").apply { mkdirs() }
        File(old, "a.txt").writeText("old")
        File(old, "a.txt.mozu-at").writeText((now - 31 * day).toString())
        val oldDayFresh = File(archiveRoot, "2026-10-01").apply { mkdirs() }
        File(oldDayFresh, "kept.txt").writeText("kept")
        File(oldDayFresh, "kept.txt.mozu-at").writeText((now - day).toString())
        File(oldDayFresh, "orphan.txt.mozu-at").writeText(now.toString())
        val edge = File(archiveRoot, "2026-11-04").apply { mkdirs() }
        File(edge, "b.txt").writeText("edge")
        File(edge, "b.txt.mozu-at").writeText((now - 29 * day).toString())
        val legacy = File(archiveRoot, "2026-11-01").apply { mkdirs() }
        File(legacy, "legacy.txt").writeText("legacy")
        File(legacy, "legacy.txt").setLastModified((now - 40 * day) * 1000)
        val notes = File(archiveRoot, "notes").apply { mkdirs() }

        ArchiveStore(archiveRoot, clock).prune(now)

        assertFalse(File(old, "a.txt").exists())
        assertFalse(File(old, "a.txt.mozu-at").exists())
        assertFalse("空日期目录应删除", old.exists())
        assertTrue(File(oldDayFresh, "kept.txt").exists())
        assertFalse("孤儿边车应删除", File(oldDayFresh, "orphan.txt.mozu-at").exists())
        assertTrue(File(edge, "b.txt").exists())
        assertFalse("无边车按文件 mtime 兜底", File(legacy, "legacy.txt").exists())
        assertTrue(notes.exists())
    }

    @Test
    fun `清理每小时最多跑一次`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        val backend = FileShareBackend(shareRoot)
        File(shareRoot, "a.txt").writeText("a")

        assertEquals(true, store.archive(backend, "a.txt"))
        val old = File(archiveRoot, "2026-10-01").apply { mkdirs() }
        assertEquals(true, store.archive(backend, "a.txt"))
        assertTrue("一小时内不应再清理", old.exists())

        clock.instant = Instant.parse("2026-12-04T10:00:00Z")
        assertEquals(true, store.archive(backend, "a.txt"))
        assertFalse("满一小时后应清理", old.exists())
    }

    @Test
    fun `分段写只在首片归档一次`() = runBlocking {
        val backend = CountingReadBackend(FileShareBackend(shareRoot))
        val executor = executor(backend)
        File(shareRoot, "c.bin").writeText("old!")

        assertEquals(true, executor.execute("write", writeParams("c.bin", 0, 8, "1234".toByteArray())).isOk())
        assertEquals(1, backend.reads)

        assertEquals(true, executor.execute("write", writeParams("c.bin", 4, 8, "5678".toByteArray())).isOk())
        assertEquals(1, backend.reads)
        assertEquals("12345678", File(shareRoot, "c.bin").readText())
        assertEquals("old!", archived("2026-12-04", "c.bin").readText())
    }

    @Test
    fun `归档路径越界被拒`() = runBlocking {
        val outside = File(tmp.root, "outside.txt").apply { writeText("secret") }
        val store = ArchiveStore(archiveRoot, clock)

        assertEquals(false, store.archive(FileShareBackend(shareRoot), "../outside.txt"))

        assertFalse("不应创建归档目录", archiveRoot.exists())
        assertTrue("越界文件不应被移动", outside.exists())
    }

    @Test
    fun `大小未知不产出空归档`() = runBlocking {
        val store = ArchiveStore(archiveRoot, clock)
        File(shareRoot, "x.bin").writeText("content")

        assertEquals(false, store.archive(ZeroSizeBackend(FileShareBackend(shareRoot)), "x.bin"))

        assertFalse(archived("2026-12-04", "x.bin").exists())
    }

    private class BrokenReadBackend(private val delegate: ShareBackend) : ShareBackend by delegate {
        override fun fileFor(relative: String): File? = null

        override fun readAt(relative: String, offset: Long, len: Int): ByteArray? =
            throw IOException("模拟归档读取失败")
    }

    private class CountingReadBackend(private val delegate: ShareBackend) : ShareBackend by delegate {
        var reads = 0

        override fun fileFor(relative: String): File? = null

        override fun readAt(relative: String, offset: Long, len: Int): ByteArray? {
            reads++
            return delegate.readAt(relative, offset, len)
        }
    }

    private class ZeroSizeBackend(private val delegate: ShareBackend) : ShareBackend by delegate {
        override fun fileFor(relative: String): File? = null

        override fun size(relative: String): Long? = 0L
    }

    private class MutableClock(
        var instant: Instant,
        private val zone: ZoneId = ZoneOffset.UTC,
    ) : Clock() {
        override fun getZone(): ZoneId = zone
        override fun withZone(zone: ZoneId): Clock = MutableClock(instant, zone)
        override fun instant(): Instant = instant
    }
}
