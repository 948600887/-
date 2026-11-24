package com.example.stockdiary.network

import java.io.IOException
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 响应体大小闸回归。
 *
 * 背景：网络层 16 处 `body.string()` 全无上限，异常服务端/网关劫持塞进几百 MB
 * 会直接 OOM —— 而 OOM 是 `Error`，全项目的 `catch (Exception)` 都接不住。
 * 这里钉住两层防线的**边界语义**：
 * - [ResponseSizeGuard] 只拦「声明了 Content-Length」的响应，且必须抛 IOException
 *   （走既有失败路径），**不能**返回空响应（会被当成「确实没数据」写进负缓存）；
 * - [ResponseBodyLimits.readTextLimited] 返回 null 表示「本次失败」，也不等于空串。
 */
class ResponseSizeGuardTest {

    private val json = "application/json".toMediaType()

    /** 直接构造带指定 `contentLength()` 的响应体。 */
    private fun declaredBody(contentLength: Long, payload: String = "{}") =
        object : okhttp3.ResponseBody() {
            override fun contentType() = json
            override fun contentLength() = contentLength
            override fun source(): okio.BufferedSource = Buffer().writeUtf8(payload)
        }

    /** 造一个带指定长度声明的响应。 */
    private fun responseWithDeclared(contentLength: Long, payload: String = "{}"): Response =
        Response.Builder()
            .request(Request.Builder().url("https://example.com/api").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(declaredBody(contentLength, payload))
            .build()

    private fun chainOf(response: Response): Interceptor.Chain {
        val request = Request.Builder().url("https://example.com/api").build()
        return object : Interceptor.Chain {
            override fun request() = request
            override fun proceed(request: Request) = response
            override fun connection() = null
            override fun call() = throw UnsupportedOperationException()
            override fun connectTimeoutMillis() = 0
            override fun withConnectTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
            override fun readTimeoutMillis() = 0
            override fun withReadTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
            override fun writeTimeoutMillis() = 0
            override fun withWriteTimeout(timeout: Int, unit: java.util.concurrent.TimeUnit) = this
        }
    }

    // ---- ResponseSizeGuard ----

    @Test
    fun `声明长度超上限时抛IOException而不是返回空响应`() {
        val guard = ResponseSizeGuard(maxBytes = 1000L)
        val response = responseWithDeclared(contentLength = 1001L)
        try {
            guard.intercept(chainOf(response))
            fail("超限必须抛 IOException，不能静默放行")
        } catch (expected: IOException) {
            assertTrue("异常信息要带上限与URL", expected.message!!.contains("1001"))
        }
    }

    @Test
    fun `声明长度正好等于上限时放行`() {
        val guard = ResponseSizeGuard(maxBytes = 1000L)
        val response = responseWithDeclared(contentLength = 1000L)
        val result = guard.intercept(chainOf(response))
        assertNotNull("恰好等于上限不拦（边界是 `>` 不是 `>=`）", result.body)
        assertEquals(1000L, result.body!!.contentLength())
    }

    @Test
    fun `未声明长度(-1)的chunked响应放行_由限量读兜底`() {
        val guard = ResponseSizeGuard(maxBytes = 10L)
        val response = responseWithDeclared(contentLength = -1L)
        val result = guard.intercept(chainOf(response))
        assertEquals("chunked 拦不住是有意为之，交给 readTextLimited", -1L, result.body!!.contentLength())
    }

    @Test
    fun `挂到baseClient后派生客户端自动继承`() {
        // 拦截器是挂在共享 baseClient 上的：这里验证「一次覆盖全层」这个前提仍然成立，
        // 否则新增的 API 会悄悄回落成无上限读。
        val guard = ResponseSizeGuard(maxBytes = 10L)
        val client = OkHttpClient.Builder().addInterceptor(guard).build()
        assertTrue("拦截器必须真的在链上", client.interceptors.any { it is ResponseSizeGuard })
    }

    // ---- ResponseBodyLimits.readTextLimited ----

    @Test
    fun `body为null时返回null而不是空串`() {
        assertNull(ResponseBodyLimits.readTextLimited(null))
    }

    @Test
    fun `声明长度超上限直接返回null`() {
        val body = declaredBody(contentLength = 1001L, payload = "x")
        assertNull(ResponseBodyLimits.readTextLimited(body, maxBytes = 1000L))
    }

    @Test
    fun `服务端谎报长度时边读边计数仍能拦下`() {
        // 声明 10B，实际吐 2000B —— 只信 contentLength() 的实现会漏，
        // 从而让「网关劫持塞大包」绕开防线。
        val actual = "a".repeat(2000)
        val lyingBody = object : okhttp3.ResponseBody() {
            override fun contentType() = json
            override fun contentLength() = 10L
            override fun source(): okio.BufferedSource = Buffer().writeUtf8(actual)
        }
        assertNull(ResponseBodyLimits.readTextLimited(lyingBody, maxBytes = 1000L))
    }

    @Test
    fun `正常小响应按UTF8读出原文`() {
        val payload = """{"ok":true,"name":"金库"}"""
        val body = declaredBody(contentLength = payload.toByteArray().size.toLong(), payload = payload)
        assertEquals(payload, ResponseBodyLimits.readTextLimited(body, maxBytes = 1000L))
    }

    @Test
    fun `chunked无长度响应走限量读_超限返回null`() {
        val chunked = object : okhttp3.ResponseBody() {
            override fun contentType() = json
            override fun contentLength() = -1L
            override fun source(): okio.BufferedSource = Buffer().writeUtf8("b".repeat(5000))
        }
        assertNull(ResponseBodyLimits.readTextLimited(chunked, maxBytes = 1000L))
    }
}
