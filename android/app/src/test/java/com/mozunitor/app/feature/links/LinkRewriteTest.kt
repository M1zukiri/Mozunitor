package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkRewriteTest {

    private val panel = PanelUrl.parse("https://192.0.2.10:8443").getOrThrow()

    @Test
    fun `回环地址改写为面板主机与转发端口`() {
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543/", panel, 18443)
        assertEquals("https://192.0.2.10:18443/", rewritten)
    }

    @Test
    fun `已有主机的地址保持原样`() {
        val raw = "https://198.51.100.7:9000/status"
        assertEquals(raw, LinkUrl.rewrite(raw, panel, 18443))
    }

    @Test
    fun `IPv6 回环地址同样改写`() {
        val rewritten = LinkUrl.rewrite("http://[::1]:8080/health", panel, 18443)
        assertEquals("https://192.0.2.10:18443/health", rewritten)
    }

    @Test
    fun `没有转发端口时保持原样`() {
        val raw = "https://127.0.0.1:18543/"
        assertEquals(raw, LinkUrl.rewrite(raw, panel, null))
    }

    @Test
    fun `空路径补成根路径`() {
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543", panel, 18443)
        assertEquals("https://192.0.2.10:18443/", rewritten)
    }

    @Test
    fun `路径查询与片段都保留`() {
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543/health?probe=1#top", panel, 18443)
        assertEquals("https://192.0.2.10:18443/health?probe=1#top", rewritten)
    }

    @Test
    fun `改写使用面板的 scheme 与 localhost 判定`() {
        val httpPanel = PanelUrl.parse("http://192.0.2.10:8080").getOrThrow()
        val rewritten = LinkUrl.rewrite("https://localhost:9000/ui", httpPanel, 18080)
        assertEquals("http://192.0.2.10:18080/ui", rewritten)
    }

    @Test
    fun `非法转发端口不改写`() {
        val raw = "https://127.0.0.1:18543/"
        assertEquals(raw, LinkUrl.rewrite(raw, panel, 0))
        assertEquals(raw, LinkUrl.rewrite(raw, panel, 70000))
    }

    @Test
    fun `IPv6 面板主机加方括号`() {
        val ipv6Panel = PanelUrl.parse("https://[2001:db8::10]:8443").getOrThrow()
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543/", ipv6Panel, 18443)
        assertEquals("https://[2001:db8::10]:18443/", rewritten)
    }

    @Test
    fun `回环判定覆盖带方括号与大小写`() {
        for (host in listOf("127.0.0.1", "localhost", "LOCALHOST", "::1", "[::1]")) {
            assertTrue(host, LinkUrl.isLoopbackHost(host))
        }
        assertFalse(LinkUrl.isLoopbackHost("192.0.2.10"))
        assertFalse(LinkUrl.isLoopbackHost("panel.example"))
    }
}
