package com.mozunitor.app.core.panel

import com.mozunitor.app.core.model.PanelUrl
import com.mozunitor.app.core.security.SecureClientFactory
import com.mozunitor.app.core.security.TlsFingerprint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException

data class ProbeResult(
    val sha256: String,
    val pretty: String,
)

/**
 * 首连探测：只捕获服务器叶子证书指纹，随即中断握手。
 *
 * 探测不建立可用会话，也不写入任何配置；用户必须把展示的指纹与
 * 面板「安全」页看到的 `tls_fingerprint` 比对后显式确认。
 */
class PanelProbe {

    suspend fun probe(url: PanelUrl): Result<ProbeResult> = withContext(Dispatchers.IO) {
        if (!url.isSecure) {
            return@withContext Result.failure(
                IllegalArgumentException("面板必须使用 https:// 才能固定证书指纹"),
            )
        }
        val (client, trustManager) = SecureClientFactory.probeClient()
        runCatching {
            client.newCall(Request.Builder().url(url.baseUrl).build()).execute().use { it.close() }
        }
        val fingerprint = trustManager.captured
            ?: return@withContext Result.failure(
                IOException("未能读取服务器证书，请确认地址可访问且使用 TLS"),
            )
        Result.success(ProbeResult(fingerprint, TlsFingerprint.pretty(fingerprint)))
    }
}
