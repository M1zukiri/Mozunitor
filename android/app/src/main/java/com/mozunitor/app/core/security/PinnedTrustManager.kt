package com.mozunitor.app.core.security

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * 只信任叶子证书 SHA-256 与固定指纹一致的链。
 *
 * 面板用自签证书，系统信任库必然拒绝，所以这里不做 CA 链验证，
 * 改为「指纹匹配 + 有效期检查」。指纹不匹配时置 [mismatchDetected] 并抛
 * [CertificateException]，由 OkHttp 中止握手，不存在放行分支。
 */
class PinnedTrustManager(private val pin: String) : X509TrustManager {

    @Volatile
    var mismatchDetected: Boolean = false
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("不接受客户端证书")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        mismatchDetected = false
        if (chain.isNullOrEmpty()) {
            throw CertificateException("服务器未提供证书链")
        }
        val leaf = chain[0]
        val actual = TlsFingerprint.of(leaf)
        if (!TlsFingerprint.matches(pin, actual)) {
            mismatchDetected = true
            throw CertificateException(PIN_MISMATCH_MESSAGE)
        }
        leaf.checkValidity()
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        const val PIN_MISMATCH_MESSAGE = "CERT_PIN_MISMATCH"
    }
}
