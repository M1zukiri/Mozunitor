package com.mozunitor.app.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelUrlTest {

    @Test
    fun `缺少 scheme 时补 https`() {
        val url = PanelUrl.parse("panel.example:8443/mozu").getOrThrow()
        assertEquals("https", url.scheme)
        assertEquals("panel.example", url.host)
        assertEquals(8443, url.port)
        assertEquals("/mozu", url.path)
        assertEquals("https://panel.example:8443/mozu", url.baseUrl)
    }

    @Test
    fun `http 输入保留原 scheme`() {
        val url = PanelUrl.parse("http://10.0.0.2:8080/").getOrThrow()
        assertEquals("http", url.scheme)
        assertEquals("http://10.0.0.2:8080", url.baseUrl)
        assertTrue(!url.isSecure)
    }

    @Test
    fun `默认端口不写进 origin`() {
        val url = PanelUrl.parse("https://panel.example:443/x").getOrThrow()
        assertEquals("https://panel.example/x", url.baseUrl)
    }

    @Test
    fun `拒绝非 http scheme`() {
        for (input in listOf("ftp://panel.example", "ws://panel.example", "javascript:alert(1)", "mailto:a@b")) {
            assertTrue(input, PanelUrl.parse(input).isFailure)
        }
    }

    @Test
    fun `拒绝内嵌凭据与查询参数`() {
        assertTrue(PanelUrl.parse("https://user:pass@panel.example").isFailure)
        assertTrue(PanelUrl.parse("https://panel.example/?token=1").isFailure)
        assertTrue(PanelUrl.parse("https://panel.example/#frag").isFailure)
    }

    @Test
    fun `拒绝空地址`() {
        assertTrue(PanelUrl.parse("   ").isFailure)
    }

    @Test
    fun `apiUrl 拼在路径前缀之后`() {
        val url = PanelUrl.parse("panel.example/mozu/").getOrThrow()
        assertEquals("https://panel.example/mozu/api/session/login", url.apiUrl("/api/session/login"))
        assertEquals("https://panel.example/mozu/api/security", url.apiUrl("api/security"))
    }
}
