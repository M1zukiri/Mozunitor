package com.mozunitor.app.core.device

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64

class LocalOpPerfTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `1 MiB 写读 hash 各自低于五秒`() = runBlocking {
        val executor = LocalOpExecutor(tmp.root, "dev_perf", "perf")
        val bytes = ByteArray(1 shl 20) { (it % 251).toByte() }
        val encoded = Base64.getEncoder().encodeToString(bytes)

        var started = System.nanoTime()
        val write = executor.execute(
            "write",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "perf.bin")
                put("offset", 0)
                put("total", bytes.size)
                put("data", encoded)
            },
        )
        val writeMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(true, write.payload["done"]!!.jsonPrimitive.boolean)

        started = System.nanoTime()
        val read = executor.execute(
            "read",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "perf.bin")
                put("offset", 0)
                put("len", bytes.size)
            },
        )
        val readMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(bytes.size, read.data.size)

        started = System.nanoTime()
        val hash = executor.execute(
            "hash",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "perf.bin")
            },
        )
        val hashMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(64, hash.payload["sha256"]!!.jsonPrimitive.content.length)

        println("PR107_PERF write=${writeMs}ms read=${readMs}ms hash=${hashMs}ms")
        assertTrue("write ${writeMs}ms >= 5000ms", writeMs < 5000)
        assertTrue("read ${readMs}ms >= 5000ms", readMs < 5000)
        assertTrue("hash ${hashMs}ms >= 5000ms", hashMs < 5000)
    }

    @Test
    fun `1 MiB 覆盖写归档低于五秒且主操作成功`() = runBlocking {
        val share = tmp.newFolder("share")
        val archiveRoot = tmp.newFolder("archive")
        val clock = Clock.fixed(Instant.parse("2026-12-04T09:00:00Z"), ZoneOffset.UTC)
        val store = ArchiveStore(archiveRoot, clock)
        val executor = LocalOpExecutor(
            backend = FileShareBackend(share),
            nodeId = "dev_perf",
            nodeName = "perf",
            archive = store,
        )
        val old = ByteArray(1 shl 20) { (it % 251).toByte() }
        val new = ByteArray(1 shl 20) { ((it + 7) % 251).toByte() }
        File(share, "perf.bin").writeBytes(old)

        var started = System.nanoTime()
        val write = executor.execute(
            "write",
            buildJsonObject {
                put("share", LocalOpExecutor.DEFAULT_SHARE_ID)
                put("path", "perf.bin")
                put("offset", 0)
                put("total", new.size)
                put("data", Base64.getEncoder().encodeToString(new))
            },
        )
        val writeMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(true, write.payload["ok"]!!.jsonPrimitive.boolean)
        assertEquals(true, write.payload["done"]!!.jsonPrimitive.boolean)

        val archived = File(File(archiveRoot, "2026-12-04"), "perf.bin")
        assertTrue("归档文件不存在：$archived", archived.exists())
        assertTrue("归档内容不是旧版本", archived.readBytes().contentEquals(old))
        assertTrue("覆盖写结果不是新版本", File(share, "perf.bin").readBytes().contentEquals(new))

        File(share, "perf.bin").writeBytes(old)
        started = System.nanoTime()
        val archivedOk = store.archive(FileShareBackend(share), "perf.bin")
        val archiveMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(true, archivedOk)

        File(share, "perf.bin").writeBytes(old)
        started = System.nanoTime()
        assertEquals(true, store.archive(CopyOnlyBackend(FileShareBackend(share)), "perf.bin"))
        val copyMs = (System.nanoTime() - started) / 1_000_000

        val huge = File(share, "huge.bin")
        RandomAccessFile(huge, "rw").use { it.setLength(65L * 1024 * 1024) }
        started = System.nanoTime()
        val hugeOk = store.archive(CopyOnlyBackend(FileShareBackend(share)), "huge.bin")
        val hugeMs = (System.nanoTime() - started) / 1_000_000

        started = System.nanoTime()
        assertEquals(true, store.archive(FileShareBackend(share), "huge.bin"))
        val hugeLinkMs = (System.nanoTime() - started) / 1_000_000

        println("PR118_PERF archive1MiB=${archiveMs}ms overwriteWrite=${writeMs}ms")
        println("PR118_LINK link1MiB=${archiveMs}ms copy1MiB=${copyMs}ms")
        println("PR118_SAF hugeSkip=${!hugeOk} cost=${hugeMs}ms")
        println("PR118_LINK huge65MiB=${hugeLinkMs}ms")
        assertTrue("archive ${archiveMs}ms >= 5000ms", archiveMs < 5000)
        assertTrue("overwrite write ${writeMs}ms >= 5000ms", writeMs < 5000)
        assertEquals(false, hugeOk)
        assertTrue("65 MiB 跳过不应读满文件", hugeMs < 1000)
        assertTrue("65 MiB 硬链接归档 ${hugeLinkMs}ms >= 1000ms", hugeLinkMs < 1000)
    }

    private class CopyOnlyBackend(private val delegate: ShareBackend) : ShareBackend by delegate {
        override fun fileFor(relative: String): File? = null
    }
}
