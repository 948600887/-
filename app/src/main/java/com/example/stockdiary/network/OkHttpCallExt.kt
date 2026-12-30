package com.example.stockdiary.network

import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response

/** 一次文本响应的最小结果：非 2xx 不读响应体（与各调用方既有行为一致）。 */
internal data class HttpTextResponse(
    val code: Int,
    val isSuccessful: Boolean,
    val body: String?
)

/**
 * 把阻塞的 OkHttp `execute()` 换成可取消、带硬截止时间的异步请求。
 *
 * 为什么不用 `withContext(Dispatchers.IO) { call.execute() }`：
 * - 协程被取消（看门狗超预算 / 退后台）时，阻塞在 `execute()` 里的线程不会感知取消，
 *   `withContext` 必须等 `execute()` 自己返回（callTimeout 或 DNS 超时）才结束，
 *   旧轮的请求、连接与响应体缓冲区会继续活着，和新一轮叠加把内存推到 LMK；
 * - `withTimeout` 也无法打断这种非协作阻塞。
 *
 * 这里用 `enqueue` + `invokeOnCancellation { call.cancel() }`：取消时立即取消 OkHttp Call，
 * 关闭连接/读取，旧轮能在毫秒级收尾；外层 `withTimeout` 再把整个请求（含排队、DNS、
 * 读响应体）限制在 [timeoutMs] 内。超时被转换成 [SocketTimeoutException]，
 * 让调用方按普通网络失败回落下一源，而不是把整轮同步当成外部取消。
 */
internal suspend fun Call.awaitTextResponse(timeoutMs: Long): HttpTextResponse {
    return try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    runCatching { cancel() }
                }
                val callback = object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use { resp ->
                                val text = if (resp.isSuccessful) {
                                    ResponseBodyLimits.readTextLimited(resp.body)
                                } else {
                                    null
                                }
                                if (cont.isActive) {
                                    cont.resume(
                                        HttpTextResponse(
                                            code = resp.code,
                                            isSuccessful = resp.isSuccessful,
                                            body = text
                                        )
                                    )
                                }
                            }
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resumeWithException(t)
                        }
                    }
                }
                try {
                    enqueue(callback)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        throw SocketTimeoutException("请求超过硬截止时间 ${timeoutMs}ms")
    }
}
