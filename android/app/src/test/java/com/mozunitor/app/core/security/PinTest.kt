package com.mozunitor.app.core.security

import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.cert.CertificateException

class PinTest {

    private val held = HeldCertificate.Builder()
        .addSubjectAlternativeName("panel.example")
        .addSubjectAlternativeName("localhost")
        .build()

    @Test
    fun `指纹规范化为小写十六进制`() {
        val raw = "SHA256:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        assertEquals(
            "aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899",
            TlsFingerprint.normalize(raw),
        )
    }

    @Test
    fun `拒绝长度或字符不合法的指纹`() {
        assertNull(TlsFingerprint.normalize("abc"))
        assertNull(TlsFingerprint.normalize("z".repeat(64)))
        assertNull(TlsFingerprint.normalize(""))
    }

    @Test
    fun `指纹相等时接受证书`() {
        val pin = TlsFingerprint.of(held.certificate)
        val manager = PinnedTrustManager(pin)
        manager.checkServerTrusted(arrayOf(held.certificate), "RSA")
        assertFalse(manager.mismatchDetected)
    }

    @Test
    fun `指纹不一致时拒绝并标记`() {
        val manager = PinnedTrustManager("0".repeat(64))
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(arrayOf(held.certificate), "RSA")
        }
        assertTrue(manager.mismatchDetected)
    }

    @Test
    fun `下一次校验重置不匹配标记`() {
        val other = HeldCertificate.Builder()
            .addSubjectAlternativeName("other.example")
            .build()
        val manager = PinnedTrustManager(TlsFingerprint.of(other.certificate))

        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(arrayOf(held.certificate), "RSA")
        }
        assertTrue(manager.mismatchDetected)

        manager.checkServerTrusted(arrayOf(other.certificate), "RSA")
        assertFalse(manager.mismatchDetected)
    }

    @Test
    fun `空证书链被拒绝`() {
        val manager = PinnedTrustManager(TlsFingerprint.of(held.certificate))
        assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(emptyArray(), "RSA")
        }
    }

    @Test
    fun `探测 TrustManager 捕获指纹后中断握手`() {
        val manager = FingerprintProbeTrustManager()
        val exception = assertThrows(CertificateException::class.java) {
            manager.checkServerTrusted(arrayOf(held.certificate), "RSA")
        }
        assertEquals(FingerprintProbeTrustManager.PROBE_ABORT_MESSAGE, exception.message)
        assertEquals(TlsFingerprint.of(held.certificate), manager.captured)
        assertEquals(1, manager.capturedChainLength)
    }
}
