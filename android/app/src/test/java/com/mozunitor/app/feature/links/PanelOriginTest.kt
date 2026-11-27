package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelOriginTest {

    private val panel = PanelUrl("https", "192.0.2.10", 18543)
    private val panelPage = "https://192.0.2.10:18543/overview"

    @Test
    fun `同主机同端口认证回填`() {
        assertTrue(PanelOrigin.authAllowed("192.0.2.10", panelPage, panel))
        assertTrue(PanelOrigin.authAllowed("192.0.2.10:18543", panelPage, panel))
    }

    @Test
    fun `同主机转发端口不回填`() {
        assertFalse(
            PanelOrigin.authAllowed("192.0.2.10", "https://192.0.2.10:18544/", panel),
        )
        assertFalse(PanelOrigin.authAllowed("192.0.2.10:18544", panelPage, panel))
        assertFalse(PanelOrigin.authAllowed("192.0.2.10:443", panelPage, panel))
    }

    @Test
    fun `认证 host 不带端口也能匹配`() {
        assertTrue(PanelOrigin.authAllowed("192.0.2.10", panelPage, panel))
    }

    @Test
    fun `异主机不回填`() {
        assertFalse(PanelOrigin.authAllowed("198.51.100.7", panelPage, panel))
    }

    @Test
    fun `IPv6 面板按方括号匹配`() {
        val ipv6 = PanelUrl("https", "::1", 18543)
        val ipv6Page = "https://[::1]:18543/"
        assertTrue(PanelOrigin.authAllowed("[::1]", ipv6Page, ipv6))
        assertFalse(PanelOrigin.authAllowed("[::1]", "https://[::1]:18544/", ipv6))
    }

    @Test
    fun `页面地址要求 scheme host 端口全等`() {
        assertTrue(PanelOrigin.urlMatches(panelPage, panel))
        assertFalse(PanelOrigin.urlMatches("https://192.0.2.10:18544/", panel))
        assertFalse(PanelOrigin.urlMatches("http://192.0.2.10:18543/", panel))
        assertFalse(PanelOrigin.urlMatches("https://198.51.100.7:18543/", panel))
    }

    @Test
    fun `空地址与非法地址不匹配`() {
        assertFalse(PanelOrigin.urlMatches(null, panel))
        assertFalse(PanelOrigin.urlMatches("not a url", panel))
        assertFalse(PanelOrigin.authAllowed("", panelPage, panel))
        assertFalse(PanelOrigin.authAllowed(null, panelPage, panel))
        assertFalse(PanelOrigin.authAllowed("192.0.2.10", null, panel))
    }
}
