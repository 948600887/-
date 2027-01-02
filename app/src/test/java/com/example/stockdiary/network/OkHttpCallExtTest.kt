package com.example.stockdiary.network

import com.example.stockdiary.common.Timeouts
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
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

    /** 模拟同步 execute() 挂死直到 cancel() 才被唤醒的 OkHttp Call。 */
    private class BlockingExecuteCall : Call {
        @Volatile
        var canceled = false
            private set
        private val release = CountDownLatch(1)
        private val request = Request.Builder().url("https://example.com/slow").build()

        override fun request(): Request = request

        override fun execute(): Response {
            release.await(5, TimeUnit.SECONDS)
            throw IOException(if (canceled) "Canceled" else "unblocked")
        }

        override fun enqueue(responseCallback: Callback) = Unit

        override fun cancel() {
            canceled = true
            release.countDown()
        }

        override fun isCanceled(): Boolean = canceled

        override fun isExecuted(): Boolean = true

        override fun timeout(): Timeout = Timeout()

        override fun clone(): Call = BlockingExecuteCall()
    }

    private class StaticResponseCall : Call {
        private val request = Request.Builder().url("https://example.com/ok").build()

        override fun request(): Request = request

        override fun execute(): Response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Location", "https://example.com/next")
            .body("hello-body".toResponseBody("text/plain".toMediaType()))
            .build()

        override fun enqueue(responseCallback: Callback) = Unit

        override fun cancel() = Unit

        override fun isCanceled(): Boolean = false

        override fun isExecuted(): Boolean = false

        override fun timeout(): Timeout = Timeout()

        override fun clone(): Call = StaticResponseCall()
    }

    @Test
    fun `awaitResponse_同步execute挂死也受硬截止约束并取消Call`() = runBlocking {
        val call = BlockingExecuteCall()
        val startedAt = System.currentTimeMillis()
        val error = runCatching { call.awaitResponse(120L) }.exceptionOrNull()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("超时应转成普通网络异常，实际=$error", error is SocketTimeoutException)
        assertTrue("到点必须取消底层 Call，实际 canceled=${call.canceled}", call.canceled)
        assertTrue("必须在硬截止附近返回，实际耗时 ${elapsed}ms", elapsed < 2_000)
    }

    @Test
    fun `awaitResponse_外部取消立即取消阻塞中的Call`() = runBlocking {
        val call = BlockingExecuteCall()
        val job = launch { runCatching { call.awaitResponse(10_000L) } }
        delay(80)
        val startedAt = System.currentTimeMillis()
        job.cancel()
        job.join()
        val elapsed = System.currentTimeMillis() - startedAt

        assertTrue("外部取消必须调用 Call.cancel() 打断阻塞 execute", call.canceled)
        assertTrue("取消后应立刻收尾，实际耗时 ${elapsed}ms", elapsed < 1_000)
    }

    @Test
    fun `OkHttpCallTimeout必须大于硬截止_保证硬截止先触发并落WARN`() {
        assertTrue(
            "CALL_MS=${Timeouts.CALL_MS} 必须大于 REQUEST_HARD_DEADLINE_MS=${Timeouts.REQUEST_HARD_DEADLINE_MS}",
            Timeouts.CALL_MS > Timeouts.REQUEST_HARD_DEADLINE_MS
        )
    }

    @Test
    fun `共享RequestDeadline按剩余预算收窄单次请求超时`() = runBlocking {
        val deadline = RequestDeadline(System.currentTimeMillis() + 500L)
        val remaining = withContext(deadline) {
            currentRequestDeadlineRemainingMs(Timeouts.REQUEST_HARD_DEADLINE_MS)
        }
        assertTrue("剩余预算应被收窄到 1..500ms，实际 $remaining", remaining in 1L..500L)
    }

    @Test
    fun `awaitResponse_保留状态码响应头与响应体`() = runBlocking {
        val response = StaticResponseCall().awaitResponse(1_000L)
        response.use {
            assertEquals(200, it.code)
            assertTrue(it.isSuccessful)
            assertEquals("https://example.com/next", it.header("Location"))
            assertEquals("hello-body", it.body?.string())
            assertEquals("hello-body".toByteArray().size.toLong(), it.body?.contentLength())
        }
    }
}
