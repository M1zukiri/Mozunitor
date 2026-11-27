package com.mozunitor.app.feature.links

import com.mozunitor.app.core.security.TlsFingerprint
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SslPinTest {

    private val held = HeldCertificate.Builder()
        .addSubjectAlternativeName("192.0.2.10")
        .build()

    private val pin = TlsFingerprint.of(held.certificate)

    @Test
    fun `指纹一致时放行`() {
        assertEquals(SslPin.Verdict.Proceed, SslPin.verify(pin, held.certificate))
    }

    @Test
    fun `带前缀与冒号的指纹归一后仍放行`() {
        val formatted = "SHA256:" + TlsFingerprint.pretty(pin)
        assertEquals(SslPin.Verdict.Proceed, SslPin.verify(formatted, held.certificate))
    }

    @Test
    fun `指纹不一致时取消`() {
        val verdict = SslPin.verify("0".repeat(64), held.certificate)
        assertTrue(verdict is SslPin.Verdict.Cancel)
        assertTrue((verdict as SslPin.Verdict.Cancel).reason.contains("不一致"))
    }

    @Test
    fun `空证书取消且不比较指纹`() {
        val verdict = SslPin.verify(pin, null)
        assertTrue(verdict is SslPin.Verdict.Cancel)
        assertEquals("服务器没有提供证书", (verdict as SslPin.Verdict.Cancel).reason)
    }

    @Test
    fun `空或非法指纹取消`() {
        for (raw in listOf("", "   ", "abc", "z".repeat(64))) {
            val verdict = SslPin.verify(raw, held.certificate)
            assertTrue(raw, verdict is SslPin.Verdict.Cancel)
            assertTrue(
                raw,
                (verdict as SslPin.Verdict.Cancel).reason.contains("没有固定"),
            )
        }
    }

    @Test
    fun `另一张证书的指纹被取消`() {
        val other = HeldCertificate.Builder()
            .addSubjectAlternativeName("198.51.100.7")
            .build()
        val verdict = SslPin.verify(pin, other.certificate)
        assertTrue(verdict is SslPin.Verdict.Cancel)
        assertTrue((verdict as SslPin.Verdict.Cancel).reason.contains("不一致"))
    }
}
