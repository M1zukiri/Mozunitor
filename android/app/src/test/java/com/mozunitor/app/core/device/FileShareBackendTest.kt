package com.mozunitor.app.core.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class FileShareBackendTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun backend(): FileShareBackend = FileShareBackend(tmp.root).also { it.ensureRoot() }

    @Test
    fun `按 offset 写入只覆盖对应区间`() {
        val backend = backend()
        backend.truncate("a.bin")
        backend.writeAt("a.bin", 0, byteArrayOf(1, 2, 3, 4))
        backend.writeAt("a.bin", 2, byteArrayOf(9, 8))

        val data = backend.readAt("a.bin", 0, 16)!!
        assertEquals(listOf<Byte>(1, 2, 9, 8), data.toList())
        assertEquals(4L, backend.size("a.bin"))
    }

    @Test
    fun `truncate 把已有文件清零`() {
        val backend = backend()
        backend.truncate("a.bin")
        backend.writeAt("a.bin", 0, ByteArray(8) { 7 })

        backend.truncate("a.bin")

        assertEquals(0L, backend.size("a.bin"))
        assertEquals(0, backend.readAt("a.bin", 0, 8)!!.size)
    }

    @Test
    fun `非空目录删除返回 false`() {
        val backend = backend()
        assertTrue(backend.mkdirs("dir/sub"))
        backend.truncate("dir/sub/a.txt")

        assertEquals(false, backend.delete("dir/sub"))
        assertTrue(backend.delete("dir/sub/a.txt"))
        assertTrue(backend.delete("dir/sub"))
        assertTrue(backend.delete("dir"))
    }

    @Test
    fun `清单跳过 sync 目录与 part 文件`() {
        val backend = backend()
        assertTrue(backend.mkdirs("keep"))
        backend.truncate("keep/a.txt")
        assertTrue(backend.mkdirs(SYNC_DIR))
        backend.truncate("$SYNC_DIR/state.json")
        backend.truncate("keep/b.txt$PART_SUFFIX")

        val rows = backend.walk("")

        assertEquals(listOf("keep", "keep/a.txt"), rows.map { it.path }.sorted())
        assertTrue(rows.first { it.path == "keep" }.dir)
    }

    @Test
    fun `hash 与流式读取一致`() {
        val backend = backend()
        val payload = ByteArray(4096) { (it % 251).toByte() }
        backend.truncate("a.bin")
        backend.writeAt("a.bin", 0, payload)

        val expected = MessageDigest.getInstance("SHA-256").digest(payload).hex()
        val (digest, size) = backend.hash("a.bin")!!

        assertEquals(expected, digest)
        assertEquals(payload.size.toLong(), size)
    }

    @Test
    fun `不存在的路径返回空`() {
        val backend = backend()
        assertNull(backend.stat("missing"))
        assertNull(backend.readAt("missing", 0, 8))
        assertNull(backend.size("missing"))
        assertNull(backend.hash("missing"))
        assertNull(backend.list("missing", 10))
    }

    @Test
    fun `越界路径被拒绝`() {
        val backend = backend()
        val rejected = runCatching { backend.checkPath("../outside") }.exceptionOrNull()

        assertTrue(rejected is PathRejected)
        assertEquals("E_TRAVERSAL", (rejected as PathRejected).code)
        assertTrue(File(tmp.root, "outside").exists().not())
    }
}
