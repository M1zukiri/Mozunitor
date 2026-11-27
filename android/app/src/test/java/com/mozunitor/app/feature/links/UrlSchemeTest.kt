package com.mozunitor.app.feature.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UrlSchemeTest {

    @Test
    fun `放行 http 与 https`() {
        assertTrue(UrlSchemeGate.isAllowed("http://192.0.2.10:8080/"))
        assertTrue(UrlSchemeGate.isAllowed("https://panel.example/path?q=1"))
        assertTrue(UrlSchemeGate.isAllowed("HTTPS://PANEL.EXAMPLE/"))
    }

    @Test
    fun `拒绝脚本文件 intent 与 data scheme`() {
        for (raw in listOf(
            "javascript:alert(1)",
            "file:///sdcard/secret.txt",
            "intent://scan/#Intent;scheme=zxing;end",
            "data:text/html,<h1>x</h1>",
            "ftp://192.0.2.10/",
            "ws://192.0.2.10/socket",
        )) {
            assertFalse(raw, UrlSchemeGate.isAllowed(raw))
        }
    }

    @Test
    fun `拒绝内嵌凭据`() {
        val verdict = UrlSchemeGate.check("https://user:secret@192.0.2.10/")
        assertTrue(verdict is UrlSchemeGate.Verdict.Rejected)
        assertEquals(
            "链接不能内嵌用户名或口令",
            (verdict as UrlSchemeGate.Verdict.Rejected).reason,
        )
    }

    @Test
    fun `拒绝空值与相对地址`() {
        assertFalse(UrlSchemeGate.isAllowed(""))
        assertFalse(UrlSchemeGate.isAllowed("   "))
        assertFalse(UrlSchemeGate.isAllowed("/relative/path"))
        assertFalse(UrlSchemeGate.isAllowed("//192.0.2.10/path"))
    }
}
