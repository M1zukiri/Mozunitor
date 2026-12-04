package com.mozunitor.app.core.discovery

import android.os.SystemClock
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException

/**
 * 监听 38090 端口的局域网广播。收包在独立线程，[snapshot] 只做内存快照，主线程可直接调用。
 */
class LanDiscovery(
    private val port: Int = DISCOVERY_PORT,
    private val allowLoopback: Boolean = false,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val socketFactory: () -> DatagramSocket = { DatagramSocket(null as SocketAddress?) },
) {

    private val table = AnnounceTable()
    private var socket: DatagramSocket? = null

    @Volatile
    private var running = false

    val isRunning: Boolean get() = running

    internal val localPort: Int
        @Synchronized get() = socket?.localPort ?: 0

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val created = runCatching { socketFactory() }.getOrElse { return false }
        try {
            created.reuseAddress = true
            created.bind(InetSocketAddress(port))
            created.soTimeout = RECEIVE_TIMEOUT_MS
        } catch (_: Exception) {
            runCatching { created.close() }
            return false
        }
        socket = created
        running = true
        Thread({ receiveLoop(created) }, THREAD_NAME).apply {
            isDaemon = true
            start()
        }
        return true
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val current = socket ?: return
        socket = null
        runCatching { current.close() }
    }

    fun snapshot(): List<DiscoveredPanel> = table.snapshot(clock())

    fun clear() = table.clear()

    private fun receiveLoop(socket: DatagramSocket) {
        val buffer = ByteArray(MAX_ANNOUNCE_BYTES + 1)
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                break
            }
            if (packet.length == 0) continue
            val raw = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
            val source = packet.address?.hostAddress ?: continue
            val panel = AnnounceCodec.parse(raw, source, allowLoopback) ?: continue
            table.accept(panel, clock())
        }
    }

    companion object {
        const val SCAN_WINDOW_MS = 11_000L
        private const val RECEIVE_TIMEOUT_MS = 250
        private const val THREAD_NAME = "mozunitor-lan-discovery"
    }
}
