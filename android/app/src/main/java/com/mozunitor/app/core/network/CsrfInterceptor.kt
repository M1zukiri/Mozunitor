package com.mozunitor.app.core.network

import okhttp3.Interceptor
import okhttp3.Response

/**
 * 非安全方法自动附加 CSRF 头；token 由登录响应下发，只保存在内存。
 * 只对缺少该头的请求补写，避免覆盖调用方显式设置的值。
 */
class CsrfInterceptor(private val csrfProvider: () -> String?) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method in SAFE_METHODS) {
            return chain.proceed(request)
        }
        val token = csrfProvider()
        val patched = when {
            token.isNullOrBlank() -> request
            request.header(HEADER) != null -> request
            else -> request.newBuilder().header(HEADER, token).build()
        }
        return chain.proceed(patched)
    }

    companion object {
        const val HEADER = "X-Mozunitor-CSRF"
        private val SAFE_METHODS = setOf("GET", "HEAD", "OPTIONS")
    }
}
