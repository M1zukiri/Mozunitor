package com.mozunitor.app.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class CsrfInterceptorTest {

    private lateinit var server: MockWebServer
    private val token = AtomicReference<String?>("csrf-1")

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun client() = OkHttpClient.Builder()
        .addInterceptor(CsrfInterceptor { token.get() })
        .build()

    private fun post() = Request.Builder()
        .url(server.url("/api/session/logout"))
        .post("{}".toRequestBody())
        .build()

    @Test
    fun `非安全方法补 CSRF 头`() {
        server.enqueue(MockResponse().setResponseCode(200))
        client().newCall(post()).execute().close()
        assertEquals("csrf-1", server.takeRequest().getHeader(CsrfInterceptor.HEADER))
    }

    @Test
    fun `GET 不带 CSRF 头`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val request = Request.Builder().url(server.url("/api/state")).get().build()
        client().newCall(request).execute().close()
        assertNull(server.takeRequest().getHeader(CsrfInterceptor.HEADER))
    }

    @Test
    fun `token 为空时不补头`() {
        token.set(null)
        server.enqueue(MockResponse().setResponseCode(200))
        client().newCall(post()).execute().close()
        assertNull(server.takeRequest().getHeader(CsrfInterceptor.HEADER))
    }

    @Test
    fun `已有同名头不覆盖`() {
        server.enqueue(MockResponse().setResponseCode(200))
        val request = Request.Builder()
            .url(server.url("/api/session/logout"))
            .post("{}".toRequestBody())
            .header(CsrfInterceptor.HEADER, "caller-token")
            .build()
        client().newCall(request).execute().close()
        assertEquals("caller-token", server.takeRequest().getHeader(CsrfInterceptor.HEADER))
    }
}
