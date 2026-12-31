package com.example.stockdiary.network

import okhttp3.ResponseBody
import okio.Buffer

/**
 * 响应体大小闸（配套 [ResponseSizeGuard]）。
 *
 * ## 为什么要有它
 * 网络层 16 处都是 `body.string()` 直接读全文，**没有任何上限**。而 legacy 基金净值
 * 单份就有 0.5~2MB（注释里记录过它把进程压到 LMK），在 read=15s 的窗口内，
 * 异常服务端 / 网关劫持 / 反爬页足以塞进几百 MB —— 而 OOM 是 `Error`，
 * 全项目的 `catch (Exception)` 都接不住，直接闪退。
 *
 * ## 两层防线分工
 * - [ResponseSizeGuard]：OkHttp 拦截器，对**声明了 Content-Length** 的响应快拒（零侵入，覆盖全层）；
 * - [readTextLimited]：给「分块传输（无 Content-Length）」和「已知 MB 级」的路径做限量读兜底。
 */
internal object ResponseBodyLimits {

    /**
     * 单次响应体上限 16MB。
     *
     * 取值依据：本项目最大的正常响应是 legacy 基金净值（0.5~2MB，全量基金并发时可能更大），
     * 16MB 给了 8 倍余量；同时远低于「几百 MB 把进程压死」的量级。
     */
    const val MAX_BYTES: Long = 16L * 1024 * 1024

    /**
     * 限量读文本；超过 [maxBytes] 返回 **null**（调用方按「本次失败」处理，不要当成空串）。
     *
     * 先看 `contentLength()` 快拒，再边读边计数 —— 后者防的是服务端谎报长度、
     * 或 chunked 传输压根没声明长度的情况。
     */
    fun readTextLimited(body: ResponseBody?, maxBytes: Long = MAX_BYTES): String? {
        body ?: return null
        if (body.contentLength() > maxBytes) return null
        val source = body.source()
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(buffer, 8192L)
            if (read == -1L) break
            total += read
            if (total > maxBytes) return null
        }
        // charset 只能从 Content-Type 里取（ResponseBody.charset() 是 private）；
        // 没有显式声明时按 UTF-8 —— 与本项目其它 JSON 路径一致
        return buffer.readString(body.contentType()?.charset() ?: Charsets.UTF_8)
    }

    /**
     * 限量读二进制；超过 [maxBytes] 返回 **null**（调用方按「本次失败」处理）。
     *
     * 与 [readTextLimited] 同一套边读边计数口径：不信任 `Content-Length`、也不先
     * `bytes()` 整份读进内存再判大小（chunked 大响应会先占满内存，OOM 属 Error 接不住）。
     */
    fun readBytesLimited(body: ResponseBody?, maxBytes: Long = MAX_BYTES): ByteArray? {
        body ?: return null
        if (body.contentLength() > maxBytes) return null
        val source = body.source()
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(buffer, 8192L)
            if (read == -1L) break
            total += read
            if (total > maxBytes) return null
        }
        return buffer.readByteArray()
    }
}
