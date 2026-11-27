package com.mozunitor.app.core.network

import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryCookieJarTest {

    private val panelA = "http://localhost:8181/".toHttpUrl()
    private val panelB = "http://localhost:8282/".toHttpUrl()

    private fun cookie(name: String, value: String, host: String = "localhost") = Cookie.Builder()
        .name(name)
        .value(value)
        .domain(host)
        .path("/")
        .expiresAt(System.currentTimeMillis() + 60_000)
        .build()

    @Test
    fun `不同 CookieJar 实例互不共享会话`() {
        val jarA = MemoryCookieJar()
        val jarB = MemoryCookieJar()

        jarA.saveFromResponse(panelA, listOf(cookie("mozu_session", "a")))
        jarB.saveFromResponse(panelB, listOf(cookie("mozu_session", "b")))

        assertEquals(listOf("a"), jarA.loadForRequest(panelA).map { it.value })
        // OkHttp 的 Cookie 匹配不含端口，同一主机不同端口必须靠独立 Jar 隔离：
        // jarB 对 panelA 的地址只会带出自己的 Cookie，不会拿到 jarA 的会话。
        assertEquals(listOf("b"), jarB.loadForRequest(panelA).map { it.value })
        assertTrue(MemoryCookieJar().loadForRequest(panelA).isEmpty())
    }

    @Test
    fun `clear 之后不再返回 Cookie`() {
        val jar = MemoryCookieJar()
        jar.saveFromResponse(panelA, listOf(cookie("mozu_session", "a")))
        jar.clear()
        assertTrue(jar.loadForRequest(panelA).isEmpty())
    }

    @Test
    fun `过期 Cookie 不会被发送`() {
        val jar = MemoryCookieJar()
        val expired = Cookie.Builder()
            .name("mozu_session")
            .value("old")
            .domain("localhost")
            .path("/")
            .expiresAt(System.currentTimeMillis() - 1_000)
            .build()
        jar.saveFromResponse(panelA, listOf(expired))
        assertTrue(jar.loadForRequest(panelA).isEmpty())
    }

    @Test
    fun `同名 Cookie 被覆盖`() {
        val jar = MemoryCookieJar()
        jar.saveFromResponse(panelA, listOf(cookie("mozu_session", "old")))
        jar.saveFromResponse(panelA, listOf(cookie("mozu_session", "new")))
        assertEquals(listOf("new"), jar.loadForRequest(panelA).map { it.value })
    }
}
