package com.mozunitor.app.core.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicLong

class LanDiscoveryTest {

    private fun announce(id: String = "node-1", ts: Double = 1.0): ByteArray =
        (
            """{"moz":1,"proto":1,"id":"$id","name":"书房面板","version":"1.3.15",""" +
                """"port":18543,"tls_fp":"${"a".repeat(64)}","ts":$ts}"""
            ).toByteArray()

    private fun send(port: Int, payload: ByteArray) {
        DatagramSocket().use { socket ->
            socket.send(
                DatagramPacket(
                    payload,
                    payload.size,
                    InetAddress.getByName("127.0.0.1"),
                    port,
                ),
            )
        }
    }

    private fun await(timeoutMs: Long = 2_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun `扫描窗口覆盖一个公告周期`() {
        assertTrue(LanDiscovery.SCAN_WINDOW_MS > 10_000)
    }

    @Test
    fun `启动幂等且停止后关闭 socket`() {
        lateinit var created: DatagramSocket
        var createdCount = 0
        val discovery = LanDiscovery(
            port = 0,
            allowLoopback = true,
            socketFactory = {
                createdCount++
                DatagramSocket(null as SocketAddress?).also { created = it }
            },
        )
        try {
            assertTrue(discovery.start())
            assertTrue(discovery.isRunning)
            val port = discovery.localPort
            assertTrue(port > 0)

            assertTrue(discovery.start())
            assertEquals(1, createdCount)
            assertEquals(port, discovery.localPort)
        } finally {
            discovery.stop()
        }

        assertFalse(discovery.isRunning)
        assertTrue(created.isClosed)
        discovery.stop()
    }

    @Test
    fun `收到公告后按源地址回填并去重`() {
        val discovery = LanDiscovery(port = 0, allowLoopback = true, clock = { 0L })
        try {
            assertTrue(discovery.start())
            send(discovery.localPort, announce(id = "node-1"))
            assertTrue(await { discovery.snapshot().size == 1 })

            send(discovery.localPort, announce(id = "node-1", ts = 2.0))
            assertTrue(await { discovery.snapshot().single().announcedAt == 2.0 })

            val panel = discovery.snapshot().single()
            assertEquals("node-1", panel.id)
            assertEquals("127.0.0.1", panel.host)
            assertEquals("https://127.0.0.1:18543", panel.url)
        } finally {
            discovery.stop()
        }
    }

    @Test
    fun `超过 TTL 的候选从列表消失`() {
        val now = AtomicLong(0)
        val discovery = LanDiscovery(port = 0, allowLoopback = true, clock = { now.get() })
        try {
            assertTrue(discovery.start())
            send(discovery.localPort, announce(id = "node-1", ts = 1.0))
            assertTrue(await { discovery.snapshot().size == 1 })

            now.set(DISCOVERY_TTL_MS + 1)
            assertTrue(discovery.snapshot().isEmpty())
        } finally {
            discovery.stop()
        }
    }

    @Test
    fun `超大报文与畸形报文被丢弃`() {
        val discovery = LanDiscovery(port = 0, allowLoopback = true, clock = { 0L })
        try {
            assertTrue(discovery.start())
            val oversized = """
                {"moz":1,"proto":1,"id":"node-1","name":"书房面板","version":"1.3.15",
                "port":18543,"tls_fp":"${"a".repeat(64)}","ts":1.0,"pad":"${"x".repeat(2100)}"}
            """.toByteArray()
            send(discovery.localPort, oversized)
            send(discovery.localPort, byteArrayOf(0x7b, 0xC3.toByte(), 0x28, 0x7d))
            send(discovery.localPort, "not-json".toByteArray())

            Thread.sleep(500)
            assertTrue(discovery.snapshot().isEmpty())
        } finally {
            discovery.stop()
        }
    }

    @Test
    fun `socket 无法创建时启动失败且不抛出`() {
        val discovery = LanDiscovery(
            port = 0,
            socketFactory = { throw SocketException("denied") },
        )

        assertFalse(discovery.start())
        assertFalse(discovery.isRunning)
        assertEquals(0, discovery.localPort)
    }

    @Test
    fun `停止后可以重新启动并继续接收`() {
        val discovery = LanDiscovery(port = 0, allowLoopback = true, clock = { 0L })
        try {
            assertTrue(discovery.start())
            discovery.stop()
            assertFalse(discovery.isRunning)

            assertTrue(discovery.start())
            send(discovery.localPort, announce(id = "node-2"))
            assertTrue(await { discovery.snapshot().any { it.id == "node-2" } })
        } finally {
            discovery.stop()
        }
    }
}
