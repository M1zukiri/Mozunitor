package com.mozunitor.app.feature.links

import android.annotation.SuppressLint
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.mozunitor.app.R
import com.mozunitor.app.core.model.PanelConfig
import com.mozunitor.app.core.model.PanelUrl
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

private const val TAG = "MozuLinks"

private class WebViewHolder {
    var view: WebView? = null
}

private class Timing {
    var startedAt = 0L
    var paintedAt = 0L
}

/**
 * 面板同主机 HTTPS 服务的应用内视图。
 *
 * 证书不走系统提示：SSL 错误回调里只按面板固定指纹放行；
 * Basic Auth 用面板用户名与已保存口令应答，缺口令时取消并提示。
 */
@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LinkWebViewPage(
    title: String,
    url: String,
    panel: PanelConfig,
    password: String?,
    onClose: () -> Unit,
) {
    var loading by remember { mutableStateOf(true) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val holder = remember { WebViewHolder() }
    val timing = remember { Timing() }
    val panelUrl = remember(panel.baseUrl) { panel.url().getOrNull() }
    val authMissingText = stringResource(R.string.links_auth_missing)

    val client = remember(panel.id, panel.baseUrl, panel.certSha256, panel.username, password) {
        object : WebViewClient() {
            override fun onPageStarted(
                view: WebView?,
                url: String?,
                favicon: android.graphics.Bitmap?,
            ) {
                timing.startedAt = SystemClock.elapsedRealtime()
                timing.paintedAt = 0L
                loading = true
                errorText = null
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                if (timing.paintedAt == 0L && timing.startedAt != 0L) {
                    timing.paintedAt = SystemClock.elapsedRealtime()
                    Log.i(TAG, "first-paint ms=${timing.paintedAt - timing.startedAt} host=${hostOf(url)}")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loading = false
                if (timing.startedAt != 0L) {
                    Log.i(
                        TAG,
                        "first-screen ms=${SystemClock.elapsedRealtime() - timing.startedAt} " +
                            "host=${hostOf(url)} path=${pathOf(url)}",
                    )
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame != true) return
                loading = false
                errorText = "${error?.description ?: ""}（${error?.errorCode ?: -1}）"
                Log.w(TAG, "main-frame-error code=${error?.errorCode}")
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                sslError: SslError?,
            ) {
                if (handler == null) return
                val target = panelUrl
                val verdict = if (target == null) {
                    SslPin.Verdict.Cancel("面板地址无效，无法校验证书")
                } else {
                    SslPin.decide(
                        hasSslError = sslError != null,
                        requestUrl = sslError?.url,
                        panel = target,
                        pin = panel.certSha256,
                        certificate = sslError?.certificate?.toX509(),
                    )
                }
                when (verdict) {
                    SslPin.Verdict.Proceed -> {
                        Log.i(TAG, "ssl-ok host=${hostOf(sslError?.url)}")
                        handler.proceed()
                    }

                    is SslPin.Verdict.Cancel -> {
                        handler.cancel()
                        loading = false
                        errorText = verdict.reason
                        Log.w(TAG, "ssl-cancel reason=${verdict.reason}")
                    }
                }
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?,
            ) {
                if (handler == null) return
                val target = panelUrl
                val challengeHost = host.orEmpty()
                val targetHost = hostOf(challengeHost)
                when {
                    target == null || !PanelOrigin.authAllowed(host, view?.url, target) -> {
                        handler.cancel()
                        loading = false
                        errorText = "该地址不是面板本机，已取消认证"
                        Log.w(TAG, "basic-auth-cancel host=$targetHost reason=origin-mismatch")
                    }

                    password.isNullOrEmpty() -> {
                        handler.cancel()
                        loading = false
                        errorText = authMissingText
                        Log.w(TAG, "basic-auth-cancel host=$targetHost reason=missing-password")
                    }

                    else -> {
                        Log.i(TAG, "basic-auth host=$targetHost")
                        handler.proceed(panel.username, password)
                    }
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                if (request == null || !request.isForMainFrame) return false
                val target = request.url
                val origin = panelUrl
                if (origin != null && PanelOrigin.urlMatches(target.toString(), origin)) {
                    return false
                }
                errorText = "已阻止跳转到 ${target.host}：应用内只加载面板本身的 HTTPS 页面"
                Log.w(TAG, "blocked-navigation scheme=${target.scheme} host=${target.host}")
                return true
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.links_close),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setSupportZoom(true)
                        settings.builtInZoomControls = false
                        settings.displayZoomControls = false
                        webViewClient = client
                        holder.view = this
                        loadUrl(url)
                    }
                },
                update = { view -> view.webViewClient = client },
                modifier = Modifier.fillMaxSize(),
            )
            if (loading && errorText == null) {
                LinearProgressIndicator(
                    Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter),
                )
            }
            val message = errorText
            if (message != null) {
                WebViewError(
                    message = message,
                    onRetry = {
                        errorText = null
                        loading = true
                        holder.view?.reload()
                    },
                    onClose = onClose,
                )
            }
        }
    }

    BackHandler {
        val view = holder.view
        if (view != null && view.canGoBack()) view.goBack() else onClose()
    }

    DisposableEffect(Unit) {
        onDispose {
            holder.view?.apply {
                stopLoading()
                webViewClient = WebViewClient()
                destroy()
            }
            holder.view = null
            val cookies = CookieManager.getInstance()
            cookies.removeAllCookies(null)
            cookies.flush()
            WebStorage.getInstance().deleteAllData()
        }
    }
}

@Composable
private fun WebViewError(message: String, onRetry: () -> Unit, onClose: () -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.links_webview_error),
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Row {
                TextButton(onClick = onRetry) { Text(stringResource(R.string.links_retry)) }
                TextButton(onClick = onClose) { Text(stringResource(R.string.links_close)) }
            }
        }
    }
}

private fun hostOf(raw: String?): String =
    raw?.let { runCatching { Uri.parse(it).host }.getOrNull() }.orEmpty()

private fun pathOf(raw: String?): String =
    raw?.let { runCatching { Uri.parse(it).path }.getOrNull() }.orEmpty()

private fun SslCertificate.toX509(): X509Certificate? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return x509Certificate
    val state = SslCertificate.saveState(this) ?: return null
    val bytes = state.getByteArray("x509-certificate") ?: return null
    return runCatching {
        CertificateFactory.getInstance("X.509")
            .generateCertificate(bytes.inputStream()) as X509Certificate
    }.getOrNull()
}
