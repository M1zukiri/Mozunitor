package com.mozunitor.app.core.security

import okhttp3.CookieJar
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * 已固定指纹面板使用的主机名校验：默认校验失败但证书存在时放行，
 * 同时记下不匹配的主机名供 UI 标注。未固定指纹的面板不会走到这里。
 */
class PinnedHostnameVerifier(
    private val delegate: HostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier(),
) : HostnameVerifier {

    @Volatile
    var mismatchedHost: String? = null
        private set

    override fun verify(hostname: String, session: SSLSession): Boolean {
        if (delegate.verify(hostname, session)) return true
        val hasPeer = runCatching { session.peerCertificates.isNotEmpty() }.getOrDefault(false)
        if (!hasPeer) return false
        mismatchedHost = hostname
        return true
    }
}

object SecureClientFactory {

    private fun socketFactory(trustManager: X509TrustManager): SSLSocketFactory =
        SSLContext.getInstance("TLS")
            .apply { init(null, arrayOf(trustManager), null) }
            .socketFactory

    /**
     * 已固定指纹的面板客户端：证书链只接受叶子指纹等于 pin 的链，
     * 主机名不匹配放行但由 [PinnedHostnameVerifier] 记录。
     */
    fun pinnedClient(
        trustManager: PinnedTrustManager,
        cookieJar: CookieJar,
        verifier: PinnedHostnameVerifier,
        interceptors: List<Interceptor>,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .sslSocketFactory(socketFactory(trustManager), trustManager)
            .hostnameVerifier(verifier)
            .cookieJar(cookieJar)
            .apply { interceptors.forEach(::addInterceptor) }
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

    /** TOFU 探测客户端：握手必定中断，只为拿到证书指纹。 */
    fun probeClient(): Pair<OkHttpClient, FingerprintProbeTrustManager> {
        val trustManager = FingerprintProbeTrustManager()
        val client = OkHttpClient.Builder()
            .sslSocketFactory(socketFactory(trustManager), trustManager)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        return client to trustManager
    }
}
