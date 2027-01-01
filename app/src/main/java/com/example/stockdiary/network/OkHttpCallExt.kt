package com.example.stockdiary.network

import com.example.stockdiary.common.Timeouts
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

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

/**
 * 所有同步阻塞 `Call.execute()` 的统一收口：把调用移到独立 IO 工作协程，
 * 外层协程只挂起等待，受 [timeoutMs] 墙钟硬截止约束；取消/超时时调用 `Call.cancel()`
 * 关闭连接与读取，调用方不再被阻塞在 `execute()` 上等到 callTimeout。
 *
 * 与 [awaitTextResponse] 的分工：
 * - [awaitTextResponse] 用 `enqueue`，只给基金净值两条路径用（非 2xx 不读 body、限量读文本）；
 * - [awaitResponse] 保留完整 `Response`（状态码 / 响应头 / 响应体），供其余各 API 调用点
 *   原地替换 `withContext(Dispatchers.IO) { call.execute() }`，行为与响应处理代码零改动。
 *
 * 响应体在硬截止内一次性读入内存（沿用 [ResponseBodyLimits] 的 16MB 上限），因此超时与
 * 取消同样覆盖「响应体读取」阶段；超过上限按 IOException 走既有失败/降级路径。
 */
internal suspend fun Call.awaitResponse(timeoutMs: Long = Timeouts.REQUEST_HARD_DEADLINE_MS): Response {
    return try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    runCatching { cancel() }
                }
                responseWorkerScope.launch {
                    try {
                        val materialized = materializeResponse(execute())
                        if (cont.isActive) cont.resume(materialized) else materialized.close()
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                }
            }
        }
    } catch (e: TimeoutCancellationException) {
        throw SocketTimeoutException("请求超过硬截止时间 ${timeoutMs}ms")
    }
}

/** 独立工作作用域：不随调用方协程取消而等待阻塞线程，由 `Call.cancel()` 终止底层 IO。 */
private val responseWorkerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/**
 * 把 OkHttp 响应体在硬截止内读成内存快照，再重建一个可 `use`/`string()` 的 [Response]。
 * 保留状态码、消息、响应头、协议与时间戳（Qdii 需要 `Location`，日志需要 `contentLength`）。
 */
private fun materializeResponse(response: Response): Response {
    val body = response.body
    val contentType = body?.contentType()
    val bytes = try {
        if (body == null) ByteArray(0) else ResponseBodyLimits.readBytesLimited(body)
    } finally {
        response.close()
    }
    if (bytes == null) {
        throw IOException("响应体过大，已放弃")
    }
    return response.newBuilder()
        .body(bytes.toResponseBody(contentType))
        .build()
}
