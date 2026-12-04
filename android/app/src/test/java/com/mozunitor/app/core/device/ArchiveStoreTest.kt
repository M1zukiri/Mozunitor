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
import java.time.LocalDate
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
        assertArrayEquals(byteArrayOf(0, 1, 2, 3), archived("2026-12-04", "b.bin").readBytes())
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
    fun `清理早于三十天的日期目录`() {
        val old = File(archiveRoot, "2026-11-03").apply { mkdirs() }
        File(old, "a.txt").writeText("old")
        val edge = File(archiveRoot, "2026-11-04").apply { mkdirs() }
        File(edge, "b.txt").writeText("edge")
        val notes = File(archiveRoot, "notes").apply { mkdirs() }

        ArchiveStore(archiveRoot, clock).prune(LocalDate.parse("2026-12-04").toEpochDay())

        assertFalse(old.exists())
        assertTrue(File(edge, "b.txt").exists())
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

    private class BrokenReadBackend(delegate: ShareBackend) : ShareBackend by delegate {
        override fun readAt(relative: String, offset: Long, len: Int): ByteArray? =
            throw IOException("模拟归档读取失败")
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
