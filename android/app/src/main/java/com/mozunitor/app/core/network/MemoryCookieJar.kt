package com.mozunitor.app.core.network

import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl

/**
 * 面板会话 Cookie 只存在内存里，进程退出即失效。
 *
 * 服务端按主机名下发 Cookie、不区分端口，所以每个面板必须各自持有一个实例，
 * 否则同主机不同端口的面板会串会话。
 */
class MemoryCookieJar : CookieJar {

    private val lock = Any()
    private val cookies = mutableListOf<Cookie>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        synchronized(lock) {
            for (cookie in cookies) {
                this.cookies.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
                if (cookie.expiresAt > System.currentTimeMillis()) {
                    this.cookies.add(cookie)
                }
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            cookies.removeAll { it.expiresAt <= now }
            return cookies.filter { it.matches(url) }
        }
    }

    fun clear() {
        synchronized(lock) { cookies.clear() }
    }

    fun isEmpty(): Boolean = synchronized(lock) { cookies.isEmpty() }
}
