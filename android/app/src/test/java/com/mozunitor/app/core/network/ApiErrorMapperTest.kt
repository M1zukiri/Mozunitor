package com.mozunitor.app.core.network

import com.mozunitor.app.core.model.ApiError
import com.mozunitor.app.core.model.describe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

class ApiErrorMapperTest {

    @Test
    fun `401 映射为未认证`() {
        assertEquals(ApiError.Unauthorized, ApiErrorMapper.fromStatus(401, "用户名或口令错误"))
    }

    @Test
    fun `403 按响应体区分 CSRF 与权限不足`() {
        assertEquals(ApiError.Csrf, ApiErrorMapper.fromStatus(403, "缺少或错误的 CSRF token"))
        assertEquals(
            ApiError.Forbidden("需要更高权限"),
            ApiErrorMapper.fromStatus(403, """{"error":"需要更高权限","auth_required":true,"level":"admin"}"""),
        )
        assertEquals(ApiError.Forbidden(null), ApiErrorMapper.fromStatus(403, null))
    }

    @Test
    fun `403 从 JSON 的 error 字段取原因`() {
        val body = """{"error":"仅管理员可访问","auth_required":true,"level":"admin"}"""
        val error = ApiErrorMapper.fromStatus(403, body) as ApiError.Forbidden
        assertEquals("仅管理员可访问", error.detail)
        assertEquals("权限不足：仅管理员可访问", error.describe())
    }

    @Test
    fun `403 非 JSON 响应回退整段文本`() {
        val error = ApiErrorMapper.fromStatus(403, "  仅管理员可访问  ") as ApiError.Forbidden
        assertEquals("仅管理员可访问", error.detail)
    }

    @Test
    fun `403 JSON 缺少 error 时回退整段文本`() {
        val body = """{"auth_required":true,"level":"admin"}"""
        assertEquals(ApiError.Forbidden(body), ApiErrorMapper.fromStatus(403, body))
    }

    @Test
    fun `服务端原因与权限不足文案相同时不重复`() {
        assertEquals("权限不足", ApiError.Forbidden("权限不足").describe())
    }

    @Test
    fun `409 映射为重启锁并保留服务端原因`() {
        val error = ApiErrorMapper.fromStatus(409, """{"error":"已有操作在执行，请稍候再试"}""")
        assertEquals(ApiError.RestartLocked("已有操作在执行，请稍候再试"), error)
        assertEquals("已有操作在执行，请稍候再试", error.describe())
        assertEquals(
            "服务正忙（重启锁未释放），请稍后重试",
            ApiErrorMapper.fromStatus(409, null).describe(),
        )
    }

    @Test
    fun `其它状态码带截断的响应体`() {
        val longBody = "x".repeat(500)
        val error = ApiErrorMapper.fromStatus(500, longBody) as ApiError.Server
        assertEquals(500, error.code)
        assertEquals(200, error.detail?.length)
    }

    @Test
    fun `网络异常映射为 Network`() {
        assertEquals(ApiError.Network("连接超时"), ApiErrorMapper.fromThrowable(SocketTimeoutException("连接超时")))
        val io = ApiErrorMapper.fromThrowable(IOException("connection refused")) as ApiError.Network
        assertEquals("connection refused", io.detail)
    }

    @Test
    fun `证书指纹不匹配映射为 PinMismatch`() {
        val nested = SSLHandshakeException("handshake failed").apply {
            initCause(CertificateException("CERT_PIN_MISMATCH"))
        }
        assertEquals(ApiError.PinMismatch, ApiErrorMapper.fromThrowable(nested))
    }

    @Test
    fun `TLS 握手失败映射为 Network`() {
        val error = ApiErrorMapper.fromThrowable(SSLHandshakeException("certificate unknown"))
        assertTrue(error is ApiError.Network)
    }
}
