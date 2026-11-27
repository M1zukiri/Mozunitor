package com.mozunitor.app.feature.links

import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.security.TlsFingerprint
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate

/**
 * WebView 的 SSL 错误回调只按面板固定指纹放行：
 * 证书缺失、指纹不一致、证书已过期或尚未生效都取消加载。
 */
object SslPin {
    sealed interface Verdict {
        data object Proceed : Verdict
        data class Cancel(val reason: String) : Verdict
    }

    fun verify(pin: String, certificate: X509Certificate?): Verdict {
        val expected = TlsFingerprint.normalize(pin)
            ?: return Verdict.Cancel("面板没有固定有效的证书指纹")
        if (certificate == null) return Verdict.Cancel("服务器没有提供证书")
        if (!TlsFingerprint.matches(expected, TlsFingerprint.of(certificate))) {
            return Verdict.Cancel("证书指纹与面板固定值不一致")
        }
        return try {
            certificate.checkValidity()
            Verdict.Proceed
        } catch (_: CertificateExpiredException) {
            Verdict.Cancel("证书已过期")
        } catch (_: CertificateNotYetValidException) {
            Verdict.Cancel("证书尚未生效")
        }
    }

    /**
     * WebView 的 SSL 错误回调入口：没有 SSL 错误时直接放行；有错误时先确认出错
     * 的地址就是面板来源（scheme/host/端口全等），再按固定指纹校验。
     */
    fun decide(
        hasSslError: Boolean,
        requestUrl: String?,
        panel: PanelUrl,
        pin: String,
        certificate: X509Certificate?,
    ): Verdict {
        if (!hasSslError) return Verdict.Proceed
        if (requestUrl == null || !PanelOrigin.urlMatches(requestUrl, panel)) {
            return Verdict.Cancel("证书不是来自面板主机")
        }
        return verify(pin, certificate)
    }
}
