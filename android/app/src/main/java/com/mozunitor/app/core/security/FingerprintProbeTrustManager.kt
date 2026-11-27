package com.mozunitor.app.core.security

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * 首次连接时只读取证书链并立即中断握手，绝不信任任何证书。
 *
 * 握手一定会失败，调用方从 [captured] 取指纹展示给用户，由用户与
 * `GET /api/security` 的 `tls_fingerprint` 比对后决定是否固定。
 */
class FingerprintProbeTrustManager : X509TrustManager {

    @Volatile
    var captured: String? = null
        private set

    @Volatile
    var capturedChainLength: Int = 0
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("不接受客户端证书")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("服务器未提供证书链")
        }
        captured = TlsFingerprint.of(chain[0])
        capturedChainLength = chain.size
        throw CertificateException(PROBE_ABORT_MESSAGE)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        const val PROBE_ABORT_MESSAGE = "TOFU_PROBE_ABORT"
    }
}
