package com.example.stockdiary.network

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResponseBodyLimitsReadBytesTest {

    @Test
    fun `正常响应原样读出字节`() {
        val payload = ByteArray(64) { it.toByte() }
        val body = payload.toResponseBody("application/octet-stream".toMediaType())
        assertArrayEquals(payload, ResponseBodyLimits.readBytesLimited(body, maxBytes = 128))
    }

    @Test
    fun `声明长度超限直接拒绝`() {
        val body = ByteArray(64).toResponseBody("application/octet-stream".toMediaType())
        assertNull(ResponseBodyLimits.readBytesLimited(body, maxBytes = 32))
    }

    @Test
    fun `未声明长度的分块响应边读边封顶_超限返回null`() {
        val payload = ByteArray(64) { it.toByte() }
        val chunked = object : ResponseBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): okio.BufferedSource = Buffer().write(payload)
        }
        assertNull(ResponseBodyLimits.readBytesLimited(chunked, maxBytes = 32))
    }
}
