package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPolicyTest {

    private val panel = PanelUrl.parse("https://192.0.2.10:8443").getOrThrow()

    @Test
    fun `http 默认被拦截`() {
        val decision = LinkPolicy.decide("http://127.0.0.1:18096/", panel, allowExternal = false)
        assertTrue(decision is LinkDecision.Blocked)
        assertEquals("http://127.0.0.1:18096/", decision.url)
        assertTrue((decision as LinkDecision.Blocked).reason.contains("允许外部打开"))
    }

    @Test
    fun `开关打开后 http 只走外部浏览器`() {
        val decision = LinkPolicy.decide("http://127.0.0.1:18096/", panel, allowExternal = true)
        assertTrue(decision is LinkDecision.External)
        assertEquals("http://127.0.0.1:18096/", decision.url)
    }

    @Test
    fun `异主机 https 默认被拦截并给出原因`() {
        val decision = LinkPolicy.decide("https://198.51.100.7/", panel, allowExternal = false)
        assertTrue(decision is LinkDecision.Blocked)
        assertEquals("https://198.51.100.7/", decision.url)
        assertTrue((decision as LinkDecision.Blocked).reason.isNotBlank())
    }

    @Test
    fun `异主机 https 在开关打开后走外部浏览器`() {
        val decision = LinkPolicy.decide("https://198.51.100.7/status", panel, allowExternal = true)
        assertTrue(decision is LinkDecision.External)
        assertEquals("https://198.51.100.7/status", decision.url)
    }

    @Test
    fun `同主机 https 无论开关都走应用内`() {
        for (allow in listOf(false, true)) {
            val decision = LinkPolicy.decide("https://192.0.2.10:8443/panel/", panel, allow)
            assertTrue(decision is LinkDecision.WebView)
            assertEquals("https://192.0.2.10:8443/panel/", decision.url)
        }
    }

    @Test
    fun `同主机不同端口也走应用内`() {
        val decision = LinkPolicy.decide("https://192.0.2.10:9443/", panel, allowExternal = false)
        assertTrue(decision is LinkDecision.WebView)
    }

    @Test
    fun `fwd_port 入口打开后同主机导航仍放行`() {
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543/", panel, 9443)
        assertTrue(LinkPolicy.decide(rewritten, panel, allowExternal = false) is LinkDecision.WebView)
        assertTrue(PanelOrigin.navigationAllowed("https://192.0.2.10:9443/login", panel))
        assertFalse(PanelOrigin.navigationAllowed("https://198.51.100.7:9443/login", panel))
    }

    @Test
    fun `面板本身是 http 时同主机 https 不进应用内`() {
        val httpPanel = PanelUrl.parse("http://192.0.2.10:8080").getOrThrow()
        val blocked = LinkPolicy.decide("https://192.0.2.10:8443/", httpPanel, allowExternal = false)
        assertTrue(blocked is LinkDecision.Blocked)
        val external = LinkPolicy.decide("https://192.0.2.10:8443/", httpPanel, allowExternal = true)
        assertTrue(external is LinkDecision.External)
    }

    @Test
    fun `非法 scheme 即使开关打开也拦截`() {
        val decision = LinkPolicy.decide("javascript:alert(1)", panel, allowExternal = true)
        assertTrue(decision is LinkDecision.Blocked)
        assertTrue((decision as LinkDecision.Blocked).reason.contains("http/https"))
    }

    @Test
    fun `内嵌凭据的地址被拦截`() {
        val decision = LinkPolicy.decide("https://user:secret@192.0.2.10/", panel, allowExternal = true)
        assertTrue(decision is LinkDecision.Blocked)
        assertTrue((decision as LinkDecision.Blocked).reason.contains("内嵌"))
    }

    @Test
    fun `改写后的回环地址命中应用内规则`() {
        val rewritten = LinkUrl.rewrite("https://127.0.0.1:18543/", panel, 18443)
        assertEquals("https://192.0.2.10:18443/", rewritten)
        val decision = LinkPolicy.decide(rewritten, panel, allowExternal = false)
        assertTrue(decision is LinkDecision.WebView)
    }
}
