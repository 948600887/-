package com.example.stockdiary.network

import com.example.stockdiary.utils.AppLogger
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * 响应体大小闸：`Content-Length` 超过 [maxBytes] 时直接放弃该响应。
 *
 * ## 为什么放在拦截器里
 * 全层 16 处 `body.string()` 都无上限。逐处加判断既容易漏（新增一处就回落），
 * 也会把「限流」这件事散到各 API 里。放在共享 baseClient 上，所有派生客户端自动继承。
 *
 * ## 已知边界
 * 只拦**声明了 Content-Length** 的响应。chunked（无长度）传输拦不住 ——
 * 那条路靠调用方用 [ResponseBodyLimits.readTextLimited] 限量读。
 *
 * 抛 [IOException] 而不是返回空响应：让调用方走既有的失败路径（重试/熔断/降级），
 * 而不是拿到一个「成功但空」的结果 —— 那种会被当成「确实没有数据」写进缓存。
 */
internal class ResponseSizeGuard(
    private val maxBytes: Long = ResponseBodyLimits.MAX_BYTES
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val declared = response.body?.contentLength() ?: -1L
        if (declared > maxBytes) {
            val url = chain.request().url.toString()
            response.close()
            AppLogger.w("响应体过大(${declared}B > ${maxBytes}B)，已放弃: $url", "NetworkClient")
            throw IOException("响应体过大 ${declared}B，已放弃：$url")
        }
        return response
    }
}
