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
}
