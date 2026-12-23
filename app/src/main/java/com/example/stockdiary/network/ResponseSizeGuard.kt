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
 * ## 已知边界（这不是「全量兜底」，只是第一层快拒）
 *
 * ### 1. chunked（无 Content-Length）拦不住
 * 此时 `contentLength()` 为 -1，本闸不触发；这条路由调用方用
 * [ResponseBodyLimits.readTextLimited] 边读边计数兜底。
 *
 * ### 2. gzip 等压缩响应实际拦不住
 * 服务端启用 gzip 且客户端带了 `Accept-Encoding` 时，OkHttp 会在本拦截器**之后**
 * 透明解压，并剥掉 `Content-Encoding` / `Content-Length`；前面那个判断读到的
 * `contentLength()` 通常是 -1，超限分支不会走到。也就是说：本闸真正生效的只有
 * 「未压缩且准确声明了长度」的响应。
 *
 * 为什么不在无长度时按流读到上限为止：那要把 `ResponseBody.source()` 包一层计数
 * 流，属于网络层结构性改动（还会与透明解压的时序纠缠）；而真正可能很大的文本响应
 * （分块传输、已知 MB 级路径）已经由 [ResponseBodyLimits.readTextLimited] 兜底。
 * 这里写明边界，避免后人
 * 误以为 gzip 也被拦，从而删掉/放松第二层。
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
            val url = chain.request().url
            // 只记 scheme+host+path：完整 query 可能带 signature/token（币安签名接口），
            // 异常 message 还会随堆栈落盘，不能把凭据带进日志。
            val safeUrl = "${url.scheme}://${url.host}${url.encodedPath}"
            response.close()
            AppLogger.w("响应体过大(${declared}B > ${maxBytes}B)，已放弃: $safeUrl", "NetworkClient")
            throw IOException("响应体过大 ${declared}B，已放弃：$safeUrl")
        }
        return response
    }
}
