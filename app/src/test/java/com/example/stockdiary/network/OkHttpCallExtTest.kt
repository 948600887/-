package com.example.stockdiary.network

import java.net.SocketTimeoutException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [Call.awaitTextResponse] 的行为契约：硬截止时间与协程取消都必须真正落到 OkHttp Call 上。
 * 用永不回调的 FakeCall 模拟「挂死的请求」，不需要真实网络。
 */
class OkHttpCallExtTest {

    private class NeverRespondingCall : Call {
        @Volatile
        var canceled = false
            private set
        private val request = Request.Builder().url("https://example.com/fund.js").build()

        override fun request(): Request = request

        override fun execute(): Response = throw UnsupportedOperationException("not used")

        override fun enqueue(responseCallback: Callback) {
            // 模拟服务端永不返回、callback 永不触发
        }

        override fun cancel() {
            canceled = true
        }

        override fun isCanceled(): Boolean = canceled

        override fun isExecuted(): Boolean = false

        override fun timeout(): Timeout = Timeout()

        override fun clone(): Call = NeverRespondingCall()
    }

    @Test
    fun `请求超过硬截止时间_抛SocketTimeoutException并取消Call`() = runBlocking {
        val call = NeverRespondingCall()
        val startedAt = System.currentTimeMillis()
        val error = runCatching { call.awaitTextResponse(120L) }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("超时应转成普通网络异常（不能是 CancellationException 把整轮同步取消），实际=$error", error is SocketTimeoutException)
        assertTrue("到点必须取消底层 OkHttp Call，实际 canceled=${call.canceled}", call.canceled)
        assertTrue("必须在硬截止附近返回，实际耗时 ${elapsed}ms", elapsed < 2_000)
    }

    @Test
    fun `外部协程取消_立即取消OkHttp Call并返回`() = runBlocking {
        val call = NeverRespondingCall()
        val job = launch {
            runCatching { call.awaitTextResponse(10_000L) }
        }
        delay(80)
        val startedAt = System.currentTimeMillis()
        job.cancel()
        job.join()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("外部取消必须调用 Call.cancel() 打断阻塞请求", call.canceled)
        assertTrue("取消后应立刻收尾，实际耗时 ${elapsed}ms", elapsed < 1_000)
    }
}
