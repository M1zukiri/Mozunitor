package com.mozunitor.app.core.device

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

class LocalOpExecutorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun executor(tombstones: TombstoneStore? = null): LocalOpExecutor =
        LocalOpExecutor(tmp.root, "dev_test000001", "测试节点", tombstones)

    private fun tombstoneParams(
        share: String = LocalOpExecutor.DEFAULT_SHARE_ID,
        block: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("share", share)
        block()
    }

    private fun LocalOpExecutor.OpReply.tombstonePaths(): List<String> =
        payload["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }

    private fun LocalOpExecutor.OpReply.manifestPaths(): List<String> =
        payload["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }

    private fun params(
        path: String,
        share: String = LocalOpExecutor.DEFAULT_SHARE_ID,
        block: JsonObjectBuilder.() -> Unit = {},
    ): JsonObject = buildJsonObject {
        put("share", share)
        put("path", path)
        block()
    }

    private fun writeParams(path: String, offset: Long, total: Long, data: ByteArray): JsonObject =
        buildJsonObject {
            put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
            put("path", path)
            put("offset", offset)
            put("total", total)
            put("data", Base64.getEncoder().encodeToString(data))
        }

    private fun failCode(reply: LocalOpExecutor.OpReply): String =
        reply.payload["code"]!!.jsonPrimitive.content

    private fun assertFailure(reply: LocalOpExecutor.OpReply, expected: String) {
        assertEquals(false, reply.payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals(expected, failCode(reply))
        assertTrue(reply.payload["error"]!!.jsonPrimitive.content.isNotBlank())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun `拒绝越界与不安全路径`() = runBlocking {
        val executor = executor()
        val bad = listOf(
            "..",
            "../x",
            "a/../b",
            "a\\b",
            "C:\\temp\\x",
            "C:/temp/x",
            "/etc/passwd",
            "\\\\server\\share",
            "nul\u0000byte",
        )
        for (path in bad) {
            val reply = executor.execute("list", params(path))
            assertFalse("path=$path 不应成功", reply.payload["ok"]!!.jsonPrimitive.boolean)
            assertEquals("path=$path 的拒绝码", "E_TRAVERSAL", failCode(reply))
        }
    }

    @Test
    fun `目录联接指向根外时读写被拒绝`() = runBlocking {
        val outside = Files.createTempDirectory("pr107-outside").toFile()
        File(outside, "secret.txt").writeText("secret")
        val link = File(tmp.root, "link")

        // Windows 上普通用户也能建目录联接；用它代替符号链接验证「路径在根内、
        // 真实位置在根外」的逃逸，canonicalFile 不会解析联接，必须靠 toRealPath 拦截。
        val created = runCatching {
            val process = ProcessBuilder(
                "cmd.exe", "/c", "mklink", "/J", link.absolutePath, outside.absolutePath,
            ).redirectErrorStream(true).start()
            process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0
        }.getOrDefault(false)
        assertTrue("创建目录联接失败：$link", created)

        try {
            assertFailure(executor().execute("read", params("link/secret.txt")), "E_TRAVERSAL")
            assertFailure(executor().execute("list", params("link")), "E_TRAVERSAL")

            val manifest = executor().execute("manifest", params(""))
            val paths = manifest.payload["entries"]!!.jsonArray
                .map { it.jsonObject["path"]!!.jsonPrimitive.content }
            assertFalse("manifest 不应列出根外条目：$paths", paths.any { it.startsWith("link") })
        } finally {
            runCatching {
                ProcessBuilder("cmd.exe", "/c", "rmdir", link.absolutePath)
                    .redirectErrorStream(true).start().waitFor()
            }
            outside.deleteRecursively()
        }
    }

    @Test
    fun `空路径就是共享根`() = runBlocking {
        val reply = executor().execute("list", params(""))
        assertEquals(true, reply.payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, reply.payload["entries"]!!.jsonArray.size)
    }

    @Test
    fun `share 不匹配被拒绝`() = runBlocking {
        val reply = executor().execute("list", params("", share = "ffff"))
        assertFailure(reply, "E_TRAVERSAL")
        assertTrue(reply.payload["error"]!!.jsonPrimitive.content.contains("共享"))
    }

    @Test
    fun `hello 与 shares 形状`() = runBlocking {
        val executor = executor()
        val hello = executor.execute("hello", buildJsonObject { })
        assertEquals(true, hello.payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, hello.payload["proto"]!!.jsonPrimitive.int)
        assertEquals(1, hello.payload["fileshare"]!!.jsonPrimitive.int)
        assertEquals("dev_test000001", hello.payload["node"]!!.jsonObject["id"]!!.jsonPrimitive.content)

        val shares = executor.execute("shares", buildJsonObject { })
        val rows = shares.payload["shares"]!!.jsonArray
        assertEquals(1, rows.size)
        val row = rows[0].jsonObject
        assertEquals(LocalOpExecutor.DEFAULT_SHARE_ID, row["id"]!!.jsonPrimitive.content)
        assertEquals("write", row["access"]!!.jsonPrimitive.content)
    }

    @Test
    fun `1 MiB 写入读取与 sha256 一致`() = runBlocking {
        val executor = executor()
        val bytes = ByteArray(1 shl 20) { (it * 13 + 7).toByte() }
        val written = executor.execute("write", writeParams("big.bin", 0L,bytes.size.toLong(), bytes))
        assertEquals(true, written.payload["done"]!!.jsonPrimitive.boolean)
        assertEquals(bytes.size.toLong(), written.payload["offset"]!!.jsonPrimitive.long)

        val read = executor.execute(
            "read",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "big.bin")
                put("offset", 0)
                put("len", 1 shl 20)
            },
        )
        assertArrayEquals(bytes, read.data)
        assertEquals(bytes.size, read.payload["size"]!!.jsonPrimitive.int)
        assertEquals(bytes.size, read.payload["body"]!!.jsonPrimitive.int)
        assertEquals(true, read.payload["eof"]!!.jsonPrimitive.boolean)

        val hash = executor.execute("hash", params("big.bin"))
        assertEquals(sha256Hex(bytes), hash.payload["sha256"]!!.jsonPrimitive.content)
        assertEquals(bytes.size.toLong(), hash.payload["size"]!!.jsonPrimitive.long)
    }

    @Test
    fun `分片写入在最后一帧完成`() = runBlocking {
        val executor = executor()
        val total = 600 * 1024
        val first = ByteArray(512 * 1024) { (it % 251).toByte() }
        val second = ByteArray(total - first.size) { (it % 199).toByte() }

        val firstReply = executor.execute("write", writeParams("chunk.bin", 0L,total.toLong(), first))
        assertEquals(false, firstReply.payload["done"]!!.jsonPrimitive.boolean)
        assertEquals(512 * 1024L, firstReply.payload["offset"]!!.jsonPrimitive.long)

        val secondReply = executor.execute(
            "write",
            writeParams("chunk.bin", first.size.toLong(), total.toLong(), second),
        )
        assertEquals(true, secondReply.payload["done"]!!.jsonPrimitive.boolean)

        val read = executor.execute(
            "read",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "chunk.bin")
                put("offset", 0)
                put("len", total)
            },
        )
        assertArrayEquals(first + second, read.data)
        assertFalse(File(tmp.root, "chunk.bin.mozu-part").exists())
    }

    @Test
    fun `mkdir list stat move delete 流程`() = runBlocking {
        val executor = executor()
        assertEquals(true, executor.execute("mkdir", params("docs")).payload["ok"]!!.jsonPrimitive.boolean)
        executor.execute("write", writeParams("docs/a.txt", 0L, 3L, "abc".toByteArray()))

        val list = executor.execute("list", params("docs"))
        val entries = list.payload["entries"]!!.jsonArray
        assertEquals(1, entries.size)
        val row = entries[0].jsonObject
        assertEquals("a.txt", row["name"]!!.jsonPrimitive.content)
        assertEquals(false, row["dir"]!!.jsonPrimitive.boolean)
        assertEquals(3L, row["size"]!!.jsonPrimitive.long)

        val stat = executor.execute("stat", params("docs/a.txt"))
        val entry = stat.payload["entry"]!!.jsonObject
        assertEquals("a.txt", entry["name"]!!.jsonPrimitive.content)
        assertEquals(3L, entry["size"]!!.jsonPrimitive.long)

        val dirStat = executor.execute("stat", params("docs"))
        val dirEntry = dirStat.payload["entry"]!!.jsonObject
        assertEquals(true, dirEntry["dir"]!!.jsonPrimitive.boolean)
        assertEquals(0L, dirEntry["size"]!!.jsonPrimitive.long)

        val moved = executor.execute(
            "move",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "docs/a.txt")
                put("to", "docs/b.txt")
            },
        )
        assertEquals(true, moved.payload["ok"]!!.jsonPrimitive.boolean)
        assertFailure(executor.execute("stat", params("docs/a.txt")), "E_NOTFOUND")
        assertEquals("b.txt", executor.execute("stat", params("docs/b.txt")).payload["entry"]!!.jsonObject["name"]!!.jsonPrimitive.content)

        assertEquals(true, executor.execute("delete", params("docs/b.txt")).payload["ok"]!!.jsonPrimitive.boolean)
        assertFailure(executor.execute("delete", params("docs/b.txt")), "E_NOTFOUND")

        executor.execute("mkdir", params("docs/sub"))
        assertFailure(executor.execute("delete", params("docs")), "E_IO")
        assertEquals(true, executor.execute("delete", params("docs/sub")).payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, executor.execute("delete", params("docs")).payload["ok"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `manifest 跳过 sync 且按路径排序`() = runBlocking {
        val executor = executor()
        File(tmp.root, "sub").mkdirs()
        File(tmp.root, "a.txt").writeText("a")
        File(tmp.root, "sub/x.txt").writeText("xx")
        File(tmp.root, ".sync").mkdirs()
        File(tmp.root, ".sync/state.json").writeText("{}")
        File(tmp.root, "sub/.sync").mkdirs()
        File(tmp.root, "sub/.sync/y").writeText("y")

        val reply = executor.execute("manifest", params(""))
        val entries = reply.payload["entries"]!!.jsonArray
        val paths = entries.map { it.jsonObject["path"]!!.jsonPrimitive.content }
        assertEquals(listOf("a.txt", "sub/x.txt"), paths)
        assertEquals(false, reply.payload["truncated"]!!.jsonPrimitive.boolean)

        val capped = executor.execute("manifest", params("") { put("limit", 1) })
        assertEquals(1, capped.payload["entries"]!!.jsonArray.size)
        assertEquals(true, capped.payload["truncated"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `清单缓存 TTL 为 5 秒`() {
        assertEquals(5_000L, LocalOpExecutor.MANIFEST_TTL_MS)
    }

    @Test
    fun `5 秒内重复清单只扫描一次`() = runBlocking {
        var now = 1_000_000L
        val backend = CountingWalkBackend(FileShareBackend(tmp.root))
        val executor = LocalOpExecutor(
            backend, "dev_test000001", "测试节点", clock = { now },
        )
        File(tmp.root, "a.txt").writeText("a")

        executor.execute("manifest", params(""))
        now += 4_999
        File(tmp.root, "b.txt").writeText("bb")
        val reply = executor.execute("manifest", params(""))

        assertEquals(1, backend.walks)
        assertEquals(listOf("a.txt"), reply.manifestPaths())
    }

    @Test
    fun `超过 TTL 后清单重扫`() = runBlocking {
        var now = 1_000_000L
        val backend = CountingWalkBackend(FileShareBackend(tmp.root))
        val executor = LocalOpExecutor(
            backend, "dev_test000001", "测试节点", clock = { now },
        )
        File(tmp.root, "a.txt").writeText("a")

        executor.execute("manifest", params(""))
        now += 5_001
        File(tmp.root, "b.txt").writeText("bb")
        val reply = executor.execute("manifest", params(""))

        assertEquals(2, backend.walks)
        assertEquals(listOf("a.txt", "b.txt"), reply.manifestPaths())
    }

    @Test
    fun `epoch 变化立即失效清单缓存`() = runBlocking {
        var now = 1_000_000L
        val backend = CountingWalkBackend(FileShareBackend(tmp.root))
        val executor = LocalOpExecutor(
            backend, "dev_test000001", "测试节点", clock = { now },
        )
        File(tmp.root, "a.txt").writeText("a")

        executor.execute("manifest", params(""))
        File(tmp.root, "sub").mkdirs()
        File(tmp.root, "sub/new.txt").writeText("new")
        executor.execute("mkdir", params("sub"))
        val reply = executor.execute("manifest", params(""))

        assertEquals(2, backend.walks)
        assertEquals(listOf("a.txt", "sub/new.txt"), reply.manifestPaths())
    }

    @Test
    fun `错误路径与参数返回 mozf1 错误码`() = runBlocking {
        val executor = executor()
        executor.execute("mkdir", params("docs"))

        assertFailure(executor.execute("list", params("ghost")), "E_NOTFOUND")
        assertFailure(executor.execute("stat", params("ghost")), "E_NOTFOUND")
        assertFailure(executor.execute("read", params("docs")), "E_NOTFOUND")
        assertFailure(executor.execute("hash", params("docs")), "E_NOTFOUND")
        assertFailure(executor.execute("write", writeParams("ghost/a.bin", 0L, 1L, ByteArray(1))), "E_NOTFOUND")
        assertFailure(
            executor.execute(
                "write",
                buildJsonObject {
                    put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                    put("path", "huge.bin")
                    put("offset", 0)
                    put("total", 2)
                    put("data", Base64.getEncoder().encodeToString(ByteArray(3)))
                },
            ),
            "E_LIMIT",
        )
        assertFailure(executor.execute("move", params("ghost")), "E_NOTFOUND")
        assertFailure(executor.execute("part", buildJsonObject { }), "E_TRAVERSAL")
    }

    @Test
    fun `未知方法返回 E_OP`() = runBlocking {
        val reply = executor().execute("bogus", params(""))
        assertFailure(reply, "E_OP")
    }

    @Test
    fun `manifest_sig 与 manifest_page 分页一致`() = runBlocking {
        val executor = executor()
        File(tmp.root, "sub").mkdirs()
        File(tmp.root, "empty").mkdirs()
        File(tmp.root, "a.txt").writeText("a")
        File(tmp.root, "sub/x.txt").writeText("xx")
        File(tmp.root, ".sync").mkdirs()
        File(tmp.root, ".sync/state.json").writeText("{}")
        File(tmp.root, "stale.mozu-part").writeText("stale")

        val sigReply = executor.execute("manifest_sig", params(""))
        val sig = sigReply.payload["sig"]!!.jsonPrimitive.content
        assertEquals(64, sig.length)
        assertEquals(4, sigReply.payload["count"]!!.jsonPrimitive.int)

        val first = executor.execute(
            "manifest_page",
            params("") {
                put("limit", 2)
                put("sig", sig)
            },
        )
        val firstPaths = first.payload["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
        assertEquals(listOf("a.txt", "empty"), firstPaths)
        assertEquals(2L, first.payload["next"]!!.jsonPrimitive.long)

        val second = executor.execute(
            "manifest_page",
            params("") {
                put("limit", 2)
                put("cursor", 2)
                put("sig", sig)
            },
        )
        val secondPaths = second.payload["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
        assertEquals(listOf("sub", "sub/x.txt"), secondPaths)
        assertEquals(0L, second.payload["next"]!!.jsonPrimitive.long)

        val reset = executor.execute(
            "manifest_page",
            params("") {
                put("sig", "0".repeat(64))
            },
        )
        assertEquals(true, reset.payload["reset"]!!.jsonPrimitive.boolean)
        assertEquals(sig, reset.payload["sig"]!!.jsonPrimitive.content)
    }

    @Test
    fun `manifest_sig 携带根指纹与切根方式`() = runBlocking {
        val backend = IdentifiedShareBackend(
            FileShareBackend(tmp.root), "a1b2c3d4e5f60718", RootMode.CARRY)
        val executor = LocalOpExecutor(backend, "dev_test000001", "测试节点")
        val reply = executor.execute("manifest_sig", params(""))
        assertEquals("a1b2c3d4e5f60718", reply.payload["root"]!!.jsonPrimitive.content)
        assertEquals("carry", reply.payload["root_mode"]!!.jsonPrimitive.content)
    }

    @Test
    fun `manifest_sig 未选切根方式时不返回 root_mode`() = runBlocking {
        val backend = IdentifiedShareBackend(
            FileShareBackend(tmp.root), "internal", null)
        val executor = LocalOpExecutor(backend, "dev_test000001", "测试节点")
        val reply = executor.execute("manifest_sig", params(""))
        assertEquals("internal", reply.payload["root"]!!.jsonPrimitive.content)
        assertFalse(reply.payload.containsKey("root_mode"))
    }

    @Test
    fun `manifest 分页按字节切帧且每帧不超过 512 KiB`() {
        val rows = (0 until 3000).map { index ->
            ManifestRow(
                path = "dir-" + "x".repeat(180) + "/file-" + index.toString().padStart(4, '0'),
                dir = false,
                size = 1L,
                mtime = 1_000_000L,
            )
        }
        val first = pageManifest(rows, 0, LocalOpExecutor.PAGE_LIMIT)
        assertTrue(first.entries.isNotEmpty())
        assertTrue(first.next > 0)
        assertTrue(first.entries.size < rows.size)

        val payload = buildJsonObject {
            put("ok", true)
            put("sig", "0".repeat(64))
            put("next", first.next.toLong())
            put("entries", kotlinx.serialization.json.JsonArray(first.entries))
        }
        assertTrue(payload.toString().toByteArray().size <= ChannelProtocol.MAX_PAYLOAD_BYTES)
        assertTrue(ChannelProtocol.reportFrames("0123456789abcdef", payload, ByteArray(0)).isNotEmpty())

        var cursor = first.next
        var pages = 1
        while (cursor != 0) {
            val page = pageManifest(rows, cursor, LocalOpExecutor.PAGE_LIMIT)
            assertTrue(page.entries.isNotEmpty())
            cursor = page.next
            pages++
        }
        assertTrue(pages > 1)
    }

    @Test
    fun `part 返回暂存偏移且完成后归零`() = runBlocking {
        val executor = executor()
        val data = ByteArray(10) { it.toByte() }
        val partial = executor.execute("write", writeParams("resume.bin", 0L, data.size.toLong(), data.copyOf(4)))
        assertEquals(false, partial.payload["done"]!!.jsonPrimitive.boolean)

        val pending = executor.execute("part", params("resume.bin"))
        assertEquals(4L, pending.payload["offset"]!!.jsonPrimitive.long)

        executor.execute("write", writeParams("resume.bin", 4L, data.size.toLong(), data.copyOfRange(4, data.size)))
        val done = executor.execute("part", params("resume.bin"))
        assertEquals(0L, done.payload["offset"]!!.jsonPrimitive.long)
    }

    @Test
    fun `read 的 len 缺省按 1 MiB 处理`() = runBlocking {
        val executor = executor()
        val bytes = ByteArray(10) { it.toByte() }
        executor.execute("write", writeParams("small.bin", 0L,bytes.size.toLong(), bytes))
        val read = executor.execute(
            "read",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "small.bin")
                put("offset", 0)
            },
        )
        assertArrayEquals(bytes, read.data)
        assertEquals(nextOffset(bytes.size), read.payload["body"]!!.jsonPrimitive.int)
    }

    @Test
    fun `tombstones 无删除记忆时返回空页`() = runBlocking {
        val executor = executor()
        val reply = executor.execute("tombstones", tombstoneParams())
        assertEquals(true, reply.payload["ok"]!!.jsonPrimitive.boolean)
        assertTrue(reply.payload["entries"]!!.jsonArray.isEmpty())
        assertEquals(0L, reply.payload["next"]!!.jsonPrimitive.long)
        assertEquals(0L, reply.payload["total"]!!.jsonPrimitive.long)
    }

    @Test
    fun `tombstones 按 since 过滤并校验共享`() = runBlocking {
        val now = System.currentTimeMillis() / 1000
        val store = stateStore()
        store.record("old.txt", now - 100, 1)
        store.record("new.txt", now, 2)
        val executor = executor(store)

        val all = executor.execute("tombstones", tombstoneParams())
        assertEquals(listOf("new.txt", "old.txt"), all.tombstonePaths())

        val filtered = executor.execute(
            "tombstones",
            tombstoneParams { put("since", now - 50) },
        )
        assertEquals(listOf("new.txt"), filtered.tombstonePaths())
        assertEquals(1L, filtered.payload["total"]!!.jsonPrimitive.long)

        assertFailure(
            executor.execute("tombstones", tombstoneParams(share = "other")),
            "E_TRAVERSAL",
        )
    }

    @Test
    fun `tombstones 分页与 limit 边界`() = runBlocking {
        val store = stateStore()
        for (index in 0 until 5) store.record("f$index.txt", 1_800_000_000L - index, index.toLong())
        val executor = executor(store)

        val first = executor.execute("tombstones", tombstoneParams { put("limit", 2) })
        assertEquals(listOf("f0.txt", "f1.txt"), first.tombstonePaths())
        assertEquals(2L, first.payload["next"]!!.jsonPrimitive.long)
        assertEquals(5L, first.payload["total"]!!.jsonPrimitive.long)

        val second = executor.execute(
            "tombstones",
            tombstoneParams {
                put("limit", 2)
                put("cursor", 2)
            },
        )
        assertEquals(listOf("f2.txt", "f3.txt"), second.tombstonePaths())

        val last = executor.execute(
            "tombstones",
            tombstoneParams {
                put("limit", 2)
                put("cursor", 4)
            },
        )
        assertEquals(listOf("f4.txt"), last.tombstonePaths())
        assertEquals(0L, last.payload["next"]!!.jsonPrimitive.long)

        val beyond = executor.execute("tombstones", tombstoneParams { put("cursor", 99) })
        assertTrue(beyond.tombstonePaths().isEmpty())
        assertEquals(0L, beyond.payload["next"]!!.jsonPrimitive.long)

        val max = executor.execute("tombstones", tombstoneParams { put("limit", 5000) })
        assertEquals(5, max.tombstonePaths().size)

        val zero = executor.execute("tombstones", tombstoneParams { put("limit", 0) })
        assertEquals(5, zero.tombstonePaths().size)
        assertEquals(0L, zero.payload["next"]!!.jsonPrimitive.long)

        val negativeCursor = executor.execute(
            "tombstones",
            tombstoneParams {
                put("limit", 2)
                put("cursor", -5)
            },
        )
        assertEquals(listOf("f0.txt", "f1.txt"), negativeCursor.tombstonePaths())

        assertFailure(
            executor.execute("tombstones", tombstoneParams { put("limit", 5001) }),
            "E_LIMIT",
        )
        assertFailure(
            executor.execute("tombstones", tombstoneParams { put("limit", -1) }),
            "E_LIMIT",
        )
    }

    @Test
    fun `delete 记录文件墓碑但不记目录`() = runBlocking {
        val store = stateStore()
        val executor = executor(store)
        val data = ByteArray(7) { it.toByte() }
        executor.execute("write", writeParams("gone.txt", 0, data.size.toLong(), data))
        executor.execute("mkdir", params("sub"))
        executor.execute("delete", params("gone.txt"))
        executor.execute("delete", params("sub"))

        val page = store.page(0.0, 0, 10)
        assertEquals(1, page.total)
        assertEquals("gone.txt", page.entries.single().path)
        assertEquals(7L, page.entries.single().size)
        assertTrue(page.entries.single().at > 0)
    }

    @Test
    fun `manifest 重算把消失的文件记为墓碑`() = runBlocking {
        val store = stateStore()
        val executor = executor(store)
        executor.execute("write", writeParams("keep.txt", 0, 3, ByteArray(3)))
        executor.execute("write", writeParams("gone.txt", 0, 5, ByteArray(5)))
        val first = executor.execute("manifest", params(""))
        assertEquals(2, first.payload["entries"]!!.jsonArray.size)
        assertEquals(0, store.page(0.0, 0, 10).total)

        assertTrue(File(tmp.root, "gone.txt").delete())
        executor.execute("mkdir", params("d"))
        val second = executor.execute("manifest", params(""))
        assertEquals(
            listOf("keep.txt"),
            second.payload["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content },
        )

        val page = store.page(0.0, 0, 10)
        assertEquals(listOf("gone.txt"), page.entries.map { it.path })
        assertEquals(5L, page.entries.single().size)
    }

    @Test
    fun `manifest 子目录重算也记为墓碑`() = runBlocking {
        val store = stateStore()
        val executor = executor(store)
        executor.execute("mkdir", params("smoke"))
        executor.execute("write", writeParams("smoke/a.txt", 0, 4, ByteArray(4)))
        val first = executor.execute("manifest", params("smoke"))
        assertEquals(1, first.payload["entries"]!!.jsonArray.size)
        assertEquals(0, store.page(0.0, 0, 10).total)

        assertTrue(File(tmp.root, "smoke/a.txt").delete())
        executor.execute("mkdir", params("smoke/sub"))
        val second = executor.execute("manifest", params("smoke"))
        assertEquals(0, second.payload["entries"]!!.jsonArray.size)

        val page = store.page(0.0, 0, 10)
        assertEquals(listOf("smoke/a.txt"), page.entries.map { it.path })
        assertEquals(4L, page.entries.single().size)
    }

    @Test
    fun `写入目标被占用回 E_BUSY 并保留暂存`() = runBlocking {
        val executor = busyExecutor(failMove = true)
        File(tmp.root, "a.txt").writeText("old")

        val reply = executor.execute("write", writeParams("a.txt", 0, 3, "new".toByteArray()))

        assertFailure(reply, "E_BUSY")
        assertEquals("new", File(tmp.root, "a.txt.mozu-part").readText())
        assertEquals("old", File(tmp.root, "a.txt").readText())
    }

    @Test
    fun `写入空间不足仍是 E_IO`() = runBlocking {
        val executor = busyExecutor(failWrite = true) { IOException("write failed: No space left on device") }

        val reply = executor.execute("write", writeParams("a.txt", 0, 3, "new".toByteArray()))

        assertFailure(reply, "E_IO")
    }

    @Test
    fun `覆盖目标的 SecurityException 回 E_BUSY`() = runBlocking {
        val executor = busyExecutor(failMove = true) { SecurityException("目标被占用") }

        val reply = executor.execute("write", writeParams("a.txt", 0, 3, "new".toByteArray()))

        assertFailure(reply, "E_BUSY")
        assertEquals("new", File(tmp.root, "a.txt.mozu-part").readText())
    }

    @Test
    fun `删除目标被占用回 E_BUSY`() = runBlocking {
        val executor = busyExecutor(failDelete = true) { SecurityException("目标被占用") }
        File(tmp.root, "b.txt").writeText("b")

        val reply = executor.execute("delete", params("b.txt"))

        assertFailure(reply, "E_BUSY")
        assertTrue(File(tmp.root, "b.txt").exists())
    }

    @Test
    fun `改名目标被占用回 E_BUSY`() = runBlocking {
        val executor = busyExecutor(failMove = true)
        File(tmp.root, "m.txt").writeText("m")

        val reply = executor.execute("move", params("m.txt", block = { put("to", "n.txt") }))

        assertFailure(reply, "E_BUSY")
        assertTrue(File(tmp.root, "m.txt").exists())
        assertFalse(File(tmp.root, "n.txt").exists())
    }

    @Test
    fun `覆盖目标的 AccessDenied 回 E_BUSY`() = runBlocking {
        val executor = busyExecutor(failMove = true) { AccessDeniedException("a.txt") }
        File(tmp.root, "a.txt").writeText("old")

        val reply = executor.execute("write", writeParams("a.txt", 0, 3, "new".toByteArray()))

        assertFailure(reply, "E_BUSY")
        assertEquals("old", File(tmp.root, "a.txt").readText())
    }

    @Test
    fun `写入被拒绝仍是 E_IO`() = runBlocking {
        val executor = busyExecutor(failWrite = true) { AccessDeniedException("a.txt") }

        assertFailure(
            executor.execute("write", writeParams("a.txt", 0, 3, "new".toByteArray())),
            "E_IO",
        )
    }

    @Test
    fun `删除目标 AccessDenied 回 E_BUSY`() = runBlocking {
        val executor = busyExecutor(failDelete = true) { AccessDeniedException("b.txt") }
        File(tmp.root, "b.txt").writeText("b")

        assertFailure(executor.execute("delete", params("b.txt")), "E_BUSY")
        assertTrue(File(tmp.root, "b.txt").exists())
    }

    @Test
    fun `创建目录失败仍是 E_IO`() = runBlocking {
        val executor = busyExecutor(failMkdirs = true) { SecurityException("没有权限") }

        assertFailure(executor.execute("mkdir", params("d")), "E_IO")
    }

    @Test
    fun `占用判定认真实异常形态`() {
        assertTrue(isBusyError(AccessDeniedException("a.txt"), renameOrDelete = true))
        assertFalse(isBusyError(AccessDeniedException("a.txt"), renameOrDelete = false))
        assertTrue(isBusyError(FileSystemException("a.txt", "a.txt", "Device or resource busy")))
        assertTrue(isBusyError(FileSystemException("a.txt", "a.txt", "Text file busy")))
        assertTrue(isBusyError(SecurityException("目标被占用")))
        assertFalse(isBusyError(IOException("write failed: No space left on device")))
        assertFalse(isBusyError(IOException("write failed: I/O error")))
    }

    @Test
    fun `errno 映射只覆盖改名与占用类`() {
        val eacces = 13
        val ebusy = 16
        val etxtbsy = 26
        val eio = 5
        val enospc = 28
        assertTrue(isBusyErrno(eacces))
        assertTrue(isBusyErrno(ebusy))
        assertTrue(isBusyErrno(etxtbsy))
        assertFalse(isBusyErrno(eio))
        assertFalse(isBusyErrno(enospc))
    }

    private fun busyExecutor(
        failMove: Boolean = false,
        failDelete: Boolean = false,
        failMkdirs: Boolean = false,
        failWrite: Boolean = false,
        error: () -> Exception = { IOException("rename failed: Device or resource busy") },
    ): LocalOpExecutor = LocalOpExecutor(
        FailingBackend(
            FileShareBackend(tmp.root),
            failMove = failMove,
            failDelete = failDelete,
            failMkdirs = failMkdirs,
            failWrite = failWrite,
            error = error,
        ),
        "dev_test000001",
        "测试节点",
    )

    private class CountingWalkBackend(private val delegate: ShareBackend) : ShareBackend by delegate {

        var walks = 0
            private set

        override fun walk(relative: String): List<ManifestRow> {
            walks++
            return delegate.walk(relative)
        }
    }

    private class FailingBackend(
        private val delegate: ShareBackend,
        private val failMove: Boolean = false,
        private val failDelete: Boolean = false,
        private val failMkdirs: Boolean = false,
        private val failWrite: Boolean = false,
        private val error: () -> Exception = { IOException("rename failed: Device or resource busy") },
    ) : ShareBackend by delegate {

        override fun move(from: String, to: String) {
            if (failMove) throw error()
            delegate.move(from, to)
        }

        override fun delete(relative: String): Boolean {
            if (failDelete) throw error()
            return delegate.delete(relative)
        }

        override fun mkdirs(relative: String): Boolean {
            if (failMkdirs) throw error()
            return delegate.mkdirs(relative)
        }

        override fun writeAt(relative: String, offset: Long, bytes: ByteArray) {
            if (failWrite) throw error()
            delegate.writeAt(relative, offset, bytes)
        }
    }

    private fun stateStore(): TombstoneStore =
        TombstoneStore(File(tmp.root, ".sync/pr114-state"))

    private fun nextOffset(size: Int): Int = size
}
